package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.hasResponseOutput
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.workspace.UnboundedFileFs
import com.androidharness.app.workspace.WorkspaceFs

/**
 * Small sub-clusters of the run() main loop, extracted verbatim from
 * AgentEngine: steering intake (behind a host seam), round-preparation
 * decisions (hygiene deferral, sandbox-off, fold blocked-tool merge,
 * compaction change label), image-relief count, execution workspace
 * selection, round blocked-tool additions, pending cache-prefix
 * preparation, stall windows, the image-count hard cap, and the
 * stream-handler sub-clusters that do not need the round's full state
 * (thinking-delta intake, nested batch dispatch, the progress tail,
 * the stall diagnostic detail, the usage branch, and the code/answer
 * intake locals behind host seams). The loop
 * itself (streaming, guards, fold triggers) stays in AgentEngine;
 * these helpers take every input explicitly and preserve the original
 * evaluation order and laziness, so request bytes, cache identity,
 * and event sequence are unchanged.
 */
internal object RunLoopHelpers {

    /**
     * Images to relieve at the turn boundary. [estimate] and [ceiling]
     * are only evaluated when summaries are off, estimate first, exactly
     * as the inline code did.
     */
    fun relieveImages(
        summariesEnabled: Boolean,
        estimate: () -> Int,
        ceiling: () -> Int,
    ): Int = if (summariesEnabled) 0 else {
        val estimate = estimate()
        val ceiling = ceiling()
        if (estimate <= ceiling) 0
        else (estimate - ceiling + AgentEngine.IMAGE_ESTIMATE_TOKENS - 1) /
            AgentEngine.IMAGE_ESTIMATE_TOKENS
    }

    /** Open path resolution only on real-filesystem workspaces under full access. */
    fun execWorkspace(sandboxOff: Boolean, workspace: WorkspaceFs): WorkspaceFs =
        if (sandboxOff && !workspace.isSaf && workspace.shellRoot != null) {
            UnboundedFileFs(workspace.shellRoot!!)
        } else {
            workspace
        }

    /**
     * Round blocked tools plus the loop-guard/vision additions. Tools
     * stay attached across loop-guard stages, vision loss and mode
     * switches; forbidden calls are gated at execution instead of
     * removing schemas and breaking the prefix.
     */
    fun roundBlockedTools(
        roundBlockedTools: Map<String, String>,
        loopBlockTodo: Boolean,
        visionAvailable: Boolean,
    ): Map<String, String> = roundBlockedTools + buildMap {
        if (loopBlockTodo) put("todo_write",
            "Loop guard: todo_write is blocked this round. Do substantive work or answer instead of updating the task list.")
        if (!visionAvailable) {
            put("view_chat_image", "Image input is unavailable this turn; you cannot inspect images.")
            put("zoom_chat_image", "Image input is unavailable this turn; you cannot zoom images.")
        }
    }

    /**
     * The pending cache-prefix record for one main request. Identity,
     * hashes, and [identityInputs] are computed in the original order
     * ([identityInputs] last, after the diagnostic hashes), so the
     * recorded identity detail is byte-identical to the inline calls.
     */
    fun pendingPrefix(
        sessionId: String,
        requestSystemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        config: ProviderConfig,
        requestOptions: RequestOptions,
        changeLabel: String?,
        identityInputs: () -> CachePrefixLogger.RequestIdentity,
    ): CachePrefixLogger.Pending = CachePrefixLogger.prepare(
        sessionId, requestSystemPrompt, tools, messages,
        identity = config.type.name + "|" + config.baseUrl + "|" + config.model,
        changeLabel = changeLabel,
        hashes = com.androidharness.app.llm.PromptCachePolicy.diagnosticHashes(
            config, requestOptions, requestSystemPrompt, tools),
        identityInputs = identityInputs())

    /** User stall window, effective stall window, and first-output window. */
    data class StallWindows(
        val userStall: Long,
        val stallWindow: Long,
        val firstOutputWindow: Long,
    )

    fun stallWindows(
        streamStallTimeoutSeconds: Int,
        managedFallback: Boolean,
        localChat: Boolean,
        requestOptions: RequestOptions,
        config: ProviderConfig,
    ): StallWindows {
        // The router guards each attempt with the user's window (10 min for local
        // models), so the outer guard waits a little longer than either.
        val userStall = StreamRetrier.stallTimeoutMs(streamStallTimeoutSeconds)
        val stallWindow: Long = if (managedFallback) maxOf(userStall, 600_000) + 10_000
            else if (localChat) maxOf(userStall, 600_000) else userStall
        val firstOutputWindow = StreamRetrier.firstOutputWindow(stallWindow, requestOptions, config)
        return StallWindows(userStall, stallWindow, firstOutputWindow)
    }

    /**
     * Hard image cap after a provider image-count rejection: the
     * smaller of one below the present count and any cap stated in
     * the error, floored at one.
     */
    fun imageCountHardMax(present: Int, statedCap: Int?): Int =
        minOf(present - 1, statedCap ?: (present - 1)).coerceAtLeast(1)

    /**
     * Engine dependencies for steering intake. Callbacks read/write the
     * run loop's own vars at call time, exactly as the local function
     * did; [working] is the loop's history list itself.
     */
    data class SteeringHost(
        val steering: SteeringInbox?,
        val working: MutableList<ChatMessage>,
        val turnId: String,
        val emit: suspend (AgentEvent) -> Unit,
        val clearPriorSubstantiveReport: () -> Unit,
        val appendPendingTailNotes: (String) -> Unit,
        val invalidateDeterministicFailures: () -> Unit,
        val invalidateToolCallCache: () -> Unit,
        val withImagesResolved: (ChatMessage) -> ChatMessage = { it },
    )

    /**
     * Messages sent while the previous step ran join here, after its
     * tool results and before the next request, so nothing in flight
     * is interrupted and the cached prefix stays unchanged. Returns
     * whether any steering message was taken.
     */
    suspend fun takeSteering(host: SteeringHost): Boolean {
        val messages = host.steering?.take().orEmpty()
        if (messages.isNotEmpty()) host.clearPriorSubstantiveReport()
        for (message in messages) {
            host.working += host.withImagesResolved(Steering.forModel(message))
            host.emit(AgentEvent.UserMessageInjected(message))
        }
        if (messages.isNotEmpty()) {
            host.appendPendingTailNotes(
                LatestInputGuard.envelope(messages.last().text, host.turnId))
            // A mid-run user message may report an external fix; an
            // identical retry after it is legitimate, not a loop.
            host.invalidateDeterministicFailures()
            host.invalidateToolCallCache()
        }
        return messages.isNotEmpty()
    }

    /**
     * Hygiene deferral for one round: always deferred past the first
     * round; on the first round only when auto-compaction is likely to
     * fold first. [likelyBeforeHygiene] is not evaluated past round
     * one, exactly as the inline short-circuit did.
     */
    fun deferHygiene(iterations: Int, likelyBeforeHygiene: () -> Boolean): Boolean =
        iterations > 1 || likelyBeforeHygiene()

    /** Full access lifts every sandbox layer, Code only, never Chat. */
    fun sandboxOff(isChat: Boolean, effectiveMode: PermissionMode): Boolean =
        !isChat && effectiveMode == PermissionMode.FULL_ACCESS

    /**
     * Blocked tools after fold schema adoption: the adopted snapshot's
     * blocked set, plus the loop-guard/vision additions that must
     * survive adoption (surviving additions win on a name clash,
     * map-plus order preserved).
     */
    fun foldBlockedTools(
        adoptedBlockedTools: Map<String, String>,
        blockedTools: Map<String, String>,
    ): Map<String, String> = adoptedBlockedTools + blockedTools.filterKeys {
        it == "todo_write" || it == "view_chat_image" || it == "zoom_chat_image"
    }

    /** Pending-prefix change label for the post-fold request. */
    fun compactionChangeLabel(imageEvictionLabel: String?): String =
        listOfNotNull("compaction", imageEvictionLabel).joinToString("+")

    /**
     * Engine dependencies for thinking-delta intake. [markToken] stamps
     * the round's first/last token times, [appendThinking] appends to
     * the round's current thinking builder (read at call time, so an
     * attempt reset that swaps the builder is honored).
     */
    data class ThinkingDeltaHost(
        val markToken: () -> Unit,
        val appendThinking: (String) -> Unit,
        val emit: suspend (AgentEvent) -> Unit,
    )

    /**
     * One thinking delta, top-level or nested in a batch: stamp token
     * timing for non-empty text, append, then emit, in that order.
     * Empty deltas still append (a no-op) and still emit, exactly as
     * the two inline copies did.
     */
    suspend fun thinkingDelta(host: ThinkingDeltaHost, text: String) {
        if (text.isNotEmpty()) host.markToken()
        host.appendThinking(text)
        host.emit(AgentEvent.Thinking(text))
    }

    /**
     * Engine dependencies for nested batch dispatch: the round's own
     * answer/thinking/code intake functions, the attempt-key sink, and
     * the event emitter.
     */
    data class StreamBatchHost(
        val answerText: suspend (String) -> Unit,
        val thinkingDelta: suspend (String) -> Unit,
        val codeDelta: suspend (StreamEvent.ToolCallDelta) -> Unit,
        val codeReady: suspend (ToolCallData) -> Unit,
        val keySelected: (String?, Int?) -> Unit,
        val emit: suspend (AgentEvent) -> Unit,
    )

    /**
     * Nested events inside one provider batch, dispatched in order.
     * Only the display/intake subset is handled: provider-changed,
     * retrying, response-state, thinking-configured, usage, done,
     * failure, and a nested batch itself are ignored here, exactly as
     * the inline dispatch ignored them (the top-level handler owns
     * those; a batch never carries them from a well-behaved provider,
     * and flattening here would change the event sequence).
     */
    suspend fun streamBatch(host: StreamBatchHost, events: List<StreamEvent>) {
        events.forEach { nested ->
            when (nested) {
                is StreamEvent.TextDelta -> host.answerText(nested.text)
                is StreamEvent.ThinkingDelta -> host.thinkingDelta(nested.text)
                is StreamEvent.ToolCallDelta -> host.codeDelta(nested)
                is StreamEvent.ToolCallReady -> host.codeReady(nested.call)
                is StreamEvent.ToolCallBatch -> nested.calls.forEach { host.codeReady(it) }
                is StreamEvent.KeySelected -> host.keySelected(nested.keyId, nested.keySlot)
                is StreamEvent.NetworkPhase ->
                    host.emit(AgentEvent.NetworkPhase(nested.phase, nested.host))
                else -> {}
            }
        }
    }

    /**
     * The tail of every stream-event handling: throttled stream
     * progress for response-output events, then thinking progress when
     * the timing changed. [nowNs] is only read for response-output
     * events; the char/token counts are only read when a progress
     * event actually emits; [markEmitted] stamps the throttle before
     * the emit, so a throwing emitter leaves the same state the
     * inline code left. Event order is unchanged.
     */
    suspend fun streamProgressTail(
        event: StreamEvent,
        previousTiming: ThinkingTiming,
        timing: ThinkingTiming,
        lastEmitNs: Long,
        nowNs: () -> Long,
        outputChars: () -> Int,
        thinkingChars: () -> Int,
        outputTokens: () -> Int,
        markEmitted: (Long) -> Unit,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        if (event.hasResponseOutput()) {
            val now = nowNs()
            if (now - lastEmitNs >= 250_000_000L) {
                markEmitted(now)
                emit(AgentEvent.StreamProgress(
                    eventType = event.javaClass.simpleName,
                    outputChars = outputChars(),
                    thinkingChars = thinkingChars(),
                    outputTokens = outputTokens().takeIf { it > 0 },
                ))
            }
        }
        if (timing != previousTiming) emit(AgentEvent.ThinkingProgress(timing))
    }

    /** Exact identity fields only; strip/keySlot unknown tokens must not mask the verdict. */
    fun stallIdentity(summary: String): String {
        val fields = summary.split(';').mapNotNull {
            val parts = it.trim().split('=', limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()
        val identity = listOf("prefix", "history", "system", "tools", "model",
            "wire", "endpoint", "params", "routingKey", "retention")
            .mapNotNull { fields[it] }
        return when {
            identity.isEmpty() -> "unknown"
            "changed" in identity -> "changed"
            "unknown" in identity -> "unknown"
            else -> "same"
        }
    }

    /**
     * Stall detail appended to the usage row's cache diagnostics after
     * a stall/network retry; null when no stall preceded the request.
     * Labels and numbers only, byte-identical to the inline string.
     */
    fun stallDiagnosticDetail(
        stall: StallRetryInfo?,
        networkKind: NetworkFailureKind,
    ): String? = stall?.let { stall ->
        "stallKind=${if (stall.kind == "first-token") "firstToken" else "midstream"}" +
            ";stallMs=${stall.silentMs};stallRetry=${stall.retryCount}" +
            ";stallIdentity=${stallIdentity(stall.identitySummary)}" +
            ";networkKind=${networkKind.name.lowercase()}"
    }

    /**
     * Engine dependencies for the usage branch. Callbacks read/write
     * the run loop's own vars at call time, exactly as the inline
     * branch did: [config] is re-read for every field (a provider
     * change earlier in the stream is honored, and no snapshot is
     * taken before the suspending ratio persist), the pending-request
     * counts and learned ratios are re-read at each use, and the
     * pending-prefix label/identity detail are read only while the
     * usage event's diagnostics argument is built. The three
     * cache-diagnostic recorders and the diagnostics builder are the
     * engine's own (CachePrefixLogger / cacheDiagnosticsFor), passed
     * in so their order against the usage emit is pinned by tests.
     */
    data class UsageHost(
        val sessionId: String,
        val config: () -> ProviderConfig,
        val requestOptions: RequestOptions,
        val setSuccessfulKey: (String?, Int?) -> Unit,
        val recordUsage: (String, Int, Int) -> Unit,
        val recordSuccessfulKey: (String, String?, Int?) -> Unit,
        val pendingRequestChars: () -> Long,
        val pendingImageTokens: () -> Int,
        val learnedRatios: () -> Map<String, Double>,
        val setLearnedRatios: (Map<String, Double>) -> Unit,
        val setEstimateAnchor: (ContextEstimator.Anchor) -> Unit,
        val recordAnchor: (String, String, Int, Long, Int) -> Unit,
        val learnCharsPerToken: suspend (String, Double) -> Unit,
        val setReasoningTokens: (Int?) -> Unit,
        val setOutputTokens: (Int) -> Unit,
        val pendingLabel: () -> String,
        val pendingIdentityDetail: (String?, Int?) -> String?,
        val stallInfo: () -> StallRetryInfo?,
        val networkKind: () -> NetworkFailureKind,
        val diagnostics: (ProviderConfig, RequestOptions, Int, String?, String?) -> CacheDiagnostics,
        val emit: suspend (AgentEvent) -> Unit,
    )

    /**
     * One usage event from the stream: successful-key capture, the
     * cache-diagnostic records (usage, successful key, estimate
     * anchor), chars-per-token learning with its persisted update,
     * reasoning/output token capture, then the usage emit carrying
     * the diagnostics built from the pending prefix and any stall
     * detail, in that order, exactly as the inline branch did. The
     * records run before the emit, so a usage row never reaches the
     * UI ahead of the diagnostic state it reports.
     */
    suspend fun usage(host: UsageHost, event: StreamEvent.Usage) {
        if (event.keyId != null) {
            host.setSuccessfulKey(event.keyId, event.keySlot)
        }
        host.recordUsage(host.sessionId, event.cachedInputTokens, event.inputTokens)
        host.recordSuccessfulKey(host.sessionId, event.keyId, event.keySlot)
        // Anchor later estimates to this counted request and
        // learn the chars-per-token ratio for this model.
        if (event.inputTokens > 0 && host.pendingRequestChars() > 0) {
            val key = TextFileWrites.modelKey(host.config().id, host.config().model)
            val learned = ContextEstimator.learn(
                host.learnedRatios()[key], host.pendingRequestChars(),
                event.inputTokens, host.pendingImageTokens())
            val prior = host.learnedRatios()[key]
            host.setLearnedRatios(host.learnedRatios() + (key to learned))
            host.setEstimateAnchor(ContextEstimator.Anchor(
                key, event.inputTokens, host.pendingRequestChars(), host.pendingImageTokens()))
            host.recordAnchor(host.sessionId, key,
                event.inputTokens, host.pendingRequestChars(), host.pendingImageTokens())
            if (prior == null || kotlin.math.abs(learned - prior) > 0.01) {
                runCatching { host.learnCharsPerToken(key, learned) }
            }
        }
        host.setReasoningTokens(event.reasoningTokens)
        host.setOutputTokens(event.outputTokens)
        host.emit(
            AgentEvent.Usage(
                event.inputTokens, event.outputTokens,
                event.cachedInputTokens, event.cacheWriteTokens,
                host.config().model, host.config().name, cacheReported = event.cacheReported,
                reasoningTokens = event.reasoningTokens,
                providerKey = com.androidharness.app.llm.ModelsDev.providerKeyFor(host.config().baseUrl),
                providerId = host.config().id,
                cachePrices = if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(host.config().id)) null else com.androidharness.app.llm.ModelsDev.exactCachePrices(host.config().baseUrl, host.config().model),
                diagnostics = host.diagnostics(host.config(), host.requestOptions, event.inputTokens,
                    host.pendingLabel(),
                    listOfNotNull(
                        host.pendingIdentityDetail(event.keyId, event.keySlot),
                        stallDiagnosticDetail(
                            host.stallInfo(), host.networkKind()),
                    ).joinToString(";").ifBlank { null }),
            )
        )
    }

    /**
     * Engine dependencies for code/answer intake. Callbacks read/write
     * the run loop's own vars at call time, exactly as the local
     * functions did: [appendText]/[appendCall] resolve the current
     * builder/list (an attempt reset swaps both), [bufferedToolCallModels]
     * and [fileBlocksDeclined] read the current settings/flag, and
     * [workspaceCall] binds the round's execution workspace. The
     * tracker, file-block stream, and fragment map are the round's own
     * instances, passed by reference.
     */
    data class CodeIntakeHost(
        val isChat: Boolean,
        val bufferKey: String,
        val bufferedToolCallModels: () -> Set<String>,
        val markBufferedToolCalls: suspend (String) -> Unit,
        val markFileBlocksDeclined: suspend (String) -> Unit,
        val fileBlocks: FileBlockStream?,
        val fileBlocksDeclined: () -> Boolean,
        val setFileBlocksDeclined: () -> Unit,
        val workspaceCall: (ToolCallData) -> ToolCallData,
        val appendCall: (ToolCallData) -> Unit,
        val codeTracker: LiveCodeTracker,
        val execWorkspace: WorkspaceFs,
        val argumentFragments: MutableMap<String, Int>,
        val markToken: () -> Unit,
        val appendText: (String) -> Unit,
        val nowNs: () -> Long,
        val emit: suspend (AgentEvent) -> Unit,
    )

    /**
     * One finished tool call from the stream: buffered-model learning,
     * file-block fill (or decline learning) with its draft-removed
     * event, workspace labeling, append, then the live draft, in that
     * order, exactly as the local function did.
     */
    suspend fun codeReady(host: CodeIntakeHost, original: ToolCallData) {
        var call = original
        if (!host.isChat && call.name in LiveCodePreview.tools &&
            call.argumentsJson.length >= TextFileWrites.BUFFERED_MIN_CHARS &&
            (host.argumentFragments[call.id] ?: 0) <= 1 &&
            host.bufferKey !in host.bufferedToolCallModels()) {
            runCatching { host.markBufferedToolCalls(host.bufferKey) }
        }
        host.fileBlocks?.let { blocks ->
            val filled = TextFileWrites.fill(call, blocks)
            if (filled != null) {
                call = filled.first
                host.emit(AgentEvent.CodeDraftRemoved(filled.second.draftId))
            } else if (TextFileWrites.isMarkerCall(call) && !host.fileBlocksDeclined()) {
                host.setFileBlocksDeclined()
                runCatching { host.markFileBlocksDeclined(host.bufferKey) }
            }
        }
        val labeled = if (host.isChat) call else host.workspaceCall(call)
        host.appendCall(labeled)
        if (!host.isChat) host.codeTracker.ready(labeled, host.execWorkspace)
            ?.let { host.emit(AgentEvent.CodeDraft(it)) }
    }

    /**
     * One tool-call argument fragment: token stamp and fragment count
     * for non-empty arguments, then the throttled live draft, in that
     * order. Empty fragments stamp and count nothing but still reach
     * the tracker, exactly as the local function did.
     */
    suspend fun codeDelta(host: CodeIntakeHost, event: StreamEvent.ToolCallDelta) {
        if (event.arguments.isNotEmpty()) {
            host.markToken()
            host.argumentFragments[event.id] = (host.argumentFragments[event.id] ?: 0) + 1
        }
        if (!host.isChat) host.codeTracker.delta(event, host.execWorkspace)
            ?.let { host.emit(AgentEvent.CodeDraft(it)) }
    }

    /** Live previews for file blocks in the reply, throttled like tool argument previews. */
    suspend fun blockPreviews(host: CodeIntakeHost, blocks: FileBlockStream) {
        val now = host.nowNs()
        for (block in blocks.touched.toList()) {
            if (block.consumed) continue
            if (!block.closed && block.previewAt != 0L && now - block.previewAt < 80_000_000L) continue
            block.previewAt = now
            host.codeTracker.delta(StreamEvent.ToolCallDelta(block.draftId, "write_file",
                TextFileWrites.previewArguments(block), replace = true), host.execWorkspace, force = true)
                ?.let { host.emit(AgentEvent.CodeDraft(it)) }
        }
    }

    /**
     * One answer-text delta: token stamp for non-empty text, file
     * blocks split out of the visible reply, append, emit (empty
     * visible text still emits when no file-block stream is active),
     * then block previews, in that order.
     */
    suspend fun answerText(host: CodeIntakeHost, delta: String) {
        if (delta.isNotEmpty()) host.markToken()
        val visible = host.fileBlocks?.feed(delta) ?: delta
        host.appendText(visible)
        if (visible.isNotEmpty() || host.fileBlocks == null) host.emit(AgentEvent.Text(visible))
        host.fileBlocks?.let { blockPreviews(host, it) }
    }
}
