package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.LlmProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.hasResponseOutput
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.WorkspaceToolRouting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Side-question aside cluster extracted verbatim from AgentEngine
 * (god-object slice): ask/stream/execute for warm side questions, the
 * goal judge, and Live Mode. The request reuses the captured main
 * request's system prompt, tool schemas, messages, and reasoning
 * options unchanged, so the cached prefix is read instead of billed
 * again; thinking is never touched here. Engine dependencies arrive
 * through [Host] providers read at call time, so prefix reuse, retry
 * and stall policy, read-only tool gating, image handling, and every
 * event/result byte are identical to the in-engine code.
 */
internal object SideQuestionRunner {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * AgentEngine dependencies for the aside loop. Every member is the
     * engine's own value or a provider read at call time, so warm-aside
     * cache semantics are identical to the in-engine code.
     */
    internal class Host(
        val providerFactory: (ProviderConfig) -> LlmProvider,
        /** The app's full registry; web_search/web_fetch run unscoped here. */
        val registry: ToolRegistry,
        val stallSettingMs: suspend () -> Long,
        val activitySink: () -> ((String, AgentEvent) -> Unit)?,
        val imageText: com.androidharness.app.data.ImageText?,
        val imageTextEnabled: suspend () -> Boolean,
        val withImagesResolved: (ChatMessage) -> ChatMessage,
        val withImageText: suspend (ChatMessage) -> ChatMessage,
        val emptyAnswerReason: (String, String?, String?, Int?) -> String?,
    )

    /**
     * Answers a side question on [context] without touching the chat. The
     * request reuses the main loop's system prompt, tool schemas, messages and
     * reasoning options unchanged, so the cached prefix is read instead of
     * billed again. Only read-only tools run, and nothing is persisted.
     */
    fun askAside(host: Host, context: SideContext, question: String, history: List<SideTurn> = emptyList()): Flow<SideEvent> =
        streamAside(host, context, SideQuestion.requestMessages(context, question, history))

    /**
     * The side-question loop over an explicit request. Live Mode sends its own
     * multi-turn conversation here; [allows] picks the tools that may run and
     * [intercept] answers calls the caller handles itself, such as handing work
     * to the main agent.
     */
    fun streamAside(
        host: Host,
        context: SideContext,
        initial: List<ChatMessage>,
        allows: (com.androidharness.app.tools.Tool) -> Boolean = SideQuestion::allows,
        refusal: (String) -> String = SideQuestion::refusal,
        intercept: (suspend (ToolCallData) -> ToolResult?)? = null,
    ): Flow<SideEvent> = channelFlow {
        // Warm aside and warm goal-judge share this loop: cacheClass aside
        // with routing pinned to the captured main class, no 24h retention.
        // Cold aside and Live contexts (warm=false) pass through unchanged.
        val context = SideQuestion.warmContext(context)
        withContext(context.runContext ?: kotlin.coroutines.EmptyCoroutineContext) {
            var config = context.config
            val provider = host.providerFactory(config)
            val local = com.androidharness.app.local.LocalModelCatalog.isLocal(config.id)
            val imageInput = context.options.modelCatalogs[config.id]?.firstOrNull { it.id == config.model }?.imageInput
                ?: com.androidharness.app.llm.visionCapable(config.model)
            val working = initial.toMutableList()
            val asideFailureLoop = DeterministicToolFailureLoop()
            for (round in 1..SideQuestion.MAX_ROUNDS) {
                val lastRound = round == SideQuestion.MAX_ROUNDS
                if (lastRound) working += ChatMessage(role = Role.USER, text = SideQuestion.ROUND_LIMIT_NOTE)
                var text = StringBuilder()
                var thinking = StringBuilder()
                var calls = mutableListOf<ToolCallData>()
                var responseState: com.androidharness.app.core.ProviderMessageState? = null
                var timing = ThinkingTiming()
                var finishReason: String? = null
                var outputTokens = 0
                var reasoningTokens: Int? = null
                var started = false
                var requestStartedNs = System.nanoTime()
                var asideKeyId: String? = null
                var asideOptions = context.options
                val asideStallWindow = if (local) 600_000 else host.stallSettingMs()
                val asideFirstWindow = StreamRetrier.firstOutputWindow(asideStallWindow, context.options, config)
                val asideRecovery = !local && !StreamRetrier.selfHosted(config) &&
                    asideStallWindow < StreamRetrier.NO_STALL_LIMIT_MS / 2
                val (asideRecoveryFirst, asideRecoveryGap) = StreamRetrier.recoveryWindows(
                    asideStallWindow, asideFirstWindow,
                    context.options.thinking != ThinkingLevel.OFF, asideRecovery)

                suspend fun observe(event: StreamEvent) {
                    if (event.hasResponseOutput()) started = true
                    when (event) {
                        is StreamEvent.Batch -> event.events.forEach { observe(it) }
                        is StreamEvent.TextDelta -> { text.append(event.text); send(SideEvent.Text(event.text)) }
                        is StreamEvent.ThinkingDelta -> { thinking.append(event.text); send(SideEvent.Thinking(event.text)) }
                        is StreamEvent.ToolCallReady -> calls += event.call
                        is StreamEvent.ToolCallBatch -> calls += event.calls
                        is StreamEvent.ResponseState -> responseState = event.state
                        is StreamEvent.ProviderChanged -> { config = event.config; send(SideEvent.ProviderChanged(event.config)) }
                        is StreamEvent.Retrying -> send(SideEvent.Retrying(event.attempt, event.reason))
                        is StreamEvent.KeySelected -> asideKeyId = event.keyId
                        is StreamEvent.NetworkPhase -> host.activitySink()?.invoke(
                            context.sessionId, AgentEvent.NetworkPhase(event.phase, event.host))
                        is StreamEvent.Usage -> {
                            outputTokens = event.outputTokens
                            reasoningTokens = event.reasoningTokens
                            send(SideEvent.Usage(AgentEvent.Usage(
                                event.inputTokens, event.outputTokens, event.cachedInputTokens, event.cacheWriteTokens,
                                config.model, config.name, cacheReported = event.cacheReported,
                                reasoningTokens = event.reasoningTokens,
                                providerKey = com.androidharness.app.llm.ModelsDev.providerKeyFor(config.baseUrl),
                                providerId = config.id,
                                cachePrices = if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(config.id)) null
                                    else com.androidharness.app.llm.ModelsDev.exactCachePrices(config.baseUrl, config.model),
                                diagnostics = cacheDiagnosticsFor(config, context.options, event.inputTokens),
                            )))
                        }
                        is StreamEvent.Done -> finishReason = event.finishReason
                        else -> Unit
                    }
                }

                val failure = StreamRetrier.run(
                    streamFor = { provider.streamChat(config, context.apiKey, context.systemPrompt, working.toList(), context.tools, asideOptions) },
                    onAttemptStart = {
                        text = StringBuilder(); thinking = StringBuilder(); calls = mutableListOf()
                        responseState = null; timing = ThinkingTiming(); finishReason = null
                        outputTokens = 0; reasoningTokens = null; started = false
                        requestStartedNs = System.nanoTime()
                    },
                    hasOutput = { started || text.isNotEmpty() || thinking.isNotEmpty() || calls.isNotEmpty() },
                    handleEvent = { event ->
                        val previous = timing
                        timing = timing.observe(event, ThinkingTiming.now())
                        observe(event)
                        if (timing != previous) send(SideEvent.ThinkingProgress(timing))
                    },
                    retryReason = { it.take(200) },
                    emitEvent = { retry ->
                        asideOptions = if (retry.keyScopedFault) context.options
                            else if (retry.stall != null || retry.networkKind != NetworkFailureKind.NONE)
                                context.options.copy(pinnedKeyId = asideKeyId, disableKeyFailover = true)
                            else asideOptions
                        send(SideEvent.Retrying(retry.attempt, retry.reason, retry.stall, retry.networkKind))
                    },
                    stallTimeoutMs = asideStallWindow,
                    firstOutputTimeoutMs = asideFirstWindow,
                    allowRetries = !local,
                    retryStalls = !StreamRetrier.selfHosted(config),
                    allowStallRecovery = asideRecovery,
                    recoveryFirstOutputMs = asideRecoveryFirst,
                    recoveryGapMs = asideRecoveryGap,
                    partialCounts = { Triple(text.length, thinking.length, calls.size) },
                    onNetworkPhase = { phase ->
                        host.activitySink()?.invoke(context.sessionId, AgentEvent.NetworkPhase(phase.phase, phase.host))
                    },
                    onFailure = { message, kind ->
                        host.activitySink()?.invoke(context.sessionId, AgentEvent.RequestFailed(message, kind))
                    },
                )
                if (failure != null) {
                    send(SideEvent.Failed(failure))
                    return@withContext
                }
                if (text.isBlank() && calls.isEmpty()) {
                    send(SideEvent.Finished(host.emptyAnswerReason(text.toString(), thinking.toString(), finishReason, reasoningTokens)))
                    return@withContext
                }
                val assistant = ChatMessage(
                    role = Role.ASSISTANT,
                    text = text.toString(),
                    toolCalls = calls.toList(),
                    thinking = thinking.toString(),
                    thinkingMs = timing.durationMs(ThinkingTiming.now()),
                    outputTokens = outputTokens,
                    generationMs = ((System.nanoTime() - requestStartedNs) / 1_000_000).coerceAtLeast(1),
                    generation = com.androidharness.app.core.GenerationMetadata(reasoningTokens = reasoningTokens, model = config.model),
                ).let { it.copy(generation = it.generation.copy(state = responseState?.boundTo(it))) }
                working += assistant
                send(SideEvent.AssistantCommitted(assistant))
                if (calls.isEmpty()) {
                    send(SideEvent.Finished())
                    return@withContext
                }
                calls.forEach { send(SideEvent.ToolStarted(it)) }
                val results = coroutineScope {
                    calls.map { call ->
                        async {
                            call to if (lastRound) ToolResult(false, SideQuestion.ROUND_LIMIT_NOTE)
                                else intercept?.invoke(call) ?: executeAside(host, call, context, imageInput, allows, refusal, asideFailureLoop)
                        }
                    }.awaitAll()
                }
                for ((call, result) in results) {
                    val message = ChatMessage(
                        role = Role.TOOL, text = result.output, toolCallId = call.id, toolName = call.name,
                        isError = !result.ok, images = listOfNotNull(result.image),
                        generation = com.androidharness.app.core.GenerationMetadata(execution = result.execution, research = result.research, settings = result.settings, chatHistory = result.chatHistory, storageAccess = result.storageAccess),
                    )
                    working += when {
                        imageInput -> host.withImagesResolved(message)
                        message.images.isNotEmpty() && host.imageText != null && host.imageTextEnabled() -> host.withImageText(host.withImagesResolved(message))
                        else -> message
                    }
                    send(SideEvent.ToolFinished(message))
                }
            }
            send(SideEvent.Finished("The side question used its tool budget before answering. Ask a narrower question."))
        }
    }

    private suspend fun executeAside(
        host: Host,
        call: ToolCallData,
        context: SideContext,
        imageInput: Boolean,
        allows: (com.androidharness.app.tools.Tool) -> Boolean,
        refusal: (String) -> String,
        failureLoop: DeterministicToolFailureLoop = DeterministicToolFailureLoop(),
    ): ToolResult {
        val signature = ReadOnlyToolCallPolicy.signature(call)
        failureLoop.blockedAttempt(signature, allowReadOnlyRecovery = true)?.let { previous ->
            host.activitySink()?.invoke(context.sessionId, AgentEvent.ToolLoopState(
                call.name, previous.count,
                if (previous.blockedAttempts >= 2)
                    "loop breaker ignored ${previous.blockedAttempts} times: escalating"
                else "blocked third identical deterministic failure", previous.errorClass,
                suggestedFix = previous.hint, blocked = true))
            return DeterministicToolFailureLoop.blockedResult(call.name, previous)
        }
        val scoped = context.registry.get(call.name) ?: return withRecoveryHint(ToolResult(false,
            com.androidharness.app.tools.ToolNameAliases.unknownMessage(call.name, context.registry.names().filter { context.registry.get(it)?.let(allows) == true }.toSet())))
        if (!allows(scoped)) return ToolResult(false, refusal(call.name))
        // Chat research tools count against the main turn's source budget; side reads use the unscoped ones.
        val tool = if (call.name == "web_search" || call.name == "web_fetch") host.registry.get(call.name) ?: scoped else scoped
        val runConfig = context.runContext
        if (runConfig?.denies(tool) == true) return ToolResult(false, "${call.name} is disabled by this Code agent's tool rules.")
        val permission = runConfig?.config?.let { com.androidharness.app.config.ConfigToolPolicy.permission(it, tool, context.permissionMode) } ?: "allow"
        if (permission != "allow" || context.permissionMode == PermissionMode.CONFIRM_ALL) return ToolResult(false,
            "${call.name} needs approval here, and side questions never ask for it. Answer from the context you already have.")
        val args = try { json.parseToJsonElement(call.argumentsJson).jsonObject }
            catch (e: Exception) { return withRecoveryHint(ToolResult(false, "Invalid tool arguments: the arguments were not valid JSON. Next: resend with a JSON object matching the tool schema.")) }
        // Side questions are read-only capability by construction; per-call
        // check catches conditional tools (e.g. mutating http_request).
        CapabilityGate.refusal(com.androidharness.app.data.CapabilityMode.READ_ONLY, AgentMode.ACT, tool, args)
            ?.let { return ToolResult(false, it.text) }
        val route = try { WorkspaceToolRouting.route(tool, args, context.workspace, ToolContext(context.workspace, context.sandboxOff, context.sessionId))
                .also { WorkspaceToolRouting.requireStorage(tool, args, it) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { return ToolResult(false, e.message ?: "Workspace access was denied.") }
        val toolContext = ToolContext(route.workspace, context.sandboxOff, context.sessionId,
            configuration = runConfig?.config, skills = runConfig?.skills, imageInputAllowed = imageInput)
        val result = try { tool.execute(args, toolContext) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { com.androidharness.app.tools.plainToolErrorResult(call.name, e) }
        val cleaned = result.redacted().let { it.copy(output = runConfig?.redact(it.output) ?: it.output) }
        val loopState = failureLoop.record(signature, cleaned)
        if (loopState != null) {
            host.activitySink()?.invoke(context.sessionId, AgentEvent.ToolLoopState(
                call.name, loopState.count,
                if (loopState.count >= 2) "armed: next identical deterministic failure blocked"
                else "tracking repeated deterministic failure",
                loopState.errorClass, suggestedFix = loopState.hint))
        } else if (cleaned.ok) failureLoop.clear(signature)
        if (!tool.isReadOnly && cleaned.ok) failureLoop.noteStateChange(
            call.name + " " + call.argumentsJson)
        // Same first-failure recovery guidance as the main guard.
        return withRecoveryHint(cleaned)
    }
}
