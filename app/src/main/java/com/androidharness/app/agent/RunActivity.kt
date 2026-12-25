package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.data.env.HangGuard
import com.androidharness.app.tools.bgEffectiveWaitSeconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

/** Plain-language phase shown in the Working heartbeat. */
enum class RunPhaseKind(val label: String) {
    STARTING("Starting"),
    DNS_LOOKUP("DNS lookup"),
    TCP_CONNECT("TCP connect"),
    TLS_HANDSHAKE("TLS handshake"),
    WAITING_FIRST_TOKEN("Waiting for first token"),
    THINKING("Thinking"),
    WRITING("Writing response"),
    TOOL_EXECUTION("Running tool"),
    BACKGROUND_WAIT("Waiting for background job"),
    WAITING_USER("Waiting for you"),
    COMPACTING("Compacting context"),
    RETRYING("Retrying"),
    SUBAGENT("Waiting for subagent"),
    FINISHING("Finishing"),
}

enum class RunVerdict(val label: String) {
    HEALTHY("Healthy"),
    SLOW("Slow"),
    POSSIBLY_STUCK("Possibly stuck"),
    STALLED("Stalled"),
    RECOVERING("Recovering"),
    FAILED("Failed"),
}

/** User's one-tap choice on a loop-breaker block. */
enum class LoopBreakerAction { RETRY_WITH_CHANGE, SKIP }

/**
 * Structured loop-breaker state for the run-activity card: which call was
 * blocked, how many identical deterministic failures preceded it, and the
 * suggested fix. Diagnostics/UI only; never enters prompt or history
 * except through the explicit user-tapped steering instruction.
 */
data class LoopBreakerInfo(
    val toolName: String,
    val failureCount: Int,
    val errorClass: String?,
    val suggestedFix: String?,
    val blocked: Boolean,
    val at: Long,
) {
    /** Agent-facing steering text for the user's tapped choice. */
    fun instruction(action: LoopBreakerAction): String = when (action) {
        LoopBreakerAction.RETRY_WITH_CHANGE ->
            "Loop breaker: I tapped retry-with-change for the blocked $toolName call " +
                "($failureCount identical deterministic failures" +
                (errorClass?.let { ", $it" } ?: "") + "). " +
                (suggestedFix?.let { "$it " } ?: "") +
                "Change the tool, arguments, or state first, then retry once. " +
                "Do not resend the identical call."
        LoopBreakerAction.SKIP ->
            "Loop breaker: I tapped skip for the blocked $toolName call " +
                "($failureCount identical deterministic failures" +
                (errorClass?.let { ", $it" } ?: "") + "). " +
                "Skip that call and continue with a different approach or finish without it. " +
                "Do not resend the identical call."
    }
}

data class RunTimelineEvent(
    val at: Long,
    val kind: String,
    val detail: String,
)

enum class NetworkFailureKind(val label: String) {
    NONE("none"),
    DNS("DNS lookup failed"),
    TCP_CONNECT("TCP connect failed"),
    TLS("TLS failed"),
    HTTP("HTTP error"),
    STREAM_STALL_FIRST_TOKEN("stream stall before first token"),
    STREAM_STALL_MIDSTREAM("midstream stall"),
    LOCAL_NETWORK("local network likely broken"),
    INTENTIONAL_BLOCK("intentional block reported"),
    SITE_DOWN_POSSIBLE("site or source may be down, not proven"),
    UNKNOWN("unknown network failure"),
}

data class RunRequestInfo(
    val requestClass: String,
    val model: String,
    val wire: String,
    val endpointHost: String,
    val attempt: Int = 1,
    val cacheIdentity: String? = null,
    val firstTokenThresholdMs: Long? = null,
    val streamGapThresholdMs: Long? = null,
    val keySlot: Int? = null,
    val capabilitySummary: String = "",
)

data class ToolProgressInfo(
    val label: String,
    val outputBytes: Long? = null,
    val cpuProgress: Boolean? = null,
    val backgroundState: String? = null,
    val networkRollbackState: String? = null,
    val processAlive: Boolean? = null,
    val cpuDeltaTicks: Long? = null,
    val pid: Int? = null,
    /**
     * Periodic diagnostics heartbeat. A heartbeat alone is not progress:
     * it only counts when output bytes grew or CPU advanced, so a silent
     * shell still crosses the HangGuard quiet threshold in diagnostics.
     */
    val heartbeat: Boolean = false,
    /** Why output/CPU cannot be measured on this route, when it cannot. */
    val limitation: String? = null,
    /** Age of the last output as measured by the runner, when reported. */
    val lastOutputAgeMs: Long? = null,
)

data class StallRetryInfo(
    val kind: String,
    val silentMs: Long,
    val retryCount: Int,
    val identitySummary: String,
    val partialOutputChars: Int = 0,
    val partialThinkingChars: Int = 0,
    val partialToolCalls: Int = 0,
)

data class ToolRunMetadata(
    val route: String,
    val timeoutMs: Long? = null,
    val quietThresholdMs: Long? = null,
    val expectedWaitUntil: Long? = null,
    val backgroundState: String? = null,
    val networkChanging: Boolean = false,
    val networkRollbackState: String? = null,
)

/** Per-call tool state so parallel tools are diagnosed individually, not blended. */
data class ToolRunState(
    val callId: String,
    val name: String,
    val route: String?,
    val startedAt: Long,
    val lastProgressAt: Long,
    val lastOutputAt: Long? = null,
    val outputBytes: Long? = null,
    val cpuProgressKnown: Boolean? = null,
    val cpuProgressAt: Long? = null,
    val cpuDeltaTicks: Long? = null,
    val pid: Int? = null,
    val limitation: String? = null,
    val quietThresholdMs: Long? = null,
    val timeoutMs: Long? = null,
    val label: String = name,
    val lastTimelineAt: Long = startedAt,
    val expectedWaitUntil: Long? = null,
)

/**
 * Structured heartbeat for one live turn. This is diagnostics only: it never
 * enters the prompt, history, tool schemas, or cache prefix. Labels that can
 * contain user/tool content are kept for the visible status line only; the
 * copy text re-derives a safe label from phase/tool/request fields.
 */
data class RunActivity(
    val turnStartedAt: Long,
    val phase: RunPhaseKind = RunPhaseKind.STARTING,
    val phaseStartedAt: Long = turnStartedAt,
    val activityLabel: String = "Starting",
    val lastProgressAt: Long = turnStartedAt,
    val lastEvent: String = "turn started",
    val requestStartedAt: Long? = null,
    val requestClass: String? = null,
    val model: String? = null,
    val wire: String? = null,
    val endpointHost: String? = null,
    val attempt: Int = 0,
    val retryCount: Int = 0,
    val firstEventAt: Long? = null,
    val firstTokenAt: Long? = null,
    val outputChars: Int = 0,
    val thinkingChars: Int = 0,
    val outputTokens: Int? = null,
    val recentTokensPerSecond: Double? = null,
    val toolName: String? = null,
    val toolRoute: String? = null,
    val toolStartedAt: Long? = null,
    val toolLastOutputAt: Long? = null,
    val toolOutputBytes: Long? = null,
    val cpuProgressKnown: Boolean? = null,
    val cpuProgressAt: Long? = null,
    val backgroundState: String? = null,
    val compactionState: String? = null,
    val networkState: String? = null,
    val networkFailureKind: NetworkFailureKind = NetworkFailureKind.NONE,
    val networkPhaseElapsedMs: Long? = null,
    val cacheIdentity: String? = null,
    val watchdogThresholdMs: Long? = null,
    val stuckAfterMs: Long? = null,
    val expectedWaitUntil: Long? = null,
    val lastError: String? = null,
    val queuedCount: Int = 0,
    val stallKind: String? = null,
    val stallDurationMs: Long? = null,
    val partialOutputChars: Int = 0,
    val partialThinkingChars: Int = 0,
    val partialToolCalls: Int = 0,
    val keySlot: Int? = null,
    val capabilitySummary: String? = null,
    val networkRollbackState: String? = null,
    val timeline: List<RunTimelineEvent> = emptyList(),
    val problemObserved: Boolean = false,
    val failedAt: Long? = null,
    val recoveredAt: Long? = null,
    val appState: String? = null,
    val serviceState: String? = null,
    val wakeLockState: String? = null,
    val memoryPressure: String? = null,
    val networkType: String? = null,
    val processAlive: Boolean? = null,
    val cpuDeltaTicks: Long? = null,
    val hangGuardIdleMs: Long? = null,
    val hardTimeoutAt: Long? = null,
    val lastCacheHitPercent: Double? = null,
    val keepaliveLastHitPercent: Double? = null,
    val keepaliveLastAgeMin: Long? = null,
    val repeatedToolFailureCount: Int = 0,
    val loopBreakerState: String? = null,
    val loopBreaker: LoopBreakerInfo? = null,
    val lastToolErrorClass: String? = null,
    val tools: Map<String, ToolRunState> = emptyMap(),
    /** Why the watchdog threshold has its current value (tool timeout, first-token, ...). */
    val watchdogBasis: String? = null,
) {
    fun record(now: Long, kind: String, detail: String): RunActivity {
        val safeKind = sanitizeLabel(kind).take(48)
        val safeDetail = sanitizeLabel(detail).take(160)
        val last = timeline.lastOrNull()
        if (last != null && last.kind == safeKind && last.detail == safeDetail && now - last.at < 1_000) return this
        return copy(timeline = (timeline + RunTimelineEvent(now, safeKind, safeDetail)).takeLast(20))
    }

    fun withDeviceState(
        appState: String? = this.appState,
        serviceState: String? = this.serviceState,
        wakeLockState: String? = this.wakeLockState,
        memoryPressure: String? = this.memoryPressure,
        networkType: String? = this.networkType,
    ): RunActivity = copy(
        appState = appState?.let(::sanitizeLabel),
        serviceState = serviceState?.let(::sanitizeLabel),
        wakeLockState = wakeLockState?.let(::sanitizeLabel),
        memoryPressure = memoryPressure?.let(::sanitizeLabel),
        networkType = networkType?.let(::sanitizeLabel),
    )

    fun withPhase(
        now: Long,
        phase: RunPhaseKind,
        label: String,
        event: String,
        watchdogThresholdMs: Long? = this.watchdogThresholdMs,
        stuckAfterMs: Long? = this.stuckAfterMs,
        expectedWaitUntil: Long? = null,
        progress: Boolean = true,
    ): RunActivity = copy(
        phase = phase,
        phaseStartedAt = if (phase == this.phase && label == activityLabel) phaseStartedAt else now,
        activityLabel = label,
        lastProgressAt = if (progress) now else lastProgressAt,
        lastEvent = event,
        watchdogThresholdMs = watchdogThresholdMs,
        stuckAfterMs = stuckAfterMs,
        expectedWaitUntil = expectedWaitUntil,
    ).record(now, event, label)

    fun progress(now: Long, event: String, label: String? = null): RunActivity = copy(
        activityLabel = label ?: activityLabel,
        lastProgressAt = now,
        lastEvent = event,
    ).record(now, event, label ?: activityLabel)

    fun request(now: Long, info: RunRequestInfo): RunActivity = copy(
        phase = RunPhaseKind.WAITING_FIRST_TOKEN,
        phaseStartedAt = now,
        activityLabel = "Waiting for model",
        lastProgressAt = now,
        lastEvent = "request sent",
        requestStartedAt = now,
        requestClass = info.requestClass,
        model = info.model,
        wire = info.wire,
        endpointHost = sanitizeHost(info.endpointHost),
        attempt = info.attempt,
        firstEventAt = null,
        firstTokenAt = null,
        outputChars = 0,
        thinkingChars = 0,
        outputTokens = null,
        toolName = null,
        toolRoute = null,
        toolStartedAt = null,
        toolLastOutputAt = null,
        toolOutputBytes = null,
        cpuProgressKnown = null,
        cpuProgressAt = null,
        backgroundState = null,
        networkState = "connecting or waiting for first token",
        networkFailureKind = NetworkFailureKind.NONE,
        networkPhaseElapsedMs = null,
        cacheIdentity = info.cacheIdentity?.let(::sanitizeIdentitySummary),
        watchdogThresholdMs = info.firstTokenThresholdMs,
        stuckAfterMs = info.firstTokenThresholdMs?.let { minOf(it, 60_000L) },
        expectedWaitUntil = null,
        keySlot = info.keySlot ?: keySlot,
        capabilitySummary = info.capabilitySummary.takeIf { it.isNotBlank() }?.let(::sanitizeLabel) ?: capabilitySummary,
        hardTimeoutAt = info.firstTokenThresholdMs?.takeIf { it < StreamRetrier.NO_STALL_LIMIT_MS / 2 }?.let { now + it },
        tools = emptyMap(),
        watchdogBasis = info.firstTokenThresholdMs?.let { "first-token threshold" },
    ).record(now, "request sent", "${info.requestClass} ${info.model} ${info.wire} ${sanitizeHost(info.endpointHost) ?: "host unknown"} attempt ${info.attempt}")

    fun networkPhase(now: Long, phase: RunPhaseKind, event: String): RunActivity {
        if (phase !in setOf(RunPhaseKind.DNS_LOOKUP, RunPhaseKind.TCP_CONNECT, RunPhaseKind.TLS_HANDSHAKE)) return this
        return copy(
            phase = phase,
            phaseStartedAt = if (phase == this.phase) phaseStartedAt else now,
            activityLabel = phase.label,
            lastProgressAt = now,
            lastEvent = event,
            networkState = phase.label.lowercase(Locale.US),
        ).record(now, event, phase.label)
    }

    fun stream(
        now: Long,
        event: String,
        outputChars: Int = this.outputChars,
        thinkingChars: Int = this.thinkingChars,
        outputTokens: Int? = this.outputTokens,
        streamGapThresholdMs: Long? = null,
    ): RunActivity {
        val hasText = outputChars > 0
        val hasThinking = thinkingChars > 0
        val nextPhase = when {
            hasText -> RunPhaseKind.WRITING
            hasThinking -> RunPhaseKind.THINKING
            phase == RunPhaseKind.COMPACTING -> RunPhaseKind.COMPACTING
            else -> RunPhaseKind.WAITING_FIRST_TOKEN
        }
        return copy(
            phase = nextPhase,
            phaseStartedAt = if (nextPhase == phase) phaseStartedAt else now,
            activityLabel = when (nextPhase) {
                RunPhaseKind.WRITING -> "Writing response"
                RunPhaseKind.THINKING -> "Thinking"
                RunPhaseKind.COMPACTING -> activityLabel
                else -> "Waiting for model"
            },
            lastProgressAt = now,
            lastEvent = event,
            firstEventAt = firstEventAt ?: now,
            firstTokenAt = firstTokenAt ?: if (hasText || hasThinking) now else null,
            outputChars = outputChars,
            thinkingChars = thinkingChars,
            outputTokens = outputTokens ?: this.outputTokens,
            networkState = if (hasText || hasThinking) "streaming" else networkState,
            watchdogThresholdMs = streamGapThresholdMs ?: watchdogThresholdMs,
            stuckAfterMs = (streamGapThresholdMs ?: watchdogThresholdMs)?.let { minOf(it, 60_000L) },
            expectedWaitUntil = null,
            hardTimeoutAt = (streamGapThresholdMs ?: watchdogThresholdMs)
                ?.takeIf { it < StreamRetrier.NO_STALL_LIMIT_MS / 2 }?.let { now + it } ?: hardTimeoutAt,
            watchdogBasis = if (streamGapThresholdMs != null) "stream-gap threshold" else watchdogBasis,
        ).let { next ->
            if (firstEventAt == null || firstTokenAt == null && next.firstTokenAt != null || next.phase != phase)
                next.record(now, event, next.activityLabel) else next
        }
    }

    fun toolStarted(now: Long, call: ToolCallData, label: String, metadata: ToolRunMetadata): RunActivity = copy(
        phase = when {
            metadata.expectedWaitUntil != null -> RunPhaseKind.BACKGROUND_WAIT
            call.name == "task" -> RunPhaseKind.SUBAGENT
            else -> RunPhaseKind.TOOL_EXECUTION
        },
        phaseStartedAt = now,
        activityLabel = label,
        lastProgressAt = now,
        lastEvent = "tool started",
        toolName = call.name,
        toolRoute = metadata.route,
        toolStartedAt = now,
        toolLastOutputAt = null,
        toolOutputBytes = null,
        cpuProgressKnown = null,
        cpuProgressAt = null,
        backgroundState = metadata.backgroundState,
        networkState = if (metadata.networkChanging) "tool may change device networking" else networkState,
        watchdogThresholdMs = metadata.timeoutMs,
        stuckAfterMs = metadata.quietThresholdMs,
        expectedWaitUntil = metadata.expectedWaitUntil,
        networkRollbackState = metadata.networkRollbackState ?: networkRollbackState,
        processAlive = true,
        cpuDeltaTicks = null,
        hangGuardIdleMs = metadata.quietThresholdMs,
        hardTimeoutAt = metadata.timeoutMs?.let { now + it },
        tools = tools + (call.id to ToolRunState(
            callId = call.id, name = call.name, route = metadata.route,
            startedAt = now, lastProgressAt = now,
            quietThresholdMs = metadata.quietThresholdMs,
            timeoutMs = metadata.timeoutMs, label = label,
            expectedWaitUntil = metadata.expectedWaitUntil,
        )),
        watchdogBasis = metadata.timeoutMs?.let { "tool timeout (${metadata.route})" },
    ).record(now, "tool start", "${call.name} via ${metadata.route}")

    fun toolProgress(now: Long, info: ToolProgressInfo, callId: String? = null): RunActivity {
        val existing = callId?.let { tools[it] }
        val outputGrew = info.outputBytes != null &&
            (existing?.outputBytes == null && info.outputBytes > 0 ||
                existing?.outputBytes != null && info.outputBytes > existing.outputBytes)
        // A heartbeat is not progress by itself: only output growth or
        // proven CPU advance resets the quiet clock. Non-heartbeat
        // progress (package install phases etc.) still counts.
        val realProgress = !info.heartbeat || outputGrew || info.cpuProgress == true
        val updatedTool = existing?.copy(
            lastProgressAt = if (realProgress) now else existing.lastProgressAt,
            lastOutputAt = when {
                info.lastOutputAgeMs != null -> now - info.lastOutputAgeMs
                outputGrew -> now
                else -> existing.lastOutputAt
            },
            outputBytes = info.outputBytes ?: existing.outputBytes,
            cpuProgressKnown = info.cpuProgress ?: existing.cpuProgressKnown,
            cpuProgressAt = if (info.cpuProgress == true) now else existing.cpuProgressAt,
            cpuDeltaTicks = info.cpuDeltaTicks ?: existing.cpuDeltaTicks,
            pid = info.pid ?: existing.pid,
            limitation = info.limitation ?: existing.limitation,
            label = info.label,
        )
        val next = copy(
            activityLabel = info.label,
            lastProgressAt = if (realProgress) now else lastProgressAt,
            lastEvent = if (realProgress) "tool progress" else lastEvent,
            toolLastOutputAt = updatedTool?.lastOutputAt
                ?: if (info.outputBytes != null) now else toolLastOutputAt,
            toolOutputBytes = info.outputBytes ?: toolOutputBytes,
            cpuProgressKnown = info.cpuProgress ?: cpuProgressKnown,
            cpuProgressAt = if (info.cpuProgress == true) now else cpuProgressAt,
            backgroundState = info.backgroundState ?: backgroundState,
            networkRollbackState = info.networkRollbackState ?: networkRollbackState,
            processAlive = info.processAlive ?: processAlive,
            cpuDeltaTicks = info.cpuDeltaTicks ?: cpuDeltaTicks,
            tools = if (updatedTool != null) tools + (updatedTool.callId to updatedTool) else tools,
        )
        // Timeline: real progress always; heartbeats at most every 30s per
        // tool so a long silent shell does not flood the 20-event window.
        val recordHeartbeat = existing != null && now - existing.lastTimelineAt >= 30_000
        return when {
            // Heartbeat-origin progress (output/CPU) updates state every
            // poll but only enters the timeline every 30s per tool.
            realProgress && info.heartbeat && !recordHeartbeat -> next
            realProgress -> next.copy(
                tools = updatedTool?.let {
                    next.tools + (it.callId to it.copy(lastTimelineAt = now))
                } ?: next.tools,
            ).record(now, "tool progress", info.label)
            recordHeartbeat -> next.copy(
                tools = updatedTool?.let {
                    next.tools + (it.callId to it.copy(lastTimelineAt = now))
                } ?: next.tools,
            ).record(now, "tool heartbeat", heartbeatDetail(now, updatedTool!!))
            else -> next
        }
    }

    private fun heartbeatDetail(now: Long, tool: ToolRunState): String {
        val parts = mutableListOf("${tool.name} running ${formatDuration(now - tool.startedAt)}")
        tool.outputBytes?.let { parts += "$it output bytes" }
        parts += when (tool.cpuProgressKnown) {
            true -> "CPU advancing"
            false -> tool.cpuDeltaTicks?.takeIf { it > 0 }
                ?.let { "CPU flat between polls (+$it ticks since start, below meaningful-progress threshold)" }
                ?: "CPU flat"
            null -> tool.limitation ?: "CPU unknown"
        }
        return parts.joinToString(", ")
    }

    fun toolFinished(now: Long, callId: String, remainingLabel: String?): RunActivity {
        val remaining = tools - callId
        val next = copy(
            tools = remaining,
            lastProgressAt = now,
            lastEvent = "tool finished",
            activityLabel = remainingLabel ?: activityLabel,
        ).record(now, "tool finished", tools[callId]?.name ?: toolName ?: "tool")
        return if (remaining.isEmpty())
            next.copy(
                watchdogThresholdMs = null, stuckAfterMs = null, watchdogBasis = null,
                hangGuardIdleMs = null, hardTimeoutAt = null, expectedWaitUntil = null,
            ).withPhase(now, RunPhaseKind.WAITING_FIRST_TOKEN, "Waiting for model", "tool finished",
                watchdogThresholdMs = null, stuckAfterMs = null)
        else next
    }

    fun toolLoopState(
        now: Long,
        toolName: String,
        count: Int,
        state: String,
        errorClass: String?,
        suggestedFix: String? = null,
        blocked: Boolean = false,
    ): RunActivity = copy(
        lastProgressAt = now,
        lastEvent = if (blocked) "loop breaker blocked call" else "tool loop state",
        toolName = sanitizeLabel(toolName),
        repeatedToolFailureCount = count.coerceAtLeast(0),
        loopBreakerState = sanitizeLabel(state),
        loopBreaker = LoopBreakerInfo(
            toolName = sanitizeLabel(toolName),
            failureCount = count.coerceAtLeast(0),
            errorClass = errorClass?.let(::sanitizeLabel),
            suggestedFix = suggestedFix?.let(::sanitizeLabel),
            blocked = blocked,
            at = now,
        ),
        lastToolErrorClass = errorClass?.let(::sanitizeLabel),
        problemObserved = problemObserved || count >= 2,
    ).record(now, "tool loop", "${sanitizeLabel(toolName)} repeated failures $count, ${errorClass ?: "unknown"}" +
        if (blocked) ", blocked" else "")

    fun retrying(
        now: Long,
        attempt: Int,
        delayMs: Long,
        reason: String,
        stall: StallRetryInfo? = null,
        networkKind: NetworkFailureKind = NetworkFailureKind.NONE,
    ): RunActivity = copy(
        phase = RunPhaseKind.RETRYING,
        phaseStartedAt = now,
        activityLabel = when {
            stall != null -> "Retrying after ${stall.kind} stall"
            networkKind == NetworkFailureKind.DNS || networkKind == NetworkFailureKind.LOCAL_NETWORK ->
                "Local DNS/network likely broken, backing off"
            networkKind == NetworkFailureKind.TCP_CONNECT -> "TCP connect failed, backing off"
            networkKind == NetworkFailureKind.TLS -> "TLS failed, backing off"
            else -> "Retrying request"
        },
        lastProgressAt = now,
        lastEvent = "retry scheduled",
        attempt = attempt + 1,
        retryCount = maxOf(retryCount, stall?.retryCount ?: attempt),
        watchdogThresholdMs = delayMs,
        stuckAfterMs = null,
        expectedWaitUntil = now + delayMs,
        lastError = sanitizeError(reason),
        networkFailureKind = networkKind,
        networkState = when (networkKind) {
            NetworkFailureKind.DNS, NetworkFailureKind.LOCAL_NETWORK -> "local DNS/network likely broken"
            NetworkFailureKind.TCP_CONNECT -> "TCP connect failed"
            NetworkFailureKind.TLS -> "TLS failed"
            NetworkFailureKind.HTTP -> "HTTP error"
            else -> networkState
        },
        stallKind = stall?.kind ?: stallKind,
        stallDurationMs = stall?.silentMs ?: stallDurationMs,
        partialOutputChars = stall?.partialOutputChars ?: partialOutputChars,
        partialThinkingChars = stall?.partialThinkingChars ?: partialThinkingChars,
        partialToolCalls = stall?.partialToolCalls ?: partialToolCalls,
        cacheIdentity = stall?.identitySummary?.let(::sanitizeIdentitySummary) ?: cacheIdentity,
        problemObserved = true,
        hardTimeoutAt = now + delayMs,
        watchdogBasis = "retry delay",
    ).record(now, "retry scheduled", "attempt ${attempt + 1} in ${formatDuration(delayMs)}")

    fun failed(now: Long, message: String, kind: NetworkFailureKind): RunActivity = copy(
        lastProgressAt = now,
        lastEvent = "request failed",
        lastError = sanitizeError(message),
        networkFailureKind = kind,
        networkState = when (kind) {
            NetworkFailureKind.DNS, NetworkFailureKind.LOCAL_NETWORK -> "local DNS/network likely broken"
            NetworkFailureKind.TCP_CONNECT -> "TCP connect failed"
            NetworkFailureKind.TLS -> "TLS failed"
            NetworkFailureKind.HTTP -> "HTTP error"
            NetworkFailureKind.STREAM_STALL_FIRST_TOKEN -> "stream stall before first token"
            NetworkFailureKind.STREAM_STALL_MIDSTREAM -> "midstream stall"
            else -> networkState
        },
        networkPhaseElapsedMs = requestStartedAt?.let { (now - it).coerceAtLeast(0) },
        problemObserved = true,
        failedAt = now,
    ).record(now, "error", kind.label)

    fun queue(now: Long, count: Int): RunActivity {
        val next = count.coerceAtLeast(0)
        val updated = copy(queuedCount = next)
        return if (next != queuedCount) updated.record(now, "queue changed", "$next queued waiting on ${updated.queueWaitingFor()}") else updated
    }

    fun queueWaitingFor(): String = when (phase) {
        RunPhaseKind.RETRYING -> if (stallKind != null) "stall retry" else "retry backoff"
        RunPhaseKind.TOOL_EXECUTION, RunPhaseKind.BACKGROUND_WAIT, RunPhaseKind.SUBAGENT -> "tool"
        RunPhaseKind.WAITING_USER -> "your answer or approval"
        RunPhaseKind.COMPACTING -> "compaction"
        else -> "model"
    }

    fun verdict(now: Long): RunVerdict = when {
        failedAt != null -> RunVerdict.FAILED
        phase == RunPhaseKind.RETRYING -> RunVerdict.RECOVERING
        watchdogThresholdMs != null && watchdogThresholdMs < StreamRetrier.NO_STALL_LIMIT_MS / 2 &&
            now - lastProgressAt >= watchdogThresholdMs && phase != RunPhaseKind.WAITING_USER &&
            (expectedWaitUntil == null || now >= expectedWaitUntil) -> RunVerdict.STALLED
        possiblyStuck(now) -> RunVerdict.POSSIBLY_STUCK
        isSlow(now) -> RunVerdict.SLOW
        else -> RunVerdict.HEALTHY
    }

    fun isSlow(now: Long): Boolean {
        if (phase == RunPhaseKind.WAITING_USER || phase == RunPhaseKind.RETRYING) return false
        val quiet = now - lastProgressAt
        if (quiet >= 20_000 && phase in setOf(RunPhaseKind.WAITING_FIRST_TOKEN, RunPhaseKind.THINKING,
                RunPhaseKind.WRITING, RunPhaseKind.DNS_LOOKUP, RunPhaseKind.TCP_CONNECT,
                RunPhaseKind.TLS_HANDSHAKE, RunPhaseKind.COMPACTING)) return true
        val recent = recentTokensPerSecond ?: return false
        val current = currentTokensPerSecond(now) ?: return false
        return recent >= 100 && current < recent * 0.35 && now - (firstTokenAt ?: now) >= 10_000
    }

    fun verdictReason(now: Long): String {
        val quiet = formatDuration(now - lastProgressAt)
        val threshold = watchdogThresholdMs?.takeIf { it < StreamRetrier.NO_STALL_LIMIT_MS / 2 }
        return when (verdict(now)) {
            RunVerdict.HEALTHY -> "progress ${formatDuration(now - lastProgressAt)} ago"
            RunVerdict.SLOW -> {
                val current = currentTokensPerSecond(now)
                val recent = recentTokensPerSecond
                if (current != null && recent != null && recent >= 100)
                    "current ${formatRate(current)} tk/s versus recent ${formatRate(recent)} tk/s, last progress $quiet ago"
                else "no progress for $quiet in ${phase.label}"
            }
            RunVerdict.POSSIBLY_STUCK -> stuckReason(now) ?: "no progress for $quiet"
            RunVerdict.STALLED -> "no progress for $quiet, crossed ${threshold?.let(::formatDuration) ?: "watchdog"} threshold in ${phase.label}"
            RunVerdict.RECOVERING -> "retry scheduled, watchdog fires in ${watchdogRemainingMs(now)?.let(::formatDuration) ?: "unknown"}"
            RunVerdict.FAILED -> lastError ?: networkFailureKind.label
        }
    }

    fun markRecovered(now: Long): RunActivity =
        if (problemObserved && failedAt == null) copy(recoveredAt = now).record(now, "recovered", "progress resumed") else this

    /** The quietest running tool past its HangGuard idle window, if any. */
    fun quietTool(now: Long): ToolRunState? {
        if (phase == RunPhaseKind.WAITING_USER || phase == RunPhaseKind.RETRYING) return null
        return tools.values
            .filter { tool ->
                if (tool.expectedWaitUntil != null && now < tool.expectedWaitUntil) return@filter false
                val threshold = tool.quietThresholdMs ?: stuckAfterMs ?: return@filter false
                // Proven recent CPU advance is working, not stuck, however
                // silent the output is. Silence alone never proves a hang.
                val cpuWorking = tool.cpuProgressAt?.let { now - it < threshold } == true
                !cpuWorking && now - tool.lastProgressAt >= threshold
            }
            .maxByOrNull { now - it.lastProgressAt }
    }

    fun possiblyStuck(now: Long): Boolean {
        if (phase == RunPhaseKind.WAITING_USER || phase == RunPhaseKind.RETRYING) return false
        if (expectedWaitUntil != null && now < expectedWaitUntil) return false
        if (tools.isNotEmpty()) return quietTool(now) != null
        val threshold = stuckAfterMs ?: return false
        return now - lastProgressAt >= threshold
    }

    fun stuckReason(now: Long): String? {
        if (!possiblyStuck(now)) return null
        val tool = quietTool(now)
        if (tool != null) {
            val quiet = formatDuration(now - tool.lastProgressAt)
            val evidence = when (tool.cpuProgressKnown) {
                false -> "no output and CPU flat for $quiet (HangGuard idle window expired; " +
                    "stronger stuck evidence, hard timeout still applies)"
                true -> "no output for $quiet; CPU advanced earlier but not recently"
                null -> "no output for $quiet; CPU unknown" +
                    (tool.limitation?.let { " ($it)" } ?: " from this runner")
            }
            val parallel = if (tools.size > 1) " (${tools.size} tools running)" else ""
            return "possibly stuck: ${tool.name} via ${tool.route ?: "tool"} $evidence$parallel"
        }
        val quiet = formatDuration(now - lastProgressAt)
        return when (phase) {
            RunPhaseKind.DNS_LOOKUP -> "possibly stuck: DNS lookup quiet for $quiet"
            RunPhaseKind.TCP_CONNECT -> "possibly stuck: TCP connect quiet for $quiet"
            RunPhaseKind.TLS_HANDSHAKE -> "possibly stuck: TLS handshake quiet for $quiet"
            RunPhaseKind.WAITING_FIRST_TOKEN -> "possibly stuck: no first token/event for $quiet"
            RunPhaseKind.THINKING, RunPhaseKind.WRITING -> "possibly stuck: no streamed event for $quiet"
            RunPhaseKind.TOOL_EXECUTION, RunPhaseKind.SUBAGENT -> "possibly stuck: no tool output/CPU progress for $quiet"
            RunPhaseKind.BACKGROUND_WAIT -> "possibly stuck: background wait overdue, no progress for $quiet"
            RunPhaseKind.COMPACTING -> "possibly stuck: compaction quiet for $quiet"
            else -> "possibly stuck: no progress for $quiet"
        }
    }

    fun watchdogRemainingMs(now: Long): Long? {
        val threshold = watchdogThresholdMs ?: return null
        if (threshold >= StreamRetrier.NO_STALL_LIMIT_MS / 2) return null
        val base = if (phase == RunPhaseKind.RETRYING) phaseStartedAt else lastProgressAt
        return (base + threshold - now).coerceAtLeast(0)
    }

    fun currentTokensPerSecond(now: Long): Double? {
        val start = firstTokenAt ?: return null
        val seconds = ((now - start).coerceAtLeast(1L)) / 1000.0
        val tokens = outputTokens?.takeIf { it > 0 }?.toDouble()
            ?: ((outputChars + thinkingChars) / 4.0).takeIf { it > 0 }
            ?: return null
        return tokens / seconds
    }

    fun compactLine(now: Long): String {
        val parts = mutableListOf<String>()
        parts += verdict(now).label
        if (verdict(now) != RunVerdict.HEALTHY) parts += verdictReason(now)
        parts += activityLabel.trimEnd('…', '.')
        parts += "turn ${formatDuration(elapsedMs(now, turnStartedAt))}"
        parts += "phase ${formatDuration(elapsedMs(now, phaseStartedAt))}"
        parts += "last progress ${formatDuration(now - lastProgressAt)} ago"
        if (phase == RunPhaseKind.WRITING || phase == RunPhaseKind.THINKING || phase == RunPhaseKind.WAITING_FIRST_TOKEN) {
            val quietMs = now - lastProgressAt
            if (outputChars + thinkingChars > 0) {
                parts += "${outputChars + thinkingChars} chars"
                outputTokens?.let { parts += "$it tokens" }
                if (quietMs >= 5_000) parts += "zero output ${formatDuration(quietMs)}"
                else currentTokensPerSecond(now)?.let { parts += "${formatRate(it)} tk/s" }
            } else {
                parts += "zero output ${formatDuration(now - (requestStartedAt ?: phaseStartedAt))}"
            }
            recentTokensPerSecond?.let { parts += "recent ${formatRate(it)} tk/s" }
        }
        val breaker = loopBreaker
        if (breaker?.blocked == true) {
            parts += "loop breaker blocked ${breaker.toolName} after ${breaker.failureCount} identical failures (${breaker.errorClass ?: "unknown"})"
            breaker.suggestedFix?.let { parts += "fix: $it" }
        } else if (repeatedToolFailureCount >= 2) {
            parts += "repeated tool failures $repeatedToolFailureCount (${lastToolErrorClass ?: "unknown"})"
        }
        if (queuedCount > 0) parts += "queued $queuedCount waiting on ${queueWaitingFor()}"
        watchdogRemainingMs(now)?.let { parts += "watchdog ${formatDuration(it)} left" }
        return parts.joinToString(" · ")
    }

    /**
     * Extra line for the OG-form running notification: health
     * verdict, phase, progress age, and watchdog remaining.
     * Diagnostics only, never prompt or history.
     */
    fun notificationLine(now: Long): String {
        val parts = mutableListOf<String>()
        parts += verdict(now).label
        parts += phase.label
        parts += "phase ${formatDuration(elapsedMs(now, phaseStartedAt))}"
        parts += "progress ${formatDuration(now - lastProgressAt)} ago"
        val chars = outputChars + thinkingChars
        if (chars > 0) parts += "$chars chars"
        toolName?.takeIf { it.isNotBlank() }?.let { parts += it }
        val watchdog = watchdogRemainingMs(now)
        parts += if (watchdog != null) "watchdog ${formatDuration(watchdog)} left"
            else "watchdog n/a"
        return parts.joinToString(" · ")
    }

    fun detailLines(now: Long): List<Pair<String, String>> {
        val lines = mutableListOf<Pair<String, String>>()
        fun add(name: String, value: Any?) {
            val text = value?.toString()?.takeIf { it.isNotBlank() } ?: return
            lines += name to text
        }
        add("Phase", phase.label)
        add("Activity", safeActivityLabel())
        add("Turn elapsed", formatDuration(elapsedMs(now, turnStartedAt)))
        add("Clock source", "wall epoch ms")
        add("Turn start validity", startValidity(now, turnStartedAt))
        add("Phase elapsed", formatDuration(elapsedMs(now, phaseStartedAt)))
        add("Last progress", "${formatDuration(now - lastProgressAt)} ago ($lastEvent)")
        add("Request class", requestClass)
        add("Model", model)
        add("Wire", wire)
        add("Endpoint host", endpointHost)
        add("Capabilities", capabilitySummary)
        add("Attempt", if (attempt > 0) attempt else null)
        add("Retry count", retryCount)
        add("Key slot", keySlot?.plus(1))
        add("Time to first event", firstEventAt?.let { requestStartedAt?.let { start -> formatDuration(it - start) } })
        add("Time to first token", firstTokenAt?.let { requestStartedAt?.let { start -> formatDuration(it - start) } })
        add("Output chars", outputChars)
        add("Thinking chars", thinkingChars)
        add("Output tokens", outputTokens ?: "unknown until usage")
        add("Current rate", currentTokensPerSecond(now)?.let { "${formatRate(it)} tk/s${if (outputTokens == null) " approx" else ""}" })
        add("Recent rate", recentTokensPerSecond?.let { "${formatRate(it)} tk/s" })
        add("Zero-output duration", if (outputChars + thinkingChars == 0 && requestStartedAt != null)
            formatDuration(now - requestStartedAt) else if (now - lastProgressAt >= 5_000 &&
            (phase == RunPhaseKind.WRITING || phase == RunPhaseKind.THINKING)) formatDuration(now - lastProgressAt) else null)
        add("Tool", toolName)
        add("Tool route", toolRoute)
        add("Tool elapsed", toolStartedAt?.let { formatDuration(now - it) })
        add("Last tool output", toolLastOutputAt?.let { "${formatDuration(now - it)} ago" } ?: if (toolName != null) "no progress signal yet" else null)
        add("Tool output bytes", toolOutputBytes)
        add("CPU progress", when (cpuProgressKnown) {
            true -> "yes${cpuProgressAt?.let { ", last ${formatDuration(now - it)} ago" } ?: ""}"
            false -> cpuDeltaTicks?.takeIf { it > 0 }
                ?.let { "no (flat between recent polls; +$it ticks since start, below meaningful-progress threshold)" }
                ?: "no"
            null -> if (toolName != null)
                tools.values.firstOrNull { it.limitation != null }?.limitation
                    ?: "unknown from this runner" else null
        })
        add("Repeated tool failures", if (repeatedToolFailureCount > 0) repeatedToolFailureCount else null)
        add("Loop breaker", loopBreakerState)
        loopBreaker?.let { breaker ->
            add(if (breaker.blocked) "Blocked call" else "Loop-breaker call",
                "${breaker.toolName} (${breaker.failureCount} identical deterministic failures" +
                    (breaker.errorClass?.let { ", $it" } ?: "") + ")")
            add("Suggested fix", breaker.suggestedFix)
        }
        add("Last tool error class", lastToolErrorClass)
        add("Background job", backgroundState)
        add("Compaction", compactionState)
        add("Network phase", networkState)
        add("Network failure", networkFailureKind.takeIf { it != NetworkFailureKind.NONE }?.label)
        add("Network phase elapsed", networkPhaseElapsedMs?.let(::formatDuration))
        add("Cache identity", cacheIdentity)
        add("Watchdog threshold", watchdogThresholdMs?.takeIf { it < StreamRetrier.NO_STALL_LIMIT_MS / 2 }?.let(::formatDuration))
        add("Watchdog basis", watchdogBasis)
        add("Watchdog remaining", watchdogRemainingMs(now)?.let(::formatDuration))
        add("Possibly stuck", stuckReason(now))
        add("Stall kind", stallKind)
        add("Stall duration", stallDurationMs?.let(::formatDuration))
        add("Partial preserved", if (partialOutputChars + partialThinkingChars + partialToolCalls > 0)
            "$partialOutputChars output chars, $partialThinkingChars thinking chars, $partialToolCalls tool calls" else null)
        add("Queued messages", queuedCount)
        add("Queue waiting on", if (queuedCount > 0) queueWaitingFor() else null)
        add("Network rollback", networkRollbackState)
        add("Verdict", verdict(now).label)
        add("Verdict reason", verdictReason(now))
        add("No-progress duration", formatDuration(
            tools.values.maxOfOrNull { now - it.lastProgressAt } ?: (now - lastProgressAt)))
        add("Watchdog fires in", watchdogRemainingMs(now)?.let(::formatDuration))
        add("Hard timeout in", hardTimeoutAt?.let { formatDuration(it - now) })
        add("Reasoning chars", thinkingChars)
        add("Visible output chars", outputChars)
        add("Process alive", processAlive)
        add("CPU delta ticks", cpuDeltaTicks)
        // With parallel tools the binding window is the tool with the
        // least remaining idle allowance; name that tool's window, not
        // the last-started tool's global value.
        val bindingTool = tools.values
            .filter { it.quietThresholdMs != null }
            .minByOrNull { it.quietThresholdMs!! - (now - it.lastProgressAt) }
        add("HangGuard idle window", (bindingTool?.quietThresholdMs ?: hangGuardIdleMs)?.let(::formatDuration))
        val hangGuardRemaining = bindingTool?.let {
            it.quietThresholdMs!! - (now - it.lastProgressAt)
        } ?: hangGuardIdleMs?.let { it - (now - lastProgressAt) }
        add("HangGuard remaining", hangGuardRemaining?.let(::formatDuration))
        if (tools.size > 1) {
            tools.values.sortedBy { it.startedAt }.forEachIndexed { index, tool ->
                val cpu = when (tool.cpuProgressKnown) {
                    true -> "CPU advancing${tool.cpuProgressAt?.let { ", last ${formatDuration(now - it)} ago" } ?: ""}"
                    false -> tool.cpuDeltaTicks?.takeIf { it > 0 }
                        ?.let { "CPU flat between polls (+$it ticks since start)" } ?: "CPU flat"
                    null -> tool.limitation ?: "CPU unknown from this runner"
                }
                add("Tool ${index + 1}", "${tool.name} via ${tool.route ?: "tool"}, " +
                    "elapsed ${formatDuration(now - tool.startedAt)}, " +
                    "last progress ${formatDuration(now - tool.lastProgressAt)} ago, " +
                    "output ${tool.outputBytes?.toString() ?: "unknown"} bytes, $cpu" +
                    (tool.pid?.let { ", pid $it" } ?: ""))
            }
        } else {
            tools.values.singleOrNull()?.let { tool ->
                add("Tool pid", tool.pid)
                add("Progress limitation", tool.limitation)
            }
        }
        add("App state", appState)
        add("Service state", serviceState)
        add("Wake lock", wakeLockState)
        add("Memory pressure", memoryPressure)
        add("Network type", networkType)
        add("Last completed cache hit", lastCacheHitPercent?.let { String.format(Locale.US, "%.2f%%", it) })
        add("Keepalive last hit", keepaliveLastHitPercent?.let { String.format(Locale.US, "%.1f%%", it) })
        add("Keepalive last age", keepaliveLastAgeMin?.let { "${it}m" })
        add("Recovered", recoveredAt?.let { "yes" })
        add("Last error", lastError)
        timeline.forEach { event ->
            val relative = formatDuration(event.at - turnStartedAt)
            val age = formatDuration(now - event.at)
            lines += "Timeline +$relative" to "${event.kind}: ${event.detail} (${age} ago)"
        }
        return lines
    }

    fun copyText(now: Long): String = buildString {
        appendLine("AH2 run diagnostics (freeze diagnostics: CPU, memory, wake lock, service, network, cache identity)")
        appendLine("Copied at epoch ms: $now")
        detailLines(now).forEach { (name, value) -> appendLine("$name: $value") }
    }.trimEnd()

    private fun safeActivityLabel(): String = when {
        toolName != null -> "Running $toolName"
        phase == RunPhaseKind.COMPACTING -> "Compacting context"
        else -> sanitizeLabel(activityLabel)
    }

    companion object {
        fun start(now: Long, recentTokensPerSecond: Double? = null): RunActivity =
            RunActivity(turnStartedAt = now, recentTokensPerSecond = recentTokensPerSecond)
                .record(now, "turn started", "Working heartbeat started")

        /** Plausible turn start: wall epoch, not zero, not future, not monotonic-looking. */
        fun isValidStart(now: Long, start: Long): Boolean =
            start > 1_000_000_000_000L && start <= now + 5 * 60 * 1000 &&
                now - start <= 7L * 24 * 3600 * 1000

        fun startValidity(now: Long, start: Long): String = when {
            start <= 0 -> "invalid: zero start repaired"
            start <= 1_000_000_000_000L -> "invalid: monotonic or restored start repaired"
            start > now + 5 * 60 * 1000 -> "invalid: future start repaired"
            now - start > 7L * 24 * 3600 * 1000 -> "invalid: implausibly old start repaired"
            else -> "valid wall epoch start"
        }

        /** Elapsed never renders epoch-scale absurdities from a bad start. */
        fun elapsedMs(now: Long, start: Long): Long =
            if (!isValidStart(now, start)) 0 else (now - start).coerceIn(0, 7L * 24 * 3600 * 1000)

        /** Repair a restored or mixed-clock activity to wall epoch now. */
        fun repairClock(activity: RunActivity, now: Long): RunActivity {
            if (isValidStart(now, activity.turnStartedAt) &&
                isValidStart(now, activity.phaseStartedAt) &&
                isValidStart(now, activity.lastProgressAt)) return activity
            return activity.copy(
                turnStartedAt = now, phaseStartedAt = now, lastProgressAt = now,
                requestStartedAt = activity.requestStartedAt?.takeIf { isValidStart(now, it) },
                firstEventAt = activity.firstEventAt?.takeIf { isValidStart(now, it) },
                firstTokenAt = activity.firstTokenAt?.takeIf { isValidStart(now, it) },
                toolStartedAt = activity.toolStartedAt?.takeIf { isValidStart(now, it) },
                toolLastOutputAt = activity.toolLastOutputAt?.takeIf { isValidStart(now, it) },
                timeline = listOf(RunTimelineEvent(now, "clock repaired",
                    "invalid or mixed-clock turn start reset to wall epoch")),
            )
        }

        fun formatDuration(ms: Long): String {
            val totalSeconds = ms.coerceIn(0, 7L * 24 * 3600 * 1000) / 1000
            val days = totalSeconds / 86400
            val hours = (totalSeconds % 86400) / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return when {
                days > 0 -> "${days}d ${hours}h ${minutes}m"
                hours > 0 -> "${hours}h ${minutes}m ${seconds}s"
                minutes > 0 -> "${minutes}m ${seconds}s"
                else -> "${seconds}s"
            }
        }

        fun formatRate(value: Double): String =
            if (value >= 100) value.toInt().toString() else String.format(Locale.US, "%.1f", value)

        fun sanitizeHost(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val noScheme = raw.substringAfter("://", raw)
            val host = noScheme.substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfter('@').substringBefore(':').trim()
            return host.takeIf { it.matches(Regex("[A-Za-z0-9.-]{1,253}")) }
        }

        fun sanitizeLabel(raw: String): String = sanitizeError(raw).orEmpty().take(160)

        fun sanitizeError(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            var text = raw.replace(Regex("https?://[^\\s]+"), "[url]")
            text = text.replace(Regex("(?:/[A-Za-z0-9._-]+)+"), "[path]")
            text = text.replace(Regex("(?i)(authorization|api[_-]?key|bearer|token|secret|password)\\s*[:=]\\s*[^\\s,;]+"), "$1=[redacted]")
            text = text.replace(Regex("\\b[A-Za-z0-9_-]{32,}\\b"), "[redacted]")
            return text.replace(Regex("\\s+"), " ").trim().take(240).ifBlank { null }
        }

        fun sanitizeIdentitySummary(raw: String): String =
            raw.split(';', ',').mapNotNull { part ->
                val name = part.substringBefore('=', "").trim()
                val value = part.substringAfter('=', "").trim()
                if (name.matches(Regex("[A-Za-z][A-Za-z0-9]{0,31}")) &&
                    value.matches(Regex("same|changed|unknown|sent|notSent|append\\(\\+\\d+\\)"))) "$name=$value" else null
            }.distinctBy { it.substringBefore('=') }.joinToString(";").take(600)

        fun classifyNetworkFailure(
            cause: Throwable?,
            message: String?,
            code: Int? = null,
            hasOutput: Boolean = false,
            stall: Boolean = false,
        ): NetworkFailureKind {
            if (stall) return if (hasOutput) NetworkFailureKind.STREAM_STALL_MIDSTREAM
                else NetworkFailureKind.STREAM_STALL_FIRST_TOKEN
            if (code != null) return when {
                code in 500..599 -> NetworkFailureKind.SITE_DOWN_POSSIBLE
                else -> NetworkFailureKind.HTTP
            }
            var current = cause
            while (current != null) {
                when (current) {
                    is UnknownHostException -> return NetworkFailureKind.DNS
                    is ConnectException -> return NetworkFailureKind.TCP_CONNECT
                    is SSLException -> return NetworkFailureKind.TLS
                    is SocketTimeoutException -> {
                        val text = current.message.orEmpty().lowercase(Locale.US)
                        return when {
                            "connect" in text -> NetworkFailureKind.TCP_CONNECT
                            "ssl" in text || "tls" in text || "handshake" in text -> NetworkFailureKind.TLS
                            else -> NetworkFailureKind.UNKNOWN
                        }
                    }
                }
                val name = current.javaClass.name.lowercase(Locale.US)
                if ("certificate" in name || "ssl" in name || "tls" in name) return NetworkFailureKind.TLS
                current = current.cause
            }
            val text = message.orEmpty().lowercase(Locale.US)
            return when {
                "blocked by guard" in text || "domain blocked" in text || "intentionally blocked" in text ||
                    "blocked by policy" in text -> NetworkFailureKind.INTENTIONAL_BLOCK
                "unknownhost" in text || "unable to resolve host" in text || "no address associated" in text ||
                    "name or service not known" in text || "temporary failure in name resolution" in text ||
                    "dns" in text && ("fail" in text || "resolution" in text || "resolve" in text) -> NetworkFailureKind.DNS
                "failed to connect" in text || "connection refused" in text || "connect timed out" in text ||
                    "connection timed out" in text -> NetworkFailureKind.TCP_CONNECT
                "ssl" in text || "tls" in text || "certificate" in text || "handshake" in text -> NetworkFailureKind.TLS
                "http " in text || Regex("\\b[45]\\d\\d\\b").containsMatchIn(text) -> NetworkFailureKind.HTTP
                "network is unreachable" in text || "no route to host" in text -> NetworkFailureKind.LOCAL_NETWORK
                else -> NetworkFailureKind.UNKNOWN
            }
        }

        fun toolMetadata(call: ToolCallData, now: Long): ToolRunMetadata {
            val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
            fun stringArg(name: String): String? = (args?.get(name) as? JsonPrimitive)?.content
            fun intArg(name: String): Int? = stringArg(name)?.toIntOrNull()
            val command = stringArg("command").orEmpty()
            val networkChanging = call.name in setOf("shell", "device_owner_shell", "shell_background") &&
                Regex("(?i)\\b(iptables|ip6tables|nft|ip\\s+(route|rule|addr|link)|resolv\\.conf|private_dns|dnsmasq|systemd-resolved|networksetup|route\\s+(add|delete|change))\\b")
                    .containsMatchIn(command)
            val rollback = if (networkChanging)
                "snapshot rules, timed automatic rollback, verify AH2 model endpoint, YouTube, and user-critical allowlist DNS/TCP before commit; distinguish intentional block, DNS failure, TCP drop, TLS failure, and possible site down"
            else null
            return when (call.name) {
                "shell" -> {
                    val timeoutMs = (intArg("timeout_seconds") ?: 120).coerceIn(1, 600) * 1000L
                    val access = stringArg("access")?.lowercase(Locale.US)
                    ToolRunMetadata(
                        route = when (access) {
                            "root" -> "root shell"
                            "shizuku" -> "Shizuku shell"
                            else -> "shell auto route"
                        },
                        timeoutMs = timeoutMs,
                        quietThresholdMs = HangGuard.idleLimitMs(timeoutMs),
                        networkChanging = networkChanging,
                        networkRollbackState = rollback,
                    )
                }
                "device_owner_shell" -> {
                    val timeoutMs = (intArg("timeout_seconds") ?: 30).coerceIn(1, 120) * 1000L
                    ToolRunMetadata("Dhizuku device-owner shell", timeoutMs, HangGuard.idleLimitMs(timeoutMs),
                        networkChanging = networkChanging, networkRollbackState = rollback)
                }
                "shell_background" -> ToolRunMetadata(
                    route = "background shell",
                    timeoutMs = 30_000,
                    quietThresholdMs = 30_000,
                    backgroundState = "starting background job",
                    networkChanging = networkChanging,
                    networkRollbackState = rollback,
                )
                "bg_list" -> {
                    // Same checkpoint cap the tool enforces, so the
                    // expected-wait/quiet clocks match the real wait.
                    val waitMs = bgEffectiveWaitSeconds(intArg("wait_seconds")) * 1000L
                    ToolRunMetadata(
                        route = "background job wait",
                        timeoutMs = waitMs.takeIf { it > 0 },
                        quietThresholdMs = if (waitMs > 0) waitMs + 5_000 else 60_000,
                        expectedWaitUntil = if (waitMs > 0) now + waitMs else null,
                        backgroundState = if (waitMs > 0) "waiting up to ${formatDuration(waitMs)}" else "checking background jobs",
                    )
                }
                "subagent_wait" -> {
                    val waitMs = (intArg("timeout_seconds") ?: 15).coerceIn(1, 30) * 1000L
                    ToolRunMetadata("subagent wait", waitMs, waitMs + 15_000, now + waitMs,
                        backgroundState = "waiting for subagent")
                }
                "browser_wait_for" -> {
                    val waitMs = (intArg("timeout_ms") ?: 5_000).coerceIn(0, 30_000).toLong()
                    ToolRunMetadata("browser wait", waitMs, waitMs + 15_000,
                        if (waitMs > 0) now + waitMs else null, backgroundState = "waiting for page")
                }
                "task" -> ToolRunMetadata("subagent", quietThresholdMs = 180_000,
                    backgroundState = "subagent running")
                else -> ToolRunMetadata(
                    route = when {
                        call.name.startsWith("mcp_") || "__" in call.name -> "MCP/plugin tool"
                        call.name.startsWith("git_") -> "git shell"
                        call.name.startsWith("browser_") -> "browser tool"
                        else -> "local tool"
                    },
                    timeoutMs = if (call.name.startsWith("mcp_") || "__" in call.name) 60_000 else null,
                    quietThresholdMs = if (call.name.startsWith("mcp_") || "__" in call.name) 60_000 else 120_000,
                )
            }
        }
    }
}
