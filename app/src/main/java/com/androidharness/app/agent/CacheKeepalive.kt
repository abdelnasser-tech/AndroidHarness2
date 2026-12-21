package com.androidharness.app.agent

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.androidharness.app.AppContainer
import com.androidharness.app.HarnessApp
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.MetaReasoningSummary
import com.androidharness.app.llm.ModelsDev
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Pure economics and eligibility rules for Meta cache keepalive. */
internal object CacheKeepalivePolicy {
    const val MIN_CONTEXT_TOKENS = 100_000
    const val MAX_PING_COST_USD = 0.01
    const val MAX_TOTAL_COST_USD = 0.05
    const val MAX_DURATION_MS = 6L * 60L * 60L * 1_000L
    val INTERVALS = listOf(10, 15, 25, 30, 45, 60)
    val MAX_PINGS = listOf(4, 8, 12, 24, 36)

    data class Economics(
        val cachedPingCostUsd: Double,
        val coldMissExtraUsd: Double,
        val breakEvenPings: Double,
    )

    fun economics(model: String, inputTokens: Int): Economics? {
        // Default-on background spending is deliberately Ember 1.1 only.
        // Spark break-even is much tighter and Wonder is far more expensive;
        // unknown or tiered prices never qualify.
        if (model != "muse-ember-1.1" || inputTokens < MIN_CONTEXT_TOKENS) return null
        val prices = ModelsDev.metaCachePrices(model, inputTokens.toLong()) ?: return null
        val cached = inputTokens * (prices.read ?: prices.input) / 1_000_000.0
        val coldExtra = inputTokens * (prices.input - (prices.read ?: prices.input)) / 1_000_000.0
        if (cached <= 0.0 || cached > MAX_PING_COST_USD || coldExtra < cached * 10.0) return null
        return Economics(cached, coldExtra, coldExtra / cached)
    }

    fun eligible(config: ProviderConfig, inputTokens: Int): Boolean =
        PromptCachePolicy.isMeta(config.baseUrl) &&
            config.type in setOf(ProviderType.OPENAI_COMPAT, ProviderType.OPENAI_RESPONSES) &&
            economics(config.model, inputTokens) != null

    fun intervalMinutes(value: Int): Int = value.takeIf { it in INTERVALS } ?: 10
    fun maxPings(value: Int): Int = value.takeIf { it in MAX_PINGS } ?: 24

    /**
     * Model and context aware spend cap. Eviction and routing are
     * probabilistic, so never spend close to the full cold-miss saving:
     * cap one idle period at 75 percent of that saving and 5 cents.
     * At 850k Ember tokens this is about $0.043, roughly 25 cached pings.
     */
    fun maxTotalCostUsd(economics: Economics): Double =
        minOf(MAX_TOTAL_COST_USD, economics.coldMissExtraUsd * 0.75)

    fun shouldContinue(
        pingsSent: Int,
        maxPings: Int,
        startedAt: Long,
        now: Long,
        spentUsd: Double,
        nextPingCostUsd: Double,
        maxTotalCostUsd: Double = MAX_TOTAL_COST_USD,
    ): Boolean = pingsSent < maxPings(maxPings) &&
        now - startedAt < MAX_DURATION_MS &&
        spentUsd + nextPingCostUsd <= maxTotalCostUsd
}

internal fun cacheKeepaliveMessages(
    captured: List<ChatMessage>,
    persistedAfterCapture: List<ChatMessage>,
): List<ChatMessage> {
    val stable = captured.filterNot { it.ephemeral }
    val capturedIds = stable.map { it.id }.toSet()
    val finalTurn = persistedAfterCapture.filter { it.id !in capturedIds }
    return stable + finalTurn + ChatMessage(
        role = Role.USER,
        text = "Cache keepalive. Reply OK. Do not call tools.",
        ephemeral = true,
    )
}

internal fun cacheKeepaliveOptions(
    captured: RequestOptions,
    summary: MetaReasoningSummary,
): RequestOptions = captured.copy(
    maxOutputTokens = 128,
    thinking = ThinkingLevel.OFF,
    cacheClass = "keepalive",
    // The wire key must remain the main-turn key. Diagnostics and usage use
    // keepalive, while routing deliberately stays in the main class.
    cacheRoutingClass = captured.cacheRoutingClass ?: captured.cacheClass,
    cacheStrip = 0,
    metaReasoningSummary = summary,
    forceThinkingOff = false,
)

data class CacheKeepaliveStatus(
    val state: String = "idle",
    val sessionId: String? = null,
    val model: String? = null,
    val pingsSent: Int = 0,
    val lastPingAt: Long = 0L,
    val lastInputTokens: Int = 0,
    val lastCachedTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val totalCostUsd: Double = 0.0,
    val nextPingAt: Long = 0L,
    val detail: String = "",
) {
    val lastHitPercent: Double
        get() = if (lastInputTokens > 0) lastCachedTokens * 100.0 / lastInputTokens else 0.0
}

/**
 * One-chat Meta cache keepalive. The exact request prefix lives only in
 * SideContexts memory. Persisted state contains ids, counts, times, and cost,
 * never prompt text or credentials. If Android kills the process, the worker
 * stops instead of reconstructing a different prefix and billing a cold call.
 */
class CacheKeepaliveManager(
    private val context: Context,
    private val container: AppContainer,
) {
    private val prefs = context.getSharedPreferences("cache_keepalive", Context.MODE_PRIVATE)
    private val mutableStatus = MutableStateFlow(loadStatus())
    val status: StateFlow<CacheKeepaliveStatus> = mutableStatus

    private fun loadStatus(): CacheKeepaliveStatus = CacheKeepaliveStatus(
        state = prefs.getString("state", "idle") ?: "idle",
        sessionId = prefs.getString("sessionId", null),
        model = prefs.getString("model", null),
        pingsSent = prefs.getInt("pingsSent", 0),
        lastPingAt = prefs.getLong("lastPingAt", 0L),
        lastInputTokens = prefs.getInt("lastInputTokens", 0),
        lastCachedTokens = prefs.getInt("lastCachedTokens", 0),
        lastCostUsd = prefs.getFloat("lastCostUsd", 0f).toDouble(),
        totalCostUsd = prefs.getFloat("totalCostUsd", 0f).toDouble(),
        nextPingAt = prefs.getLong("nextPingAt", 0L),
        detail = prefs.getString("detail", "") ?: "",
    )

    private fun save(status: CacheKeepaliveStatus) {
        mutableStatus.value = status
        prefs.edit()
            .putString("state", status.state)
            .putString("sessionId", status.sessionId)
            .putString("model", status.model)
            .putInt("pingsSent", status.pingsSent)
            .putLong("lastPingAt", status.lastPingAt)
            .putInt("lastInputTokens", status.lastInputTokens)
            .putInt("lastCachedTokens", status.lastCachedTokens)
            .putFloat("lastCostUsd", status.lastCostUsd.toFloat())
            .putFloat("totalCostUsd", status.totalCostUsd.toFloat())
            .putLong("nextPingAt", status.nextPingAt)
            .putString("detail", status.detail)
            .apply()
    }

    fun cancel(reason: String = "cancelled") {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        val old = mutableStatus.value
        if (old.state == "scheduled" || old.state == "pinging") {
            save(old.copy(state = "stopped", nextPingAt = 0L, detail = reason))
        }
    }

    suspend fun scheduleAfterMainTurn(sessionId: String, config: ProviderConfig, inputTokens: Int) {
        val settings = container.settings.settings.first()
        if (!settings.cacheKeepaliveEnabled || !settings.metaCacheRetention24h ||
            !CacheKeepalivePolicy.eligible(config, inputTokens) ||
            PromptCachePolicy.downgradeLevel(config.model, if (config.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat") != 0
        ) {
            cancel("not eligible")
            return
        }
        val now = System.currentTimeMillis()
        val generation = UUID.randomUUID().toString()
        prefs.edit()
            .putString("generation", generation)
            .putString("providerId", config.id)
            .putString("baseUrl", config.baseUrl)
            .putString("protocol", config.type.name)
            .putLong("lastMainAt", now)
            .putLong("startedAt", now)
            .putInt("contextTokens", inputTokens)
            .apply()
        val status = CacheKeepaliveStatus(
            state = "scheduled",
            sessionId = sessionId,
            model = config.model,
            detail = "waiting for idle interval",
        )
        save(status)
        enqueue(generation, CacheKeepalivePolicy.intervalMinutes(settings.cacheKeepaliveIntervalMinutes))
    }

    private fun enqueue(generation: String, delayMinutes: Int) {
        val next = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(delayMinutes.toLong())
        save(mutableStatus.value.copy(state = "scheduled", nextPingAt = next))
        val request = OneTimeWorkRequestBuilder<CacheKeepaliveWorker>()
            .setInitialDelay(delayMinutes.toLong(), TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            )
            .setInputData(workDataOf("generation" to generation))
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    suspend fun ping(generation: String) {
        val status = mutableStatus.value
        val sessionId = status.sessionId ?: return stop("no session")
        if (prefs.getString("generation", null) != generation) return
        val settings = container.settings.settings.first()
        if (!settings.cacheKeepaliveEnabled) return stop("disabled in settings")
        if (!settings.metaCacheRetention24h) return stop("24h retention is off")
        if (container.runManager.isRunning(sessionId)) return stop("chat became active")

        val side = container.runManager.sideContext(sessionId)
            ?: return stop("exact prefix unavailable after process restart")
        val providerId = prefs.getString("providerId", null)
        val current = container.providers.providers.first().firstOrNull { it.id == providerId }
            ?: return stop("provider was removed")
        if (current.id != side.config.id || current.model != side.config.model ||
            current.baseUrl != side.config.baseUrl || current.type != side.config.type ||
            prefs.getString("baseUrl", null) != current.baseUrl ||
            prefs.getString("protocol", null) != current.type.name
        ) return stop("provider or model changed")
        if (!CacheKeepalivePolicy.eligible(current, prefs.getInt("contextTokens", 0))) {
            return stop("model or context no longer eligible")
        }
        if (PromptCachePolicy.downgradeLevel(current.model, if (current.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat") != 0) return stop("cache fields were downgraded")

        val economics = CacheKeepalivePolicy.economics(
            current.model,
            prefs.getInt("contextTokens", 0),
        ) ?: return stop("unknown or uneconomical price")
        val startedAt = prefs.getLong("startedAt", System.currentTimeMillis())
        if (!CacheKeepalivePolicy.shouldContinue(
                status.pingsSent,
                settings.cacheKeepaliveMaxPings,
                startedAt,
                System.currentTimeMillis(),
                status.totalCostUsd,
                economics.cachedPingCostUsd,
                CacheKeepalivePolicy.maxTotalCostUsd(economics),
            )
        ) return stop("ping, duration, or cost cap reached")

        val persisted = container.sessions.messages(sessionId)
        val afterCapture = persisted.filter { it.createdAt >= side.capturedAt }
        if (afterCapture.any { it.role == Role.USER }) return stop("new user turn arrived")
        val messages = cacheKeepaliveMessages(
            side.messages,
            afterCapture.filter { it.role == Role.ASSISTANT || it.role == Role.TOOL },
        )
        val options = cacheKeepaliveOptions(side.options, settings.metaReasoningSummary)
        val apiKey = container.providers.apiKey(current.id)?.takeIf { it.isNotBlank() }
            ?: return stop("provider key unavailable")

        val lastActivityAt = maxOf(status.lastPingAt, prefs.getLong("lastMainAt", startedAt))
        val idleGapMinutes = ((System.currentTimeMillis() - lastActivityAt).coerceAtLeast(0L) / 60_000L).toInt()
        save(status.copy(state = "pinging", nextPingAt = 0L, detail = "sending one exact-prefix ping"))
        CachePrefixLogger.record(sessionId, side.systemPrompt, side.tools, messages,
            identity = current.type.name + "|" + current.baseUrl + "|" + current.model)
        val firstDiff = CachePrefixLogger.lastFirstDiff(sessionId)
        var usage: StreamEvent.Usage? = null
        var failure: String? = null
        try {
            // Direct wire provider only: no fallback model, no key rotation,
            // and no cache-field strip retry that could bill a second call.
            ProviderFactory.create(current.type).streamChat(
                current,
                apiKey,
                side.systemPrompt,
                messages,
                side.tools,
                options,
            ).collect { event ->
                when (event) {
                    is StreamEvent.Usage -> usage = event
                    is StreamEvent.Failure -> failure = event.message
                    else -> Unit.also { } // Text and tool calls are discarded, never executed or saved.
                }
            }
        } catch (e: Exception) {
            failure = e.message ?: e.javaClass.simpleName
        }
        val observed = usage
        if (failure != null || observed == null) {
            return stop("ping failed, not retried: ${failure ?: "no usage returned"}")
        }

        val prices = ModelsDev.metaCachePrices(current.model, observed.inputTokens.toLong())
        val cost = if (prices == null) 0.0 else {
            val fresh = (observed.inputTokens - observed.cachedInputTokens).coerceAtLeast(0)
            fresh * prices.input / 1_000_000.0 +
                observed.cachedInputTokens * (prices.read ?: prices.input) / 1_000_000.0 +
                observed.outputTokens * (prices.output ?: 0.0) / 1_000_000.0
        }
        val turnId = "keepalive:${UUID.randomUUID()}"
        val diagnostics = cacheDiagnosticsFor(current, options, observed.inputTokens, firstDiff)
        container.sessions.addUsage(
            sessionId,
            observed.inputTokens.toLong(),
            observed.outputTokens.toLong(),
            observed.cachedInputTokens.toLong(),
            observed.cacheWriteTokens.toLong(),
        )
        container.sessions.recordUsage(
            sessionId = sessionId,
            providerName = current.name,
            model = current.model,
            input = observed.inputTokens.toLong(),
            output = observed.outputTokens.toLong(),
            cached = observed.cachedInputTokens.toLong(),
            cacheWrite = observed.cacheWriteTokens.toLong(),
            turnId = turnId,
            cacheReported = observed.cacheReported,
            cachePrices = prices,
            diagnostics = diagnostics,
        )
        val hit = if (observed.inputTokens > 0) {
            observed.cachedInputTokens * 100.0 / observed.inputTokens
        } else 0.0
        val updated = status.copy(
            state = "scheduled",
            pingsSent = status.pingsSent + 1,
            lastPingAt = System.currentTimeMillis(),
            lastInputTokens = observed.inputTokens,
            lastCachedTokens = observed.cachedInputTokens,
            lastCostUsd = cost,
            totalCostUsd = status.totalCostUsd + cost,
            detail = "ping ${status.pingsSent + 1} after ${idleGapMinutes}m idle, ${"%.1f".format(hit)}% cached",
        )
        save(updated)
        runCatching {
            android.util.Log.i(
                "HarnessCache",
                "keepalive model=${current.model} api=${diagnostics.protocol} class=keepalive " +
                    "ping=${updated.pingsSent} idleGapMin=$idleGapMinutes intervalMin=${settings.cacheKeepaliveIntervalMinutes} " +
                    "input=${observed.inputTokens} cached=${observed.cachedInputTokens} " +
                    "ratio=${"%.1f".format(hit)}% costUsd=${"%.6f".format(cost)} totalCostUsd=${"%.6f".format(updated.totalCostUsd)}",
            )
        }
        if (hit < 50.0) {
            // The ping itself repopulated the prefix. Stop this idle period
            // rather than paying repeatedly after proven eviction.
            save(updated.copy(state = "stopped", nextPingAt = 0L, detail = "cache had evicted, ping repopulated it"))
            return
        }
        if (!CacheKeepalivePolicy.shouldContinue(
                updated.pingsSent,
                settings.cacheKeepaliveMaxPings,
                startedAt,
                System.currentTimeMillis(),
                updated.totalCostUsd,
                economics.cachedPingCostUsd,
                CacheKeepalivePolicy.maxTotalCostUsd(economics),
            )
        ) {
            save(updated.copy(state = "stopped", nextPingAt = 0L, detail = "ping, duration, or cost cap reached"))
            return
        }
        enqueue(generation, CacheKeepalivePolicy.intervalMinutes(settings.cacheKeepaliveIntervalMinutes))
    }

    private fun stop(reason: String) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        save(mutableStatus.value.copy(state = "stopped", nextPingAt = 0L, detail = reason))
    }

    companion object {
        const val WORK_NAME = "meta-cache-keepalive"
    }
}

class CacheKeepaliveWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val generation = inputData.getString("generation") ?: return Result.success()
        val app = applicationContext as? HarnessApp ?: return Result.success()
        // One attempt only. WorkManager retry is never requested because a
        // failed network call may already have billed.
        runCatching { app.container.cacheKeepalive.ping(generation) }
        return Result.success()
    }
}
