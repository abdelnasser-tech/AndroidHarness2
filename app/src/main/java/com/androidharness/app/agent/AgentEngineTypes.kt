package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.tools.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.jsonPrimitive

enum class PermissionMode(val label: String) {
    CONFIRM_ALL("Confirm everything"),
    CONFIRM_RISKY("Confirm risky actions"),
    FULL_AUTO("Full auto"),
    /** Every sandbox layer off: no approvals, no shell denylist, no path containment. */
    FULL_ACCESS("Full access"),
}

/**
 * Builds the persisted cache diagnostics for one usage row. Output price
 * prefers the exact-endpoint catalog rate, then the Meta list table for
 * exact Meta model ids; unknown stays null rather than guessed.
 */
internal fun cacheDiagnosticsFor(
    config: ProviderConfig,
    options: RequestOptions,
    inputTokens: Int,
    firstDiff: String? = null,
    identityDetail: String? = null,
): com.androidharness.app.llm.CacheDiagnostics {
    val api = if (config.type == com.androidharness.app.llm.ProviderType.OPENAI_RESPONSES) "responses" else "chat"
    val outputPrice = com.androidharness.app.llm.ModelsDev.exactCachePrices(config.baseUrl, config.model)?.output
        ?: if (com.androidharness.app.llm.PromptCachePolicy.isMeta(config.baseUrl))
            com.androidharness.app.llm.ModelsDev.metaCachePrices(config.model, inputTokens.toLong())?.output
        else null
    return com.androidharness.app.llm.CacheDiagnostics(
        protocol = config.type.name,
        cacheClass = options.cacheClass,
        firstDiff = firstDiff,
        outputPrice = outputPrice,
        downgradeLevel = com.androidharness.app.llm.PromptCachePolicy
            .effectiveCacheStrip(config, options),
        attemptKind = com.androidharness.app.llm.CacheDiagnostics.attemptKind(options.debugAttempt),
        identityDetail = identityDetail,
    ).sanitized()
}

/**
 * Persisted firstDiff label for one compaction summary request. Warm
 * labels distinguish a proven-exact replay (full-hash gate versus
 * the last main baseline) from a prefix that changed, an identity
 * that changed around an unchanged prefix, and a replay that could
 * not be proven because no baseline full hashes survived. A warm
 * replay with no proof is never labeled exact. Cold labels state
 * the exact reason warm replay was impossible.
 */
internal fun compactionCacheLabel(
    path: HistoryCompactor.Path,
    coldReason: HistoryCompactor.ColdReason?,
    prefixDiff: String?,
    exactReplay: Boolean = false,
    changedComponents: List<String> = emptyList(),
    unknownComponents: List<String> = emptyList(),
): String = when (path) {
    HistoryCompactor.Path.WARM -> {
        val parts = com.androidharness.app.llm.CacheDiagnostics.firstDiffComponents(prefixDiff)
        fun isMutation(component: String): Boolean =
            component == "firstRequestPrefixChanged" ||
                component == "firstRequestProviderSwitch" ||
                component == "system" || component.startsWith("system[") ||
                component.startsWith("systemCount(") ||
                component == "tools" || component.startsWith("tools[") ||
                component == "toolsAppend" || component.startsWith("toolsAppend(") ||
                component == "shrink" || component == "imageEvicted" ||
                    component.startsWith("imageEvict(") ||
                component == "compaction" || component == "history" ||
                component == "msgCount" || component.startsWith("msgCount(") ||
                (component.startsWith("msg[") && !component.contains("(tail)"))
        fun isIdentityChange(component: String): Boolean = component in setOf(
            "params", "key", "strip", "routing", "wire", "endpoint",
            "model", "headers", "headersOrder", "safety", "fieldOrder",
            "keyIdentity", "metadataUserId", "aggregate",
        )
        val exactChanged = changedComponents
            .flatMap { com.androidharness.app.llm.CacheDiagnostics.firstDiffComponents(it) }
            .distinct()
        val unknown = unknownComponents.distinct()
        val base = when {
            exactReplay && exactChanged.isEmpty() && unknown.isEmpty() ->
                "compactionWarm"
            exactChanged.any(::isMutation) -> "compactionWarmPrefixChanged"
            exactChanged.any(::isIdentityChange) ->
                "compactionWarmIdentityChanged"
            parts.any { it == "firstRequestNoSnapshot" || it == "firstRequest" } ->
                "compactionWarmNoSnapshot"
            unknown.isNotEmpty() -> "compactionWarmNoSnapshot"
            parts.any(::isMutation) -> "compactionWarmPrefixChanged"
            parts.any(::isIdentityChange) -> "compactionWarmIdentityChanged"
            // Warm without an exact-gate proof (manual persisted
            // reconstruction, legacy baseline, caller supplied no
            // identity) is unproven, not exact.
            else -> "compactionWarmNoSnapshot"
        }
        // Name the exact changed class instead of dropping it. When
        // the gate proved exact replay, current-prefix system or key
        // changes are not in exactChanged, so the row cannot claim
        // the replayed prefix changed.
        val detail = (exactChanged + if (exactChanged.isNotEmpty() || exactReplay) {
            emptyList()
        } else {
            parts.filter { component ->
                isIdentityChange(component) || isMutation(component)
            }
        }).distinct()
            .filterNot { it == "compaction" && base.startsWith("compactionWarm") }
            .take(5)
        if (detail.isEmpty()) base else (listOf(base) + detail).joinToString("+")
    }
    HistoryCompactor.Path.TRANSCRIPT -> when (coldReason) {
        HistoryCompactor.ColdReason.DIFFERENT_MODEL -> "compactionColdDifferentModel"
        HistoryCompactor.ColdReason.TOO_LARGE -> "compactionColdTooLarge"
        HistoryCompactor.ColdReason.WARM_FAILED -> "compactionColdWarmFailed"
        HistoryCompactor.ColdReason.COMPRESSION -> "compactionColdCompression"
        HistoryCompactor.ColdReason.NO_PREFIX, null -> "compactionColdNoPrefix"
    }
}

/** Cache identity of one compaction request versus the last main baseline. */
internal data class CompactionIdentity(
    /** Sanitized identityDetail for the usage row, full hashes included. */
    val detail: String?,
    /** Exact-gate verdict; see CachePrefixLogger.exactGate. */
    val gate: CachePrefixLogger.ExactGate,
)

/**
 * Identities one actual compaction summary request against the last
 * main baseline (committed main slot, else the persisted snapshot),
 * read-only: preparing never commits, so the summary cannot become
 * the baseline the next main request diffs against. The gate fields
 * ride in the detail beside the component states and full hashes,
 * so the row itself proves whether warm meant exact.
 */
internal fun compactionIdentity(
    sessionId: String,
    config: ProviderConfig,
    info: HistoryCompactor.RequestInfo,
    keyId: String? = null,
    /**
     * Bounded keepalive timing detail (last ping age/hit/cost,
     * state, stop reason) from CacheKeepaliveManager, so the
     * compaction row carries idle and last-ping evidence beside
     * the identity proof like a main row does.
     */
    keepaliveDetail: String? = null,
): CompactionIdentity {
    val options = info.options
    val pending = CachePrefixLogger.prepare(
        sessionId, info.systemPrompt, info.tools, info.messages,
        identity = config.type.name + "|" + config.baseUrl + "|" + config.model,
        kind = "compaction",
        hashes = com.androidharness.app.llm.PromptCachePolicy
            .diagnosticHashes(config, options, info.systemPrompt, info.tools),
        identityInputs = CachePrefixLogger.RequestIdentity(
            headersHash = com.androidharness.app.llm.PromptCachePolicy.headersHash(config),
            headersOrderHash = com.androidharness.app.llm.PromptCachePolicy
                .headersOrderHash(config),
            safetyHash = com.androidharness.app.llm.PromptCachePolicy
                .safetyHash(config, options),
            headersHashFull = com.androidharness.app.llm.PromptCachePolicy
                .headersHashFull(config),
            headersOrderHashFull = com.androidharness.app.llm.PromptCachePolicy
                .headersOrderHashFull(config),
            safetyHashFull = com.androidharness.app.llm.PromptCachePolicy
                .safetyHashFull(config, options),
            keyIdentityHashFull = keyId?.takeIf { it.isNotBlank() }
                ?.let { CachePrefixLogger.keyIdentityHashFull(it) }.orEmpty(),
            metadataUserIdSent = config.type ==
                com.androidharness.app.llm.ProviderType.ANTHROPIC &&
                com.androidharness.app.llm.PromptCachePolicy
                    .sendsSafetyUserId(config.baseUrl),
            retentionSent = com.androidharness.app.llm.PromptCachePolicy
                .retentionSent(config, options),
            stripLevel = com.androidharness.app.llm.PromptCachePolicy
                .effectiveCacheStrip(config, options),
            keyIdentityHash = keyId?.takeIf { it.isNotBlank() }
                ?.let { CachePrefixLogger.keyIdentityHash(it) }.orEmpty(),
            extraDetail = keepaliveDetail,
        ),
    )
    val gate = pending.exactGate
    val gateDetail = listOfNotNull(
        "compactionExact=" + if (gate.exact) "1" else "0",
        gate.changed.takeIf { it.isNotEmpty() }?.let {
            // Gate changed labels are firstDiff vocabulary; the
            // detail field carries component names only.
            "compactionGateChanged=" + it.map { component ->
                when {
                    component.startsWith("msg[") -> "history"
                    component == "key" -> "routing"
                    else -> component
                }
            }.distinct().joinToString(",")
        },
        gate.unknown.takeIf { it.isNotEmpty() }?.let {
            "compactionGateUnknown=" + it.joinToString(",")
        },
    ).joinToString(";")
    val detail = com.androidharness.app.llm.CacheDiagnostics
        .sanitizeIdentityDetail(
            listOfNotNull(pending.identityDetail, gateDetail)
                .joinToString(";"))
    return CompactionIdentity(detail, gate)
}
/** ACT executes tools; PLAN only allows inspection and must end with a plan. */
enum class AgentMode { ACT, PLAN }

class ApprovalRequest(
    val call: ToolCallData,
    val toolDescription: String,
    val diffPreview: String? = null,
    /** What "Always" remembers: a shell command signature, or the tool name. */
    val grantKey: String = call.name,
) {
    val response = CompletableDeferred<Boolean>()
}

/** Grant key prefix of the once-per-chat card that lets an agent control the phone. */
const val PHONE_CONTROL_KEY = "phone:"
const val PHONE_CONTROL_TITLE = "Control your phone"

val ApprovalRequest.isPhoneControl: Boolean get() = grantKey.startsWith(PHONE_CONTROL_KEY)

/** Marks a phone command that can't easily be undone; its card allows only that one command. */
const val PHONE_CONTROL_ONCE = "once:"
val ApprovalRequest.isRiskyPhoneControl: Boolean get() = grantKey.startsWith(PHONE_CONTROL_KEY + PHONE_CONTROL_ONCE)

/** Synthetic approval card for an expensive fallback hop; never a tool grant. */
const val EXPENSIVE_FALLBACK_KEY = "expensive-fallback:"
const val EXPENSIVE_FALLBACK_TOOL = "expensive_fallback"
val ApprovalRequest.isExpensiveFallback: Boolean get() = grantKey.startsWith(EXPENSIVE_FALLBACK_KEY)

class QuestionRequest(
    val callId: String,
    val question: String,
    val options: List<String>,
    /** Checkbox UI: the user may pick several options at once. */
    val multiSelect: Boolean = false,
    /** Indexes into [options] the agent recommends; empty only when there are no options. */
    val recommended: List<Int> = emptyList(),
    /** Full explanation per option, parallel to [options]; null entries have none. */
    val descriptions: List<String?> = emptyList(),
) {
    val response = CompletableDeferred<String>()
    val askedAt: Long = System.currentTimeMillis()

    /** Set just before completing [response] when the app answered because nobody did. */
    @Volatile var autoAnswered = false
}

/** The agent wants to run commands that need the Linux environment. */
class EnvironmentRequest(
    val call: ToolCallData,
    val command: String,
    val hints: List<String>,
    /** True when the environment is installed but broken: the card becomes Repair. */
    val repair: Boolean = false,
    /** The tool that came back "not found" (repair flow only). */
    val missingTool: String? = null,
) {
    val response = CompletableDeferred<Boolean>()
}

/** Headline tools → the binaries that must exist in the prefix for them. */
internal val HEADLINE_TOOL_BINARIES: Map<String, List<String>> = mapOf(
    "git" to listOf("bin/git"),
    "python" to listOf("bin/python3", "bin/python"),
    "node" to listOf("bin/node"),
    "npm" to listOf("bin/npm"),
    "pip" to listOf("bin/pip", "bin/pip3"),
    "bash" to listOf("bin/bash"),
)

/**
 * Detects a failed command whose failure is a MISSING HARNESS TOOL rather than
 * a missing project binary: "npm: not found", "bash: node: command not found",
 * "git: command not found" (exit 127 style). Returns the tool name, or null
 * when the failure is unrelated to the harness toolchain.
 */
internal fun detectMissingHeadlineTool(output: String): String? {
    if (!output.contains("not found", ignoreCase = true)) return null
    for ((tool, _) in HEADLINE_TOOL_BINARIES) {
        val failed = Regex("(^|[\\s/])${Regex.escape(tool)}:\\s*(command )?not found")
        if (failed.containsMatchIn(output)) return tool
    }
    return null
}

/** Recognize actual Android shell command-not-found failures, not mentions in commands or stdout. */
internal fun missingAndroidToolchain(output: String): String? {
    if (!Regex("(?m)^exit code: 127$").containsMatchIn(output)) return null
    val encoded = output.lineSequence().firstOrNull { it.startsWith("stderr (JSON string): ") }
        ?.substringAfter("stderr (JSON string): ") ?: return null
    val stderr = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(encoded).jsonPrimitive.content }.getOrNull() ?: return null
    val match = Regex("(?:^|[\\s/])([a-zA-Z0-9+_.-]+):\\s*(?:command )?(?:inaccessible or )?not found", RegexOption.IGNORE_CASE)
        .find(stderr) ?: return null
    val tool = match.groupValues[1].lowercase()
    return when {
        tool == "git" -> "git"
        tool.matches(Regex("python[0-9.]*|pip[0-9.]*")) -> "python"
        tool in setOf("node", "npm", "npx", "yarn") -> "node"
        tool in setOf("gcc", "g++", "clang", "make", "cmake", "ninja", "pkg-config") -> "compilers"
        tool in setOf("curl", "wget", "ssh", "scp", "rsync", "jq", "bash") -> "core-tools"
        else -> null
    }
}

/** Estimated token breakdown of the request about to be sent, anchored to the last counted input. */
data class ContextEstimate(
    val messagesTokens: Int,
    val systemTokens: Int,
    val toolsTokens: Int,
    val metaTokens: Int = 256,
    /** Serialized chars behind this estimate; anchors it to the provider count. */
    val serializedChars: Long = 0,
    val imageTokens: Int = 0,
    /** What the three groups are made of; only filled for the estimates shown in the context panel. */
    val breakdown: ContextBreakdown? = null,
) {
    val total: Int get() = messagesTokens + systemTokens + toolsTokens + metaTokens
}

sealed interface AgentEvent {
    data class ProviderChanged(val config: com.androidharness.app.llm.ProviderConfig, val reason: String, val persistSelection: Boolean = true) : AgentEvent
    /** Includes independently configured subagents so disconnecting stops every affected run. */
    data class ProviderUsed(val providerId: String) : AgentEvent
    /** A message from a plugin hook, shown in the chat as a system line. */
    data class Notice(val text: String) : AgentEvent
    data class Text(val delta: String) : AgentEvent
    data class Thinking(val delta: String) : AgentEvent
    data class ThinkingProgress(val timing: ThinkingTiming) : AgentEvent
    data class CodeDraft(val draft: LiveCodeDraft) : AgentEvent
    data object CodeDraftsCleared : AgentEvent
    /** A live preview that turned out not to be a separate call (a streamed file block now filled into one). */
    data class CodeDraftRemoved(val id: String) : AgentEvent
    data class ToolStarted(val call: ToolCallData) : AgentEvent
    data class ToolProgress(val callId: String, val progress: ToolProgressInfo) : AgentEvent
    data class ToolLoopState(
        val toolName: String,
        val repeatedFailureCount: Int,
        val loopBreakerState: String,
        val lastToolErrorClass: String?,
        /** Deterministic-failure hint for the user-visible suggested fix. */
        val suggestedFix: String? = null,
        /** True only when the breaker actually refused to run the call. */
        val blocked: Boolean = false,
    ) : AgentEvent
    data class RequestStarted(val info: RunRequestInfo) : AgentEvent
    data class StreamProgress(
        val eventType: String,
        val outputChars: Int,
        val thinkingChars: Int,
        val outputTokens: Int? = null,
        val streamGapThresholdMs: Long? = null,
    ) : AgentEvent
    data class NetworkPhase(val phase: String, val host: String?) : AgentEvent
    data class RequestFailed(val message: String, val kind: NetworkFailureKind) : AgentEvent
    data class PackageProgress(val callId: String, val status: com.androidharness.app.data.env.PackageInstallStatus) : AgentEvent
    data class ToolFinished(val callId: String, val result: ToolResult) : AgentEvent
    data class ApprovalNeeded(val request: ApprovalRequest) : AgentEvent
    data class QuestionNeeded(val request: QuestionRequest) : AgentEvent
    data class EnvironmentNeeded(val request: EnvironmentRequest) : AgentEvent
    data class AssistantCommitted(val message: ChatMessage) : AgentEvent
    /** The text streamed this round was not final (the app sent the model back to work); drop it from the screen. */
    data object DraftDiscarded : AgentEvent
    data class ToolMessageCommitted(val message: ChatMessage) : AgentEvent
    /** A message the user sent mid-run, already saved to the chat by the [SteeringInbox]. */
    data class UserMessageInjected(val message: ChatMessage) : AgentEvent
    data class Usage(
        val inputTokens: Int,
        val outputTokens: Int,
        val cachedInputTokens: Int,
        val cacheWriteTokens: Int = 0,
        /** Which model burned these tokens (config-effective id), for per-model stats. */
        val model: String = "",
        /** Display name of the provider that served them. */
        val providerName: String = "",
        val cacheReported: Boolean = false,
        val cachePrices: com.androidharness.app.llm.ModelsDev.CachePrices? = null,
        val parentCallId: String? = null,
        val providerKey: String? = null,
        /** Stable configured-provider id (v33 attribution); name above is display only. */
        val providerId: String? = null,
        val reasoningTokens: Int? = null,
        /** Cache diagnostics persisted on the usage row; labels/numbers only. */
        val diagnostics: com.androidharness.app.llm.CacheDiagnostics? = null,
    ) : AgentEvent
    /** A transient provider failure will be retried after [delayMs]. */
    data class Retrying(
        val attempt: Int,
        val delayMs: Long,
        val reason: String,
        val stall: StallRetryInfo? = null,
        val networkKind: NetworkFailureKind = NetworkFailureKind.NONE,
        /** Key/account-scoped rejection or limit: retry must fail over, not pin. */
        val keyScopedFault: Boolean = false,
    ) : AgentEvent
    data class EstimatedContext(val estimate: ContextEstimate) : AgentEvent
    data class Compacting(val reason: String) : AgentEvent
    data class Compacted(val summary: String, val retainedMessageCount: Int = 0, val retainedBoundaryId: String? = null) : AgentEvent
    data class Error(val message: String, val recoverable: Boolean = false) : AgentEvent

    /** One progress line from inside a running subagent (the task tool). */
    data class SubagentStep(val toolCallId: String, val line: String) : AgentEvent
    /** Throttled visible answer text; reasoning is never copied into a popup preview. */
    data class SubagentPreview(val toolCallId: String, val text: String) : AgentEvent

    /**
     * An inner subagent turn (assistant message or tool result) committed
     * durably, linked to its parent task call so the subagent page can replay
     * it as a chat. RunManager owns persistence; the main chat hides these
     * (assistant rows with a non-null toolCallId are inner turns).
     */
    data class SubagentMessageCommitted(val parentCallId: String, val message: ChatMessage) : AgentEvent

    /**
     * Line-change stats from one successful editing tool call ("+N −M" chips),
     * plus the pre-change state the Files-changed tracker needs: [existedBefore]
     * flags whether the path existed before this call, [beforeText] carries its
     * content when capturable (≤512KB), and [existsAfter] reports survival,
     * together they let RunManager pin the per-session diff baseline.
     */
    data class FileEdited(
        val turnId: String,
        val relPath: String,
        val added: Long,
        val removed: Long,
        val existedBefore: Boolean = false,
        val existsAfter: Boolean = true,
        val beforeText: String? = null,
        val callId: String? = null,
        val countsKnown: Boolean = true,
    ) : AgentEvent

    data class CodeActivity(val path: String, val added: Long, val removed: Long, val activityId: String) : AgentEvent

    /**
     * The run ended. [reason] explains an abnormal end (the model produced no
     * visible answer, e.g. it burned everything on reasoning); null on a
     * normal stop.
     */
    data class Finished(val reason: String? = null) : AgentEvent
}
