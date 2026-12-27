package com.androidharness.app

import com.androidharness.app.ui.common.localizedOptionLabel
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.androidharness.app.agent.NotificationActionReceiver
import com.androidharness.app.agent.NotificationActionReceiver.Companion.ACTION_APPROVE
import com.androidharness.app.agent.NotificationActionReceiver.Companion.ACTION_APPROVE_ALWAYS
import com.androidharness.app.agent.NotificationActionReceiver.Companion.ACTION_DENY
import com.androidharness.app.agent.NotificationActionReceiver.Companion.ACTION_ENV_INSTALL
import com.androidharness.app.agent.NotificationActionReceiver.Companion.ACTION_ENV_SKIP
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Typed run status for the live notification. Producers publish a state,
 * never a sentence: wording lives in [displayText] and the short chip label
 * maps from the state, so a copy change or localization cannot silently
 * break label matching the way English-prefix switching did.
 */
sealed interface AgentRunStatus {
    /** Full status line shown on the ongoing notification; unchanged copy. */
    val displayText: String

    data object Idle : AgentRunStatus { override val displayText = "Running in background" }
    data object WaitingApproval : AgentRunStatus { override val displayText = "Waiting for your approval" }
    data object WaitingAnswer : AgentRunStatus { override val displayText = "Waiting for your answer" }
    data object InstallingEnvironment : AgentRunStatus { override val displayText = "Installing Linux environment" }
    data object EnvironmentAttention : AgentRunStatus { override val displayText = "Linux environment needs your attention" }
    data object Thinking : AgentRunStatus { override val displayText = "Thinking\u2026" }
    data object WritingResponse : AgentRunStatus { override val displayText = "Writing response\u2026" }
    data object GeneratingCode : AgentRunStatus { override val displayText = "Generating code\u2026" }
    data object Working : AgentRunStatus { override val displayText = "Working\u2026" }

    /** Retry line carries attempt/delay detail in its display text. */
    data class Retrying(override val displayText: String) : AgentRunStatus

    /** Tool actions, activity lines, compaction and subagent steps. */
    data class FreeForm(override val displayText: String) : AgentRunStatus
}

/** Pushes the agent's live status for the notification to display. */
object RuntimeNotifier {
    private val _status = MutableStateFlow<AgentRunStatus>(AgentRunStatus.Idle)
    val status: StateFlow<AgentRunStatus> = _status

    /** True while active task work holds keepalive; passive services are not promoted. */
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active

    fun setActive(active: Boolean) {
        _active.value = active
        if (!active) _activity.value = null
    }

    /** Latest run heartbeat for the notification extra line. */
    private val _activity =
        MutableStateFlow<com.androidharness.app.agent.RunActivity?>(null)
    val activity: StateFlow<com.androidharness.app.agent.RunActivity?> = _activity

    fun updateActivity(activity: com.androidharness.app.agent.RunActivity?) {
        _activity.value = activity
    }

    /** Heads-up events posted when a run ends while the app may be backgrounded. */
    private val _results = MutableSharedFlow<RunResultNotification>(extraBufferCapacity = 8)
    val results: MutableSharedFlow<RunResultNotification> = _results

    /**
     * Blocking prompts that can be answered straight from a notification,
     * keyed per session so parallel runs never clobber each other's alerts.
     */
    private val promptLock = Any()
    private val promptsBySession = mutableMapOf<String, List<PendingPrompt>>()
    private val _pendingPrompts = MutableStateFlow<List<PendingPrompt>>(emptyList())
    val pendingPrompts: StateFlow<List<PendingPrompt>> = _pendingPrompts

    fun update(status: AgentRunStatus) {
        _status.value = status
    }

    /** Replaces the waiting prompts of one session and republishes the union. */
    fun setSessionPrompts(sessionId: String, prompts: List<PendingPrompt>) {
        synchronized(promptLock) {
            if (prompts.isEmpty()) promptsBySession.remove(sessionId)
            else promptsBySession[sessionId] = prompts
            _pendingPrompts.value = promptsBySession.values.flatten()
        }
    }

    fun notifyResult(result: RunResultNotification) {
        _results.tryEmit(result)
    }

    /**
     * Shade-visibility diagnostic state for the OG 9101 notification.
     * A snoozed 9101 (system/user snooze, never set by this app)
     * stays out of the shade while the service runs. This state is
     * read by NotificationDiagnostics, so it is preserved; the old
     * cancel+repost heal is gone (it could not reliably clear a
     * persisted OS snooze and forced SystemUI teardown/re-bind
     * churn on One UI). AgentService now only records, once per
     * active period, whether 9101 was visible in Android's active
     * list. [ShadeVisibility.lastCheckedAtMs] is a
     * SystemClock.elapsedRealtime() reading (diagnostic spacing
     * only), not wall-clock time. Read-only: never snoozes,
     * cancels, or reposts 9101.
     */
    data class ShadeVisibility(
        val lastCheckedAtMs: Long = 0,
        val lastResult: String = "not checked yet",
        val lastStartError: String? = null,
    )

    private val _shadeVisibility = MutableStateFlow(ShadeVisibility())
    val shadeVisibility: StateFlow<ShadeVisibility> = _shadeVisibility

    fun recordShadeVisibility(atMs: Long, result: String) {
        _shadeVisibility.value = _shadeVisibility.value.copy(
            lastCheckedAtMs = atMs, lastResult = result)
    }

    fun recordStartError(error: String?) {
        _shadeVisibility.value = _shadeVisibility.value.copy(lastStartError = error)
    }
}

/** Exact OG red accent for setColor. No progress style is emitted. */
internal val RUNNING_NOTIFICATION_ACCENT: Int = 0xFFFF0000.toInt()

/**
 * Minimum spacing between text/extra-only reposts of 9101. The extra
 * line carries elapsed/progress durations that change every few
 * seconds; reposting at 1s churned the SystemUI ongoing chip
 * (OngoingActivityController) alongside other ongoing apps. 15s
 * keeps the card honest without chip churn. Promoted, prompt, and
 * alerts flips still post immediately, identical keys never repost,
 * and no progress style or progressSegments extras are emitted.
 */
internal const val RUNNING_NOTIFICATION_THROTTLE_MS: Long = 15_000L

/**
 * Pure promoted-ongoing decision for 9101. Promotion (the Now Bar
 * pill on One UI) is for active runs only, never idle, and only
 * when the OS/user still allows promoted notifications for this
 * app ([canPostPromotedNotifications], from
 * NotificationManagerCompat.canPostPromotedNotifications()).
 * False always means the plain BigText ongoing card: promotion
 * explicitly not requested, no short critical text, no progress
 * style or progress extras in either branch (Option A).
 */
internal fun shouldPromoteRunningNotification(
    alertsEnabled: Boolean,
    liveUpdatesEnabled: Boolean,
    active: Boolean,
    isIdle: Boolean,
    text: String,
    sdkInt: Int,
    canPostPromotedNotifications: Boolean,
): Boolean =
    alertsEnabled && liveUpdatesEnabled && active && !isIdle &&
        text.isNotBlank() &&
        sdkInt >= Build.VERSION_CODES.BAKLAVA &&
        canPostPromotedNotifications

/**
 * Identity of everything 9101 displays, built from the exact values
 * the builder uses (never a parallel computation that can drift).
 * [shortText] is non-null only when [promoted]; [promptKind] and
 * [promptSessionId] are set only for prompts that actually add
 * actions to the live card (APPROVAL or ENVIRONMENT, not QUESTION).
 */
internal data class RunningNotificationKey(
    val displayedText: String,
    val extra: String?,
    val promoted: Boolean,
    val shortText: String?,
    val promptKind: PendingPrompt.Kind?,
    val promptSessionId: String?,
    val alertsEnabled: Boolean,
)

/** A built 9101 notification plus the key describing what it shows. */
internal data class RunningNotificationPost(
    val key: RunningNotificationKey,
    val notification: Notification,
)

internal enum class RunningNotificationPostDecision {
    POST_NOW, SKIP_DUPLICATE, THROTTLE_TRAILING,
}

/**
 * Pure dedupe/throttle decision for 9101. [lastPostedAtMs] and
 * [nowMs] are SystemClock.elapsedRealtime() readings. Identical
 * keys never repost; promoted flips, prompt-action changes, and
 * alerts-enabled flips (disabling alerts must strip details
 * promptly) post immediately; text/extra-only changes inside the
 * throttle window are deferred to a trailing-edge repost. [force]
 * (onCreate/onStartCommand) always posts so startForegroundService
 * gets its prompt startForeground.
 */
internal fun runningNotificationPostDecision(
    lastPostedKey: RunningNotificationKey?,
    nextKey: RunningNotificationKey,
    lastPostedAtMs: Long,
    nowMs: Long,
    force: Boolean,
): RunningNotificationPostDecision = when {
    force || lastPostedKey == null -> RunningNotificationPostDecision.POST_NOW
    lastPostedKey == nextKey -> RunningNotificationPostDecision.SKIP_DUPLICATE
    lastPostedKey.promoted != nextKey.promoted ||
        lastPostedKey.promptKind != nextKey.promptKind ||
        lastPostedKey.promptSessionId != nextKey.promptSessionId ||
        lastPostedKey.alertsEnabled != nextKey.alertsEnabled ->
        RunningNotificationPostDecision.POST_NOW
    nowMs - lastPostedAtMs >= RUNNING_NOTIFICATION_THROTTLE_MS ->
        RunningNotificationPostDecision.POST_NOW
    else -> RunningNotificationPostDecision.THROTTLE_TRAILING
}

/**
 * Live Update chips have room for a glance, not a sentence. Known run states
 * get a short localized label; tool actions fall back to a truncated line.
 */
internal fun Context.liveUpdateShortText(status: AgentRunStatus): String =
    liveUpdateShortLabel(status)?.let(::getString) ?: liveUpdateFallbackText(status.displayText)

/** Resource for a known run state, or null for free-form tool/activity text. */
internal fun liveUpdateShortLabel(status: AgentRunStatus): Int? = when (status) {
    AgentRunStatus.WaitingApproval -> R.string.ui_live_short_approval
    AgentRunStatus.WaitingAnswer -> R.string.ui_live_short_answer
    AgentRunStatus.InstallingEnvironment -> R.string.ui_live_short_installing
    AgentRunStatus.EnvironmentAttention -> R.string.ui_live_short_attention
    is AgentRunStatus.Retrying -> R.string.ui_live_short_retrying
    AgentRunStatus.Thinking -> R.string.ui_live_short_thinking
    AgentRunStatus.WritingResponse -> R.string.ui_live_short_writing
    AgentRunStatus.GeneratingCode -> R.string.ui_live_short_generating
    AgentRunStatus.Working -> R.string.ui_live_short_working
    AgentRunStatus.Idle -> R.string.ui_live_short_running
    is AgentRunStatus.FreeForm -> null
}

/**
 * Stable chip text for free-form status. Truncating the live activity
 * line changed the short text on every tool step and churned the
 * SystemUI ongoing chip; the card body still shows the full text.
 */
internal fun liveUpdateFallbackText(status: String): String = "Working"

/**
 * One blocking prompt (tool approval, ask_user question, environment install)
 * rendered as an answerable notification while the run waits.
 */
data class PendingPrompt(
    val sessionId: String,
    val kind: Kind,
    /** Chat/session title, shown as context on the notification. */
    val sessionTitle: String,
    /** One-line summary: tool name + description, the question, or the env summary. */
    val headline: String,
    /** Optional expanded body, e.g. the diff preview for file edits. */
    val detail: String? = null,
    /** Predefined answer buttons for [Kind.QUESTION]. */
    val options: List<String> = emptyList(),
) {
    enum class Kind { APPROVAL, QUESTION, ENVIRONMENT }
}

/** A completed-run notification. */
data class RunResultNotification(
    val sessionId: String,
    val title: String,
    val ok: Boolean,
    val summary: String,
    val notificationTitle: String? = null,
    val subagentCallId: String? = null,
)

/**
 * Persistent monotonic slot allocator for per-session notification ids and
 * PendingIntent request codes. Hash-derived ids collide across sessions
 * (distinct session ids, same hashCode, one notification overwriting the
 * other); allocated slots never collide while remembered. State survives
 * restart via [persist]; the map is LRU-bounded to [maxEntries] so it
 * cannot grow without limit, and an evicted session simply allocates a
 * fresh slot next time (its old notification, if still posted, is orphaned
 * rather than overwritten by another session).
 */
internal class NotificationIdAllocator(
    private val maxEntries: Int = 256,
    initialState: String? = null,
    private val persist: (String) -> Unit = {},
) {
    // Access-ordered: eldest first.
    private val slots = LinkedHashMap<String, Int>()
    private var nextSlot = 1

    init {
        initialState?.lineSequence()?.forEach { line ->
            when {
                line.startsWith("next=") -> line.removePrefix("next=").toIntOrNull()?.let { nextSlot = it }
                line.contains('\t') -> {
                    val (key, slot) = line.split('\t', limit = 2)
                    slot.toIntOrNull()?.let { slots[decodeKey(key)] = it }
                }
            }
        }
        if (nextSlot < 1) nextSlot = 1
        evictOverflow()
    }

    @Synchronized
    fun slotFor(key: String): Int {
        slots.remove(key)?.let { existing ->
            slots[key] = existing
            persist(encode())
            return existing
        }
        if (nextSlot > MAX_SLOT) {
            // Practically unreachable; resetting clears remembered slots so
            // reused numbers cannot collide with a remembered session.
            slots.clear()
            nextSlot = 1
        }
        val slot = nextSlot++
        slots[key] = slot
        evictOverflow()
        persist(encode())
        return slot
    }

    @Synchronized
    internal fun rememberedCount(): Int = slots.size

    private fun evictOverflow() {
        while (slots.size > maxEntries) slots.remove(slots.keys.first())
    }

    private fun encode(): String = buildString {
        append("next=").append(nextSlot)
        slots.forEach { (key, slot) -> append('\n').append(encodeKey(key)).append('\t').append(slot) }
    }

    private fun encodeKey(key: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(Charsets.UTF_8))

    private fun decodeKey(encoded: String): String =
        runCatching { String(java.util.Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8) }.getOrDefault(encoded)

    companion object {
        /** Keeps slot * 32 + index request codes comfortably inside Int. */
        const val MAX_SLOT = 10_000_000
    }
}

/** Process-wide allocator backed by SharedPreferences. */
internal object SessionNotificationIds {
    @Volatile private var allocator: NotificationIdAllocator? = null

    fun slotFor(context: Context, key: String): Int {
        val existing = allocator
        if (existing != null) return existing.slotFor(key)
        return synchronized(this) {
            allocator?.slotFor(key) ?: run {
                val prefs = context.applicationContext
                    .getSharedPreferences("notification_ids", Context.MODE_PRIVATE)
                val created = NotificationIdAllocator(
                    initialState = prefs.getString("state", null),
                    persist = { state -> prefs.edit().putString("state", state).apply() },
                )
                allocator = created
                created.slotFor(key)
            }
        }
    }

    /** Notification id for a session (or session:subagent) result. */
    fun notificationId(context: Context, key: String): Int =
        AgentService.RESULT_NOTIFICATION_ID + 1000 + slotFor(context, key)

    /** Request code for one of a session's PendingIntents; [index] < 32. */
    fun requestCode(context: Context, key: String, index: Int): Int =
        slotFor(context, key) * 32 + (index and 31)

    /**
     * Distinct data URI per session+purpose: PendingIntent identity ignores
     * extras, so this (not the request code alone) is what stops two
     * sessions' identical actions overwriting each other.
     */
    fun intentData(key: String, purpose: String): Uri =
        Uri.parse("ah2-notif://session/" + Uri.encode(key) + "/" + Uri.encode(purpose))
}

/** Posts completed-run notifications even when [AgentService] has already stopped. */
object RunResultNotifications {
    fun post(context: Context, result: RunResultNotification) {
        if (!AppNotifications.enabled(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        createChannels(context, manager)
        AppNotifications.post(context, SessionNotificationIds.notificationId(context, resultKey(result)), build(context, result))
    }

    /**
     * Finished and failed runs use separate channels so people can give each
     * its own sound in the system notification settings.
     */
    fun createChannels(context: Context, manager: NotificationManager) {
        manager.createNotificationChannel(
            NotificationChannel(
                AgentService.RESULTS_CHANNEL_ID,
                context.getString(R.string.ui_run_results),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.ui_notified_when_a_background_agent_run_finishes) },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                AgentService.ERRORS_CHANNEL_ID,
                context.getString(R.string.ui_run_errors),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.ui_notified_when_a_background_agent_run_fails) },
        )
    }

    internal fun channelFor(result: RunResultNotification): String =
        if (result.ok) AgentService.RESULTS_CHANNEL_ID else AgentService.ERRORS_CHANNEL_ID

    private fun build(context: Context, result: RunResultNotification): Notification {
        val preview = result.summary.trim().ifBlank { context.getString(R.string.ui_run_finished) }
        val compactPreview = preview.replace('\n', ' ').take(180)
        val intent = Intent(context, MainActivity::class.java)
            .setData(SessionNotificationIds.intentData(resultKey(result), "result"))
            .putExtra(AgentService.EXTRA_SESSION_ID, result.sessionId)
            .putExtra(AgentService.EXTRA_SUBAGENT_CALL_ID, result.subagentCallId)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pendingIntent = PendingIntent.getActivity(
            context,
            SessionNotificationIds.requestCode(context, resultKey(result), INDEX_RESULT),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, channelFor(result))
            .setContentTitle(
                result.notificationTitle ?: if (result.ok) context.getString(R.string.ui_run_finished) else context.getString(R.string.ui_run_needs_attention),
            )
            .setContentText(compactPreview)
            .setSubText(result.title)
            .setStyle(Notification.BigTextStyle().bigText(preview.take(4000)))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    internal fun resultKey(result: RunResultNotification): String =
        result.subagentCallId?.let { "${result.sessionId}:$it" } ?: result.sessionId

    private const val INDEX_RESULT = 17
}

/**
 * Foreground service that keeps the process alive while an agent run (or an
 * interactive terminal) is active and mirrors RuntimeNotifier into the
 * notification. Holds a partial wake lock so minimizing/screen-off doesn't
 * freeze long-running shells.
 */
class AgentService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Acquire arrives on the main thread (onStartCommand), release can
    // arrive from any thread (releaseKeepalive, the IO stop path), so
    // every read/write is guarded and the reference itself is volatile.
    private val wakeLockGuard = Any()
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    private var liveUpdatesEnabled = true

    // Dedupe/throttle state for 9101. The scope is Dispatchers.Main
    // and onCreate/onStartCommand run on the main thread, but that
    // confinement is not relied on silently: every read/write of
    // these three fields happens under this service's monitor
    // (postRunningNotification is @Synchronized, onDestroy and the
    // trailing job synchronize on the same monitor).
    // lastPostedAtMs is a SystemClock.elapsedRealtime() reading.
    private var lastPostedKey: RunningNotificationKey? = null
    private var lastPostedAtMs: Long = 0L
    private var pendingPostJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        current = this
        createChannels()
        // Background running off means this service must not promote
        // itself. When the policy is not ready yet (sticky restart
        // before settings load) startForeground still has to happen
        // promptly, and the policy collector below stops the service
        // as soon as it learns background running is off.
        val policy = (applicationContext as HarnessApp).container.runtimePolicy.state.value
        postRunningNotification(RuntimeNotifier.status.value, force = true)
        if (policy.ready && !policy.runInBackground) {
            android.util.Log.i("AgentService", "runInBackground off, stopping after foreground promotion")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        scope.launch {
            RuntimeNotifier.status.collect { status ->
                runCatching {
                    postRunningNotification(status)
                }.onFailure { logCollectorFailure("status notification", it) }
            }
        }
        scope.launch {
            RuntimeNotifier.active.collect {
                runCatching {
                    postRunningNotification(RuntimeNotifier.status.value)
                }.onFailure { logCollectorFailure("active notification", it) }
            }
        }
        scope.launch {
            var lastActivityPostAtMs: Long? = null
            RuntimeNotifier.activity.collect {
                val nowMs = SystemClock.elapsedRealtime()
                val lastPostAtMs = lastActivityPostAtMs
                if (RuntimeNotifier.active.value &&
                    (lastPostAtMs == null || nowMs - lastPostAtMs >= 15_000)
                ) {
                    lastActivityPostAtMs = nowMs
                    runCatching {
                        postRunningNotification(RuntimeNotifier.status.value)
                    }.onFailure { logCollectorFailure("activity notification", it) }
                }
            }
        }
        scope.launch {
            // Shade-visibility diagnostic only, driven off
            // RuntimeNotifier.active so nothing wakes while idle:
            // on becoming active, wait ~15s while still active, then
            // record whether 9101 is in Android's active list.
            // Never cancels/reposts 9101 and never snoozes, rotates,
            // or regroups it; NotificationDiagnostics reads the
            // recorded ShadeVisibility state.
            RuntimeNotifier.active.collect { active ->
                if (!active) return@collect
                delay(15_000)
                if (!RuntimeNotifier.active.value) return@collect
                runCatching {
                    val nm = getSystemService(NotificationManager::class.java)
                        ?: return@runCatching
                    val visible = nm.activeNotifications.any {
                        it.id == NOTIFICATION_ID && it.packageName == packageName
                    }
                    RuntimeNotifier.recordShadeVisibility(
                        atMs = SystemClock.elapsedRealtime(),
                        result = if (visible) "visible" else
                            "absent while active; likely snoozed or blocked, see diagnostics",
                    )
                }.onFailure { logCollectorFailure("shade visibility diagnostic", it) }
            }
        }
        scope.launch {
            RuntimeNotifier.results.collect { result ->
                runCatching {
                    RunResultNotifications.post(this@AgentService, result)
                }.onFailure { logCollectorFailure("result notification", it) }
            }
        }
        scope.launch {
            RuntimeNotifier.pendingPrompts.collect { prompts ->
                runCatching { refreshPromptAlerts(prompts) }
                    .onFailure { logCollectorFailure("prompt alerts", it) }
                runCatching {
                    postRunningNotification(RuntimeNotifier.status.value)
                }.onFailure { logCollectorFailure("prompt notification", it) }
            }
        }
        scope.launch {
            val container = (applicationContext as HarnessApp).container
            combine(container.runtimePolicy.state, container.settings.settings) { policy, settings -> policy to settings.liveUpdatesEnabled }.collect { (policy, liveUpdates) ->
                if (!policy.ready) return@collect
                if (!policy.runInBackground) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                    return@collect
                }
                liveUpdatesEnabled = liveUpdates && policy.notificationsEnabled
                // A running foreground service must retain its Android-owned notice.
                // Disabling alerts removes task details/actions and Live Update promotion.
                postRunningNotification(RuntimeNotifier.status.value)
                refreshPromptAlerts(RuntimeNotifier.pendingPrompts.value)
            }
        }
    }

    /**
     * Single entry point for every 9101 post. Builds the
     * notification and its key from the same values, then dedupes
     * and throttles via [runningNotificationPostDecision]: identical
     * keys are skipped, text/extra-only changes inside the throttle window get
     * one trailing-edge repost, and promoted/prompt/alerts flips
     * post immediately. Any newer call supersedes (cancels) a
     * pending trailing post. The trailing job never reposts a
     * captured notification: when it fires it re-reads the latest
     * RuntimeNotifier.status and rebuilds/rechecks the key through
     * this same entry point, so it also picks up the then-current
     * active/prompts/policy state.
     */
    @Synchronized
    private fun postRunningNotification(status: AgentRunStatus, force: Boolean = false) {
        val built = buildNotification(status)
        val nowMs = SystemClock.elapsedRealtime()
        // Active -> idle must repost immediately and explicitly
        // clear promotion; never let a promoted card linger idle.
        val forcePost = force ||
            (lastPostedKey?.promoted == true && !built.key.promoted)
        when (runningNotificationPostDecision(
            lastPostedKey = lastPostedKey,
            nextKey = built.key,
            lastPostedAtMs = lastPostedAtMs,
            nowMs = nowMs,
            force = forcePost,
        )) {
            RunningNotificationPostDecision.POST_NOW -> {
                startForegroundWithType(built.notification)
                lastPostedKey = built.key
                lastPostedAtMs = nowMs
                pendingPostJob?.cancel()
                pendingPostJob = null
            }
            RunningNotificationPostDecision.SKIP_DUPLICATE -> {
                // Newest state is what is already posted; a pending
                // trailing post for an older state must not land.
                pendingPostJob?.cancel()
                pendingPostJob = null
            }
            RunningNotificationPostDecision.THROTTLE_TRAILING -> {
                pendingPostJob?.cancel()
                val delayMs = (RUNNING_NOTIFICATION_THROTTLE_MS - (nowMs - lastPostedAtMs))
                    .coerceIn(1L, RUNNING_NOTIFICATION_THROTTLE_MS)
                lateinit var job: Job
                job = scope.launch {
                    delay(delayMs)
                    synchronized(this@AgentService) {
                        if (pendingPostJob === job) pendingPostJob = null
                    }
                    runCatching {
                        postRunningNotification(RuntimeNotifier.status.value)
                    }.onFailure { logCollectorFailure("trailing notification", it) }
                }
                pendingPostJob = job
            }
        }
    }

    /**
     * Android 14+ requires the foreground service type at promotion
     * time. The manifest declares specialUse for this service, so pass
     * the matching type instead of relying on the manifest alone.
     */
    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun logCollectorFailure(what: String, error: Throwable) {
        if (error is CancellationException) throw error
        android.util.Log.e("AgentService", "$what collector failed", error)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if ((applicationContext as HarnessApp).container.runtimePolicy.state.value.let { it.ready && !it.runInBackground }) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_ACQUIRE_WAKELOCK -> if ((applicationContext as HarnessApp).container.runtimePolicy.state.value.canHoldWakeLock) acquireWakeLock()
            ACTION_RELEASE_WAKELOCK -> releaseWakeLock()
            ACTION_STOP -> {
                stopFromNotification()
                return START_NOT_STICKY
            }
        }
        postRunningNotification(RuntimeNotifier.status.value, force = true)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (current === this) current = null
        synchronized(this) {
            pendingPostJob?.cancel()
            pendingPostJob = null
        }
        scope.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        synchronized(wakeLockGuard) {
            // A held lock needs nothing. An expired one (timeout hit
            // while the reference stayed set) must not block reacquire.
            if (wakeLock?.isHeld == true) return
            wakeLock = null
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "harness:agent").apply {
                    // Safety ceiling if a release is ever missed: long
                    // enough for a multi-hour run, short enough that a
                    // leaked lock cannot drain the battery all day.
                    acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            val lock = wakeLock
            wakeLock = null
            runCatching { lock?.let { if (it.isHeld) it.release() } }
        }
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.ui_agent_runs),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = getString(R.string.ui_live_progress_while_the_coding_agent_is) },
        )
        RunResultNotifications.createChannels(this, nm)
        nm.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.ui_action_needed),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = getString(R.string.ui_agent_prompts_you_can_answer_right_from)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    private fun contentIntent(sessionId: String): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .setData(SessionNotificationIds.intentData(sessionId, "open"))
            .putExtra(EXTRA_SESSION_ID, sessionId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this, SessionNotificationIds.requestCode(this, sessionId, INDEX_OPEN), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(status: AgentRunStatus): RunningNotificationPost {
        val text = status.displayText
        val alertsEnabled = AppNotifications.enabled(this)
        val active = RuntimeNotifier.active.value
        // notificationLine takes wall-clock epoch ms; every other
        // timing decision in this file uses elapsedRealtime.
        val extra = if (alertsEnabled && active) {
            RuntimeNotifier.activity.value?.notificationLine(System.currentTimeMillis())
        } else null
        val displayedText = if (alertsEnabled) localizedOptionLabel(text)
            else getString(R.string.background_service_notice)
        val canPostPromotedNotifications =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                NotificationManagerCompat.from(this).canPostPromotedNotifications()
            } else false
        val promoted = shouldPromoteRunningNotification(
            alertsEnabled = alertsEnabled,
            liveUpdatesEnabled = liveUpdatesEnabled,
            active = active,
            isIdle = status == AgentRunStatus.Idle,
            text = text,
            sdkInt = Build.VERSION.SDK_INT,
            canPostPromotedNotifications = canPostPromotedNotifications,
        )
        val shortText = if (promoted) liveUpdateShortText(status) else null
        val prompt = RuntimeNotifier.pendingPrompts.value.firstOrNull()
            ?.takeIf { alertsEnabled }
        // Only prompts that add actions to the live card belong in
        // the dedupe key; QUESTION adds none here.
        val actionPrompt = prompt?.takeIf {
            it.kind == PendingPrompt.Kind.APPROVAL ||
                it.kind == PendingPrompt.Kind.ENVIRONMENT
        }
        val key = RunningNotificationKey(
            displayedText = displayedText,
            extra = extra,
            promoted = promoted,
            shortText = shortText,
            promptKind = actionPrompt?.kind,
            promptSessionId = actionPrompt?.sessionId,
            alertsEnabled = alertsEnabled,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AndroidHarness")
            .setContentText(displayedText)
            // extra (the numbers line) appears once, as subText;
            // bigText below is the displayed status text only.
            .setSubText(extra)
            .setColor(RUNNING_NOTIFICATION_ACCENT)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(appPendingIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setShowWhen(false)
            .addAction(
                NotificationCompat.Action.Builder(
                    0, getString(R.string.settings_action_stop), stopPendingIntent(),
                ).build(),
            )
        // The live card only surfaces actions on this ongoing notification, so a
        // blocked run must expose its answer buttons here too.
        if (prompt != null) {
            when (prompt.kind) {
                PendingPrompt.Kind.APPROVAL -> {
                    // Keep the live card to the two answers the chip promises;
                    // "Always allow" stays on the in-shade alert notification.
                    builder.addAction(compatButton(ACTION_APPROVE, getString(R.string.ui_approve), prompt.sessionId))
                    builder.addAction(compatButton(ACTION_DENY, getString(R.string.ui_deny), prompt.sessionId))
                }
                PendingPrompt.Kind.ENVIRONMENT -> {
                    builder.addAction(compatButton(ACTION_ENV_SKIP, getString(R.string.ui_skip), prompt.sessionId))
                    builder.addAction(compatButton(ACTION_ENV_INSTALL, getString(R.string.settings_action_install), prompt.sessionId))
                }
                PendingPrompt.Kind.QUESTION -> Unit
            }
        }
        // Option A, device-proven necessary: 4.1-103 Option B
        // static segment still produced progressSegments SystemUI
        // spam (851 lines/60s active on S25 Ultra). BigText-only in
        // both branches: zero progress style/segments/extras.
        // Promoted+shortCriticalText only while active; idle
        // explicitly requests no promotion and sets no short text.
        builder.setStyle(
            NotificationCompat.BigTextStyle().bigText(displayedText),
        )
        if (promoted) {
            builder.setRequestPromotedOngoing(true)
            shortText?.let { builder.setShortCriticalText(it) }
        } else {
            builder.setRequestPromotedOngoing(false)
        }
        return RunningNotificationPost(key, builder.build())
    }

    private fun appPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        OPEN_APP_REQUEST_CODE,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun stopPendingIntent(): PendingIntent = PendingIntent.getService(
        this,
        STOP_REQUEST_CODE,
        Intent(this, AgentService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun stopFromNotification() {
        scope.launch(Dispatchers.IO) {
            val container = (applicationContext as? HarnessApp)?.container
            runCatching { container?.telegram?.stopAndPause() }
            runCatching { container?.runManager?.stopAllAndJoin() }
            runCatching { container?.terminal?.stopTerminal() }
            runCatching { container?.backgroundProcesses?.killAll() }
            releaseWakeLock()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            Process.killProcess(Process.myPid())
        }
    }

    // ------------------------------------------------------------------
    // Answerable "action needed" alerts
    // ------------------------------------------------------------------

    /** Tags of alerts currently posted, so removed prompts get cancelled. */
    private var shownAlertTags: Set<String> = emptySet()

    private fun refreshPromptAlerts(prompts: List<PendingPrompt>) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val visiblePrompts = prompts.takeIf { AppNotifications.enabled(this) }.orEmpty()
        val tags = visiblePrompts.map { it.sessionId }.toSet()
        (shownAlertTags - tags).forEach { nm.cancel(it, ALERT_NOTIFICATION_ID) }
        visiblePrompts.forEach { AppNotifications.post(this, ALERT_NOTIFICATION_ID, buildActionNeeded(it), it.sessionId) }
        shownAlertTags = tags
    }

    private fun buildActionNeeded(p: PendingPrompt): Notification {
        val body = buildString {
            append(p.headline)
            p.detail?.let { append("\n\n").append(it) }
        }
        val builder = Notification.Builder(this, ALERT_CHANNEL_ID)
            // Prompt text can contain commands and file paths, keep it
            // off the lock screen even on installs where the channel
            // was already created with the old visibility.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(
                when (p.kind) {
                    PendingPrompt.Kind.APPROVAL -> getString(R.string.ui_approval_needed)
                    PendingPrompt.Kind.QUESTION -> getString(R.string.ui_agent_asks)
                    PendingPrompt.Kind.ENVIRONMENT -> getString(R.string.settings_search_linux_title)
                },
            )
            .setContentText("${p.sessionTitle}: ${p.headline}")
            .setStyle(Notification.BigTextStyle().bigText("${p.sessionTitle}\n\n$body"))
            .setContentIntent(contentIntent(p.sessionId))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)

        when (p.kind) {
            PendingPrompt.Kind.APPROVAL -> {
                builder.addAction(button(ACTION_DENY, getString(R.string.ui_deny), p.sessionId))
                builder.addAction(button(ACTION_APPROVE, getString(R.string.ui_approve), p.sessionId))
                builder.addAction(button(ACTION_APPROVE_ALWAYS, getString(R.string.ui_always_allow), p.sessionId))
            }

            PendingPrompt.Kind.ENVIRONMENT -> {
                builder.addAction(button(ACTION_ENV_SKIP, getString(R.string.ui_skip), p.sessionId))
                builder.addAction(button(ACTION_ENV_INSTALL, getString(R.string.settings_action_install), p.sessionId))
            }

            PendingPrompt.Kind.QUESTION -> {
                // Predefined options become buttons; a free-text quick-reply
                // field covers everything else (and longer option lists).
                p.options.take(MAX_OPTION_BUTTONS).forEachIndexed { index, option ->
                    builder.addAction(
                        Notification.Action.Builder(
                            null as Icon?, option,
                            answerPendingIntent(p.sessionId, index, option),
                        ).build(),
                    )
                }
                val remoteInput = RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY_TEXT)
                    .setLabel(getString(R.string.ui_your_answer))
                    .build()
                val replyAction = Notification.Action.Builder(
                    null as Icon?, "Reply…",
                    answerPendingIntent(p.sessionId, MAX_OPTION_BUTTONS, null),
                ).addRemoteInput(remoteInput).build()
                builder.addAction(replyAction)
            }
        }
        return builder.build()
    }

    /**
     * Broadcast [PendingIntent] for one notification button. Identity is
     * per session+action via a distinct data URI plus an allocated request
     * code, because extras are not part of PendingIntent identity and two
     * sessions' identical actions would otherwise overwrite each other.
     */
    private fun button(action: String, label: String, sessionId: String): Notification.Action =
        Notification.Action.Builder(null as Icon?, label, actionPendingIntent(action, sessionId)).build()

    private fun compatButton(action: String, label: String, sessionId: String): NotificationCompat.Action =
        NotificationCompat.Action.Builder(0, label, actionPendingIntent(action, sessionId)).build()

    private fun actionPendingIntent(action: String, sessionId: String): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            SessionNotificationIds.requestCode(this, sessionId, actionIndex(action)),
            Intent(this, NotificationActionReceiver::class.java)
                .setAction(action)
                .setData(SessionNotificationIds.intentData(sessionId, action))
                .putExtra(EXTRA_SESSION_ID, sessionId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * [PendingIntent] delivering one ask_user answer: either a predefined
     * [optionText] carried on the intent, or (when null) a RemoteInput
     * quick-reply, which is why this one must stay FLAG_MUTABLE.
     */
    private fun answerPendingIntent(sessionId: String, slot: Int, optionText: String?): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            SessionNotificationIds.requestCode(this, sessionId, slot),
            Intent(this, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_ANSWER)
                .setData(SessionNotificationIds.intentData(sessionId, "answer:$slot"))
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .apply { optionText?.let { putExtra(NotificationActionReceiver.EXTRA_ANSWER_TEXT, it) } },
            if (optionText == null) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            },
        )

    /** Fixed request-code index per notification action; answers use 0..3. */
    private fun actionIndex(action: String): Int = when (action) {
        ACTION_APPROVE -> 8
        ACTION_DENY -> 9
        ACTION_APPROVE_ALWAYS -> 10
        ACTION_ENV_INSTALL -> 11
        ACTION_ENV_SKIP -> 12
        else -> 13
    }

    companion object {
        const val CHANNEL_ID = "agent_runs"
        const val RESULTS_CHANNEL_ID = "run_results"
        const val ERRORS_CHANNEL_ID = "run_errors"
        const val ALERT_CHANNEL_ID = "action_needed"
        const val NOTIFICATION_ID = 9101
        const val RESULT_NOTIFICATION_ID = 9102


        /**
         * Alert id shared by all sessions, notifications are keyed by the
         * session id as TAG + this id, so parallel runs don't clobber each other.
         */
        const val ALERT_NOTIFICATION_ID = 9103

        /** ask_user option buttons shown before falling back to free-text reply. */
        const val MAX_OPTION_BUTTONS = 3

        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_SUBAGENT_CALL_ID = "subagent_call_id"

        /** Wake lock safety ceiling: 4 hours, down from 12. */
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60 * 60 * 1000

        private const val ACTION_START = "com.androidharness.app.action.START_BACKGROUND"
        private const val ACTION_ACQUIRE_WAKELOCK = "com.androidharness.app.action.ACQUIRE_WAKELOCK"
        private const val ACTION_RELEASE_WAKELOCK = "com.androidharness.app.action.RELEASE_WAKELOCK"
        private const val ACTION_STOP = "com.androidharness.app.action.STOP_APP"
        private const val INDEX_OPEN = 16
        private const val OPEN_APP_REQUEST_CODE = 9104
        private const val STOP_REQUEST_CODE = 9105

        @Volatile private var current: AgentService? = null

        fun stop(context: Context) { context.stopService(Intent(context, AgentService::class.java)) }

        fun startPersistent(context: Context) {
            if ((context.applicationContext as? HarnessApp)?.container?.runtimePolicy?.state?.value?.runInBackground != true) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AgentService::class.java).setAction(ACTION_START),
                )
            }.onSuccess { RuntimeNotifier.recordStartError(null) }
                .onFailure {
                    RuntimeNotifier.recordStartError(it.message ?: it.javaClass.simpleName)
                    android.util.Log.e("AgentService", "foreground start failed", it)
                }
        }

        fun acquireKeepalive(context: Context) {
            if ((context.applicationContext as? HarnessApp)?.container?.runtimePolicy?.state?.value?.runInBackground != true) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AgentService::class.java).setAction(ACTION_ACQUIRE_WAKELOCK),
                )
            }.onSuccess { RuntimeNotifier.recordStartError(null) }
                .onFailure {
                    RuntimeNotifier.recordStartError(it.message ?: it.javaClass.simpleName)
                    android.util.Log.e("AgentService", "foreground start failed", it)
                }
        }

        fun releaseKeepalive(context: Context) {
            // Releasing the last task must never resurrect a service stopped by the user.
            current?.releaseWakeLock()
        }
    }
}
