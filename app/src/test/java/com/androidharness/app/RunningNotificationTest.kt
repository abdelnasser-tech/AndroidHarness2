package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Notification 9101 pins after the One UI SystemUI spam-loop fix.
 * The card stays the OG form (agent_runs at IMPORTANCE_LOW, id 9101,
 * ongoing service card with Stop, no group, no snooze, no Samsung
 * automation extra, no priority/visibility overrides), but the bug
 * pins are gone: no indeterminate ProgressStyle, promotion is gated
 * on canPostPromotedNotifications(), every post is deduped/throttled
 * through postRunningNotification, and the watchdog no longer
 * cancels/reposts or polls while idle.
 *
 * Option B failed on device: 4.1-103 unsnoozed, 60s active shade
 * logcat on S25 Ultra showed progressSegments 851 lines
 * (14.18/s, SystemUI Bundle Parcelable[]/ArrayList). Option A is
 * now pinned: BigText-only promoted and idle, zero progress
 * style/segments/extras, promoted+shortCriticalText active only,
 * idle explicitly not promoted. Do not re-snooze 9101. CI green
 * is not One UI device proof.
 *
 * Scope: notification only. Nothing here touches cache identity,
 * cache prefix, frozen schemas, keepalive, routing, or labels, so
 * Muse Ember 1.1 prompt-cache behavior is unchanged.
 *
 * No Robolectric: the pure decision/key functions are exercised
 * directly and the builder shape is pinned by source assertions.
 * No test here claims a real Notification was built.
 */
class RunningNotificationTest {

    private val source: String =
        File("src/main/java/com/androidharness/app/AgentService.kt")
            .readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("//") || line.startsWith("*")
            }
            .joinToString("\n")

    private fun slice(from: String, until: String): String {
        val start = source.indexOf(from)
        assertTrue("marker not found: $from", start >= 0)
        val end = source.indexOf(until, start)
        assertTrue("marker not found after $from: $until", end > start)
        return source.substring(start, end)
    }

    private fun window(from: String, length: Int): String {
        val start = source.indexOf(from)
        assertTrue("marker not found: $from", start >= 0)
        return source.substring(start, minOf(source.length, start + length))
    }

    private fun occurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    private val build: String
        get() = slice("private fun buildNotification", "private fun appPendingIntent")

    private val post: String
        get() = slice(
            "private fun postRunningNotification",
            "private fun startForegroundWithType",
        )

    // ---- Pure-test fixtures: keys/decisions constructed directly. ----

    private fun key(
        displayedText: String = "Working",
        extra: String? = "numbers",
        promoted: Boolean = true,
        shortText: String? = "Working",
        promptKind: PendingPrompt.Kind? = null,
        promptSessionId: String? = null,
        alertsEnabled: Boolean = true,
    ): RunningNotificationKey = RunningNotificationKey(
        displayedText, extra, promoted, shortText, promptKind, promptSessionId,
        alertsEnabled,
    )

    private fun decision(
        previous: RunningNotificationKey?,
        next: RunningNotificationKey,
        lastPostedAtMs: Long = 10_000,
        nowMs: Long = 10_001,
        force: Boolean = false,
    ): RunningNotificationPostDecision = runningNotificationPostDecision(
        previous, next, lastPostedAtMs, nowMs, force,
    )

    private fun promotedDecision(
        alertsEnabled: Boolean = true,
        liveUpdatesEnabled: Boolean = true,
        active: Boolean = true,
        isIdle: Boolean = false,
        text: String = "Working",
        sdkInt: Int = 36, // Build.VERSION_CODES.BAKLAVA
        canPostPromotedNotifications: Boolean = true,
    ): Boolean = shouldPromoteRunningNotification(
        alertsEnabled = alertsEnabled,
        liveUpdatesEnabled = liveUpdatesEnabled,
        active = active,
        isIdle = isIdle,
        text = text,
        sdkInt = sdkInt,
        canPostPromotedNotifications = canPostPromotedNotifications,
    )

    // ---- Channel / OG form pins (retained). ----

    @Test
    fun `OG channel and id retained exactly`() {
        assertEquals("agent_runs", AgentService.CHANNEL_ID)
        assertEquals(9101, AgentService.NOTIFICATION_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.RESULTS_CHANNEL_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.ERRORS_CHANNEL_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.ALERT_CHANNEL_ID)
        val channels = slice("private fun createChannels()", "private fun contentIntent")
        val running = channels.substring(
            channels.indexOf("CHANNEL_ID,"),
            channels.indexOf("RunResultNotifications.createChannels"),
        )
        assertTrue(running.contains("NotificationManager.IMPORTANCE_LOW"))
        assertFalse(running.contains("IMPORTANCE_HIGH"))
        assertFalse(channels.contains("deleteNotificationChannel"))
        assertFalse(source.contains("agent_runs_v"))
    }

    @Test
    fun `builder is BigText only with zero progress extras`() {
        val build = build
        assertTrue(build.contains("NotificationCompat.Builder(this, CHANNEL_ID)"))
        assertTrue(build.contains(".setContentTitle(\"AndroidHarness\")"))
        assertTrue(build.contains(".setContentText(displayedText)"))
        assertTrue(build.contains(".setOnlyAlertOnce(true)"))
        assertTrue(build.contains(".setOngoing(true)"))
        assertTrue(build.contains(".setAutoCancel(false)"))
        assertTrue(build.contains(".setCategory(NotificationCompat.CATEGORY_SERVICE)"))
        assertTrue(build.contains(".setShowWhen(false)"))
        assertTrue(build.contains("getString(R.string.settings_action_stop)"))
        // Prompt actions stay on the live card; QUESTION adds none.
        assertTrue(build.contains("PendingPrompt.Kind.APPROVAL"))
        assertTrue(build.contains("PendingPrompt.Kind.ENVIRONMENT"))
        assertTrue(build.contains("PendingPrompt.Kind.QUESTION"))

        // Option A: exactly one BigText style, zero progress
        // style/segment/progress calls anywhere in source.
        assertEquals(1, occurrences(build, ".setStyle("))
        assertTrue(build.contains(
            "NotificationCompat.BigTextStyle().bigText(displayedText)"))
        assertFalse(source.contains("ProgressStyle"))
        assertFalse(source.contains("addProgressSegment"))
        assertFalse(source.contains("Segment("))
        assertFalse(source.contains("setProgress"))
        assertFalse(source.contains("setProgressIndeterminate"))
        assertFalse(source.contains("progressSegments"))
        assertFalse(source.contains("setStyledByProgress"))
        assertFalse(build.contains("TrackerIcon"))
        // Accent once in builder: setColor only.
        assertEquals(1, occurrences(build, "RUNNING_NOTIFICATION_ACCENT"))
        // Promoted active only; idle explicitly not promoted.
        assertEquals(1, occurrences(build, ".setRequestPromotedOngoing(true)"))
        assertEquals(1, occurrences(build, ".setRequestPromotedOngoing(false)"))
        assertEquals(1, occurrences(build, ".setShortCriticalText("))
        assertTrue(build.indexOf("if (promoted)") <
            build.indexOf(".setRequestPromotedOngoing(true)"))
        assertTrue(build.indexOf(".setRequestPromotedOngoing(true)") <
            build.indexOf(".setRequestPromotedOngoing(false)"))
        // Active -> idle forced repost clears promotion promptly.
        assertTrue(post.contains(
            "lastPostedKey?.promoted == true && !built.key.promoted"))
        assertTrue(post.contains("force = forcePost"))
        assertFalse(build.contains("setGroup("))
        assertFalse(build.contains("ongoingActivityNoti"))
        assertFalse(build.contains("setPriority("))
        assertFalse(build.contains("setVisibility("))
        assertFalse(build.contains("setForegroundServiceBehavior("))
        assertFalse(source.contains("SHADE_NOTIFICATION_ID"))
        assertFalse(source.contains("shouldPostShadeCompanion"))
        assertFalse(source.contains("RUNNING_GROUP"))

        // extra (the numbers line) appears once, as subtext only;
        // bigText is the displayed status text alone.
        assertEquals(1, occurrences(build, ".setSubText(extra)"))
        assertFalse(build.contains("listOfNotNull"))
        assertFalse(build.contains("joinToString"))

        // One named accent constant, exact red; literal once.
        assertEquals(0xFFFF0000.toInt(), RUNNING_NOTIFICATION_ACCENT)
        assertEquals(1, occurrences(source, "0xFFFF0000"))
        assertTrue(build.contains(".setColor(RUNNING_NOTIFICATION_ACCENT)"))

        // The key is built in the builder from the same values it
        // renders, never a parallel computation that can drift.
        assertTrue(build.contains("RunningNotificationKey("))
        assertTrue(build.contains("displayedText = displayedText"))
        assertTrue(build.contains("extra = extra"))
        assertTrue(build.contains("promoted = promoted"))
        assertTrue(build.contains("shortText = shortText"))
        assertTrue(build.contains("alertsEnabled = alertsEnabled"))
    }

    // ---- Promoted decision: both canPost branches, pure. ----

    @Test
    fun `promoted decision requires every gate including canPost`() {
        // All gates open, canPost true: promoted (BigText path).
        assertTrue(promotedDecision())
        // canPost false: not promoted, even with everything else open.
        // Combined with the builder pin above (else-branch BigText,
        // single setStyle), this is the plain BigText ongoing card
        // with explicit no-promotion and no progress extras.
        assertFalse(promotedDecision(canPostPromotedNotifications = false))
        // Every other gate independently blocks promotion.
        assertFalse(promotedDecision(alertsEnabled = false))
        assertFalse(promotedDecision(liveUpdatesEnabled = false))
        assertFalse(promotedDecision(active = false))
        assertFalse(promotedDecision(isIdle = true))
        assertFalse(promotedDecision(text = ""))
        assertFalse(promotedDecision(text = "   "))
        assertFalse(promotedDecision(sdkInt = 35)) // pre-BAKLAVA
    }

    @Test
    fun `builder computes shared values and gates promotion on canPost`() {
        val build = build
        assertTrue(build.contains("AppNotifications.enabled(this)"))
        assertTrue(build.contains("RuntimeNotifier.active.value"))
        assertTrue(build.contains("Build.VERSION.SDK_INT"))
        assertTrue(build.contains("Build.VERSION_CODES.BAKLAVA"))
        assertTrue(build.contains("NotificationManagerCompat.from(this)"))
        assertTrue(build.contains(".canPostPromotedNotifications()"))
        assertTrue(build.contains("shouldPromoteRunningNotification("))
        assertTrue(build.contains("isIdle = status == AgentRunStatus.Idle"))
        // Short text exists only when promoted, and the same value
        // feeds the builder and the key.
        assertTrue(build.contains("if (promoted) liveUpdateShortText(status) else null"))
        // Numbers extra preserved, computed once for builder and key.
        assertTrue(build.contains("notificationLine(System.currentTimeMillis())"))
        // Only action-bearing prompts enter the key; QUESTION does not.
        assertTrue(build.contains("PendingPrompt.Kind.APPROVAL"))
        assertTrue(build.contains("PendingPrompt.Kind.ENVIRONMENT"))
        // The dedupe decision itself is consulted in the entry point.
        assertTrue(post.contains("runningNotificationPostDecision("))
    }

    // ---- Dedupe entry point routing. ----

    @Test
    fun `channels exist before forced post in onCreate and onStartCommand forces`() {
        val onCreate = slice("override fun onCreate()", "private fun startForegroundWithType")
        val createAt = onCreate.indexOf("createChannels()")
        val postAt = onCreate.indexOf("postRunningNotification(")
        assertTrue("createChannels() missing from onCreate", createAt >= 0)
        assertTrue("forced post missing from onCreate", postAt >= 0)
        assertTrue("channels must be created before promotion", createAt < postAt)
        val onStart = slice("override fun onStartCommand", "override fun onBind")
        assertTrue(
            onStart.contains(
                "postRunningNotification(RuntimeNotifier.status.value, force = true)",
            ),
        )
        // Exactly the two forced call sites, no others.
        assertEquals(
            2,
            occurrences(
                source,
                "postRunningNotification(RuntimeNotifier.status.value, force = true)",
            ),
        )
    }

    @Test
    fun `every collector posts through the dedupe entry point only`() {
        // The single direct startForeground post lives inside
        // postRunningNotification; no collector builds/posts directly.
        // Two occurrences total: the definition and that one call.
        assertEquals(2, occurrences(source, "startForegroundWithType("))
        // Definition + onCreate + onStartCommand + status + active +
        // activity + pendingPrompts + policy/settings + trailing repost.
        assertTrue(occurrences(source, "postRunningNotification(") >= 9)
        assertTrue(source.contains("postRunningNotification(status)"))
        // active, activity, pendingPrompts, policy/settings, trailing.
        assertTrue(
            occurrences(
                source,
                "postRunningNotification(RuntimeNotifier.status.value)",
            ) >= 5,
        )
        // Activity collector keeps its 5,000 ms gate, on the monotonic
        // clock, and still routes through the dedupe entry point.
        val activity = window("RuntimeNotifier.activity.collect", 1000)
        assertTrue(activity.contains("5_000"))
        assertTrue(activity.contains("SystemClock.elapsedRealtime()"))
        assertTrue(activity.contains("postRunningNotification(RuntimeNotifier.status.value)"))
        assertFalse(activity.contains("System.currentTimeMillis"))
    }

    // ---- Pure dedupe decision. ----

    @Test
    fun `dedupe first post posts and identical key never reposts unless forced`() {
        assertEquals(
            RunningNotificationPostDecision.POST_NOW,
            decision(null, key(), lastPostedAtMs = 0, nowMs = 0),
        )
        // Identical key: no repost inside or far outside the window.
        assertEquals(
            RunningNotificationPostDecision.SKIP_DUPLICATE,
            decision(key(), key(), nowMs = 10_001),
        )
        assertEquals(
            RunningNotificationPostDecision.SKIP_DUPLICATE,
            decision(key(), key(), nowMs = 1_000_000),
        )
        // A QUESTION prompt adds no actions and never enters the key,
        // so it is identical to the no-prompt key and cannot repost.
        assertEquals(key(), key(promptKind = null, promptSessionId = null))
        // Force posts even with an identical key (onCreate/onStartCommand
        // must always reach startForeground promptly).
        assertEquals(
            RunningNotificationPostDecision.POST_NOW,
            decision(key(), key(), nowMs = 10_001, force = true),
        )
        assertEquals(
            RunningNotificationPostDecision.POST_NOW,
            decision(null, key(), lastPostedAtMs = 0, nowMs = 0, force = true),
        )
    }

    @Test
    fun `dedupe throttles text extra and short text changes to one per 15 seconds`() {
        assertEquals(15_000L, RUNNING_NOTIFICATION_THROTTLE_MS)
        val previous = key()
        val postNow = RunningNotificationPostDecision.POST_NOW
        val trailing = RunningNotificationPostDecision.THROTTLE_TRAILING
        // Text-only change: deferred before 15,000 ms, posts at/after.
        assertEquals(
            trailing,
            decision(previous, key(displayedText = "Thinking"), nowMs = 24_999),
        )
        assertEquals(
            postNow,
            decision(previous, key(displayedText = "Thinking"), nowMs = 25_000),
        )
        assertEquals(
            postNow,
            decision(previous, key(displayedText = "Thinking"), nowMs = 25_001),
        )
        // Extra-only (numbers line) and short-text-only changes throttle too.
        assertEquals(
            trailing,
            decision(previous, key(extra = "other numbers"), nowMs = 10_500),
        )
        assertEquals(
            postNow,
            decision(previous, key(extra = "other numbers"), nowMs = 25_000),
        )
        assertEquals(trailing, decision(previous, key(extra = null), nowMs = 10_500))
        assertEquals(
            trailing,
            decision(previous, key(shortText = "Thinking"), nowMs = 10_500),
        )
        assertEquals(
            postNow,
            decision(previous, key(shortText = "Thinking"), nowMs = 25_000),
        )
        // Elapsed-realtime values never run backwards; if they ever
        // appeared to, a text change still must not slip through.
        assertEquals(
            trailing,
            decision(previous, key(displayedText = "Thinking"), nowMs = 9_000),
        )
    }

    @Test
    fun `dedupe posts promoted flips prompt changes and alerts changes immediately`() {
        val postNow = RunningNotificationPostDecision.POST_NOW
        // Idle-to-active and active-to-idle flips post inside the window.
        val idle = key(promoted = false, shortText = null)
        val active = key(promoted = true, shortText = "Working")
        assertEquals(postNow, decision(idle, active, nowMs = 10_001))
        assertEquals(postNow, decision(active, idle, nowMs = 10_001))
        // Prompt appearing, changing kind, changing session, clearing.
        val approval = key(
            promptKind = PendingPrompt.Kind.APPROVAL, promptSessionId = "session-1",
        )
        assertEquals(postNow, decision(key(), approval, nowMs = 10_001))
        assertEquals(postNow, decision(approval, key(), nowMs = 10_001))
        assertEquals(
            postNow, decision(
                approval,
                key(
                    promptKind = PendingPrompt.Kind.ENVIRONMENT,
                    promptSessionId = "session-1",
                ),
                nowMs = 10_001,
            ),
        )
        assertEquals(
            postNow, decision(
                approval,
                key(
                    promptKind = PendingPrompt.Kind.APPROVAL,
                    promptSessionId = "session-2",
                ),
                nowMs = 10_001,
            ),
        )
        // Alerts toggling changes what may be shown; never throttle it.
        assertEquals(postNow, decision(key(), key(alertsEnabled = false), nowMs = 10_001))
        assertEquals(
            postNow, decision(key(alertsEnabled = false), key(), nowMs = 10_001),
        )
    }

    // ---- Thread safety, trailing edge, monotonic clock. ----

    @Test
    fun `dedupe state is guarded trailing repost rereads latest and onDestroy cancels`() {
        assertTrue(source.contains("private var lastPostedKey"))
        assertTrue(source.contains("private var lastPostedAt"))
        assertTrue(source.contains("private var pendingPostJob"))
        val post = post
        val postStart = source.indexOf("private fun postRunningNotification")
        val head = source.substring(maxOf(0, postStart - 200), postStart)
        // Main-thread confinement must be enforced, or the state must
        // be lock-guarded; silently relying on Dispatchers.Main fails.
        assertTrue(
            head.contains("@Synchronized") ||
                post.contains("synchronized(") ||
                post.contains("Looper.getMainLooper()"),
        )
        // Throttle clock is monotonic; wall clock only feeds the
        // numbers line, never the throttle/activity/diagnostic gates.
        // Exactly one wall-clock call site remains in the file.
        assertTrue(post.contains("SystemClock.elapsedRealtime()"))
        assertEquals(1, occurrences(source, "System.currentTimeMillis()"))
        assertEquals(
            1,
            occurrences(source, "notificationLine(System.currentTimeMillis())"),
        )
        // Trailing edge: clamped delay, superseded by newer posts
        // (cancel or generation check), and re-reads the latest
        // status instead of reposting a captured stale notification.
        assertTrue(post.contains("delay("))
        assertTrue(
            post.contains("coerceIn(1L, 1_000L)") ||
                post.contains("coerceIn(1L, RUNNING_NOTIFICATION_THROTTLE_MS)"),
        )
        assertTrue(
            post.contains("pendingPostJob?.cancel()") || post.contains("generation"),
        )
        assertTrue(post.contains("postRunningNotification(RuntimeNotifier.status.value)"))
        // Pending trailing post dies with the service.
        val onDestroy = slice("override fun onDestroy()", "private fun acquireWakeLock")
        assertTrue(onDestroy.contains("pendingPostJob?.cancel()"))
        assertTrue(onDestroy.contains("scope.cancel()"))
    }

    // ---- Watchdog: no cancel/repost, no idle polling. ----

    @Test
    fun `shade visibility check is read only and app never snoozes 9101`() {
        val diagnostics = File(
            "src/main/java/com/androidharness/app/ui/settings/NotificationDiagnostics.kt")
            .readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("//") || line.startsWith("*")
            }
            .joinToString("\n")
        assertTrue(source.contains("val shadeVisibility"))
        assertTrue(source.contains("recordShadeVisibility("))
        assertTrue(source.contains("activeNotifications"))
        assertTrue(source.contains("15_000"))
        for (text in listOf(source, diagnostics)) {
            for (banned in listOf(
                "ShadeHeal", "shadeHeal", "recordShadeHeal", "attempts",
                "snoozeNotification", ".snooze(", "cmd notification snooze",
                "cmd notification unsnooze", "cancel(NOTIFICATION_ID",
                "cancel(null, NOTIFICATION_ID", ".cancel(9101", "cancelAll(",
                "deleteNotificationChannel", "while (true)", "cancel+repost",
            )) assertFalse(banned, text.contains(banned))
        }
        for (banned in listOf(
            ".notify(", ".cancel(", "createNotificationChannel",
            "startForeground", "postRunningNotification",
        )) assertFalse(banned, diagnostics.contains(banned))
        val mainFiles = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(mainFiles.size > 100)
        assertTrue(mainFiles.any { it.name == "AgentService.kt" })
        mainFiles.forEach { file ->
            val text = file.readLines().filterNot {
                val line = it.trimStart()
                line.startsWith("//") || line.startsWith("*")
            }.joinToString("\n")
            assertFalse(file.path, text.contains("snoozeNotification"))
            assertFalse(file.path, text.contains("cmd notification snooze"))
            assertFalse(file.path, text.contains("cmd notification unsnooze"))
        }
    }

    @Test
    fun `keep alive toggle does not block foreground service start`() {
        val acquire = slice("fun acquireKeepalive", "fun releaseKeepalive")
        assertTrue(acquire.contains("runInBackground"))
        assertFalse(acquire.contains("canHoldWakeLock"))
    }
}
