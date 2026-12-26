package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.LlmProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.WorkspaceToolRouting
import com.androidharness.app.workspace.ChatWorkspaceFs
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Subagent runner extracted verbatim from AgentEngine (god-object slice):
 * the nested-agent loop behind the `task` tool — frozen subagent system
 * prompt and tool snapshot, main-prefix reuse when the spawn runs on the
 * parent's provider/model, routing that follows the prefix actually sent,
 * the forbidden-tool execution gate, and final-answer-only return. Engine
 * dependencies arrive through [Host] providers read at call time, so
 * prefix/cache semantics, thinking level (inherited from the parent's
 * request options, never overridden here), permission gating, and every
 * prompt, schema, tool result, and event byte are identical to the
 * in-engine code.
 */
internal object SubagentRunner {

    /** Engine dependencies for [run]; providers read current values at call time. */
    class Host(
        val providerFactory: (ProviderConfig) -> LlmProvider,
        val cavemanSettings: suspend () -> com.androidharness.app.data.AppSettings,
        val skills: com.androidharness.app.skills.SkillStore,
        val runtimeEnvironment: suspend (
            WorkspaceFs, String?, AgentMode, PermissionMode,
            List<com.androidharness.app.llm.ToolSchema>,
        ) -> String,
        val modelIdentity: (
            com.androidharness.app.llm.ProviderConfig,
            Map<String, List<com.androidharness.app.llm.ModelEntry>>,
        ) -> String,
        val stallSettingMs: suspend () -> Long,
        val workspaceCall: (ToolCallData, WorkspaceFs) -> ToolCallData,
        val activitySink: () -> ((String, AgentEvent) -> Unit)?,
        val answerNudge: String,
        val json: Json,
        val withImagesResolved: (ChatMessage) -> ChatMessage,
        val executeWithFailureGuard: suspend (
            call: ToolCallData,
            deterministicFailures: DeterministicToolFailureLoop,
            toolCallCache: TurnToolCallCache,
            mode: PermissionMode,
            sessionAllowedTools: MutableSet<String>,
            workspace: WorkspaceFs,
            sessionId: String,
            turnId: String,
            agentMode: AgentMode,
            requestOptions: RequestOptions,
            config: ProviderConfig,
            apiKey: String,
            registry: com.androidharness.app.tools.ToolRegistry,
            resolveSubagentModel: (suspend (String) -> SubagentModelResolution)?,
            emitEvent: suspend (AgentEvent) -> Unit,
            skillScope: String,
        ) -> ToolResult,
    )

    private fun subagentTools(
        registry: com.androidharness.app.tools.ToolRegistry,
        ctx: ToolContext,
        actionTools: Boolean,
    ): List<com.androidharness.app.llm.ToolSchema> =
        registry.schemas(readOnlyOnly = !actionTools, context = ctx).filter {
            !SubagentPrefix.isForbidden(it.name)
        }

    /**
     * Runs a nested agent to answer [prompt] and returns its final
     * message as the tool result. Only the final answer comes back to the parent, so
     * broad exploration never bloats the main conversation. Usage is
     * re-emitted so it rolls into the session totals (same as compaction).
     * Each action the subagent takes is emitted as [AgentEvent.SubagentStep]
     * keyed by the parent task call, so the UI can show live progress.
     * Cancellation propagates from the parent run.
     */
    suspend fun run(
        host: Host,
        prompt: String,
        title: String?,
        parentCallId: String,
        config: com.androidharness.app.llm.ProviderConfig,
        apiKey: String,
        workspace: WorkspaceFs,
        requestOptions: RequestOptions,
        emitEvent: suspend (AgentEvent) -> Unit,
        registry: com.androidharness.app.tools.ToolRegistry,
        permissionMode: PermissionMode,
        sessionAllowedTools: MutableSet<String>,
        sessionId: String,
        turnId: String,
        actionTools: Boolean,
    ): ToolResult {
        var config = config
        suspend fun step(line: String) = emitEvent(AgentEvent.SubagentStep(parentCallId, line))
        emitEvent(AgentEvent.ProviderUsed(config.id))
        val label = if (title.isNullOrBlank()) "Task" else "Task [$title]"
        step("$label: ${prompt.take(80)}")
        step("Model: ${config.name} · ${config.model}")
        val provider = host.providerFactory(config)
        // Subagent answers are folded back into the parent's context, so the
        // reply style applies here too. Code, paths and quoted errors stay exact.
        val caveman = host.cavemanSettings()
        val system = com.androidharness.app.caveman.CavemanPolicy.apply(
            (if (actionTools) {
                "You are a coding subagent inside a coding harness. You may edit files and run tools " +
                    "to complete the delegated task, under the parent run's permission mode. "
            } else {
                "You are a read-only research subagent inside a coding harness. " +
                    "Explore the workspace with the tools you have (read_file, list_dir, " +
                    "search_files, grep, file_info, web_fetch/search, and CodeGraph when available) to answer the task. " +
                    "You must not modify anything. "
            }) +
                "You cannot ask questions or spawn subagents; if something " +
                "is ambiguous, state your assumption and continue. " +
                "When reporting file properties like newlines or byte counts, inspect with file_info rather than inferring from line counts. " +
                "Finish with a complete, self-contained answer: your final message is the " +
                "ONLY thing returned to the caller, so include file paths, line references " +
                "and concrete details, and no meta-commentary." +
                ((workspace as? ChatWorkspaceFs)?.let(WorkspaceToolRouting::instructions) ?: "") +
                HarnessEnvironmentPrompt.skillGuide((kotlin.coroutines.coroutineContext[com.androidharness.app.config.ConfigRunContext]?.skills ?: host.skills.forWorkspace(workspace))
                    .view(HarnessEnvironmentPrompt.SKILL).getOrNull()?.content),
            installed = caveman.cavemanInstalled,
            intensity = caveman.cavemanIntensity,
            wenyan = caveman.cavemanWenyan,
        )
        val runConfig = kotlin.coroutines.coroutineContext[com.androidharness.app.config.ConfigRunContext]
        val ctx = ToolContext(workspace, permissionMode == PermissionMode.FULL_ACCESS, sessionId,
            configuration = runConfig?.config, skills = runConfig?.skills)
        // No separate budget quota here: capping output made reasoning models
        // burn the cap on thinking before ever answering (reasoning streamed,
        // no answer). Subagents get the main loop's full output budget.

        // Prefix reuse: when this spawn runs on the parent's provider and
        // model and the round was eligible, the subagent sends the main
        // system prompt and tool list verbatim, so its first request reads
        // the prefix the parent already warmed. Role, forbidden tools and
        // the live environment ride the first user message instead of the
        // system head, and forbidden calls are gated at execution below.
        // A different subagent model, a Chat run, deferred tools, or no
        // captured prefix keep the legacy short prompt: the main prefix
        // would be cold bytes there, larger than the short prompt.
        val mainPrefix = kotlin.coroutines.coroutineContext[SubagentPrefixContext]
            ?.takeIf { it.reusableFor(config) }
        // Cache: freeze the subagent system prompt and tool snapshot for the
        // whole run. Rebuilding runtimeEnvironment every iteration mutated
        // the prefix head each round, and re-deriving tools let presence
        // flips insert schemas mid-list. Parallel subagents share this
        // stable head (system + tools) and diverge only at their task
        // prompt, so the shared part is exactly what prefix cache can hit.
        val frozenSubTools = mainPrefix?.tools ?: subagentTools(registry.filter { runConfig?.denies(it) != true && (runConfig == null || com.androidharness.app.config.ConfigToolPolicy.permission(runConfig.config, it, permissionMode) != "deny") }, ctx, actionTools)
        val environment = host.runtimeEnvironment(workspace, sessionId,
            if (actionTools) AgentMode.ACT else AgentMode.PLAN, permissionMode, frozenSubTools) +
            host.modelIdentity(config, requestOptions.modelCatalogs)
        val frozenSubSystem = if (mainPrefix != null) mainPrefix.systemPrompt
            else system + (runConfig?.config?.prompt(runConfig.agent) ?: "") + environment
        val history = mutableListOf(ChatMessage(role = Role.USER, text = if (mainPrefix == null) prompt
            else SubagentPrefix.firstUserMessage(
                actionTools = actionTools,
                prompt = prompt,
                environment = environment,
                // The main system already carries the default agent's
                // project prompt; a named plugin agent's profile is the
                // only part that must be added here.
                agentPrompt = if (runConfig == null || runConfig.agent == runConfig.config.defaultAgent) ""
                    else runConfig.config.prompt(runConfig.agent),
            )))
        // Shared-prefix identity for routing and usage evidence: head
        // hash names the system head spawns share, tools hash proves
        // the attached tool prefix matches too (the head alone cannot:
        // tool filtering can differ under an identical system).
        val subagentHeadHash = com.androidharness.app.llm.PromptCachePolicy
            .routingHeadHash(frozenSubSystem)
        val subagentHead = "h" + subagentHeadHash.take(12)
        val subagentToolsHash = "h" + FrozenSystemCache.sha256(
            frozenSubTools.joinToString("\u0000") {
                it.name + "\u0000" + it.description + "\u0000" + it.parametersJson.toString()
            },
        ).take(12)
        // Routing follows the prefix actually sent. A reused main prefix
        // pins the routing class and session key to the parent's, like a
        // warm aside, so it lands on the backend holding that prefix;
        // diagnostics still record the subagent class. The legacy prompt
        // is a different prefix, so it keeps its own routing class.
        // A parent stall-retry pin or attempt number must not leak into
        // the spawn: the pin names a saved key of the parent's provider
        // (a configured subagent provider may not even have it, which
        // fails the exact-retry check outright), and the attempt number
        // would label this spawn's first request a retry in usage
        // diagnostics. The subagent's own stall retry re-pins below.
        val subOptions = if (mainPrefix != null) requestOptions.copy(
            cacheClass = "subagent",
            cacheRoutingClass = requestOptions.cacheRoutingClass ?: requestOptions.cacheClass,
            pinnedKeyId = null,
            disableKeyFailover = false,
            debugAttempt = 1,
        ) else requestOptions.copy(
            // Legacy spawns share one routing slot per identical
            // prefix head (hybrid unshard, see
            // SubagentPrefix.legacyCacheKey): per-spawn sharding
            // guaranteed a cold shared head on every first iteration
            // and split the sticky API-key scope, while the spill
            // risk it avoided is a soft ~15 requests/min per
            // prefix+key overflow (one-time miss, not a 429). Usage
            // rows record subagentRoute=legacyShared with head/tools
            // hashes and per-head burst60s so first-iteration cached
            // share vs burst rate can still falsify this.
            cacheKey = SubagentPrefix.legacyCacheKey(requestOptions.cacheKey, subagentHeadHash),
            cacheClass = "subagent",
            cacheRoutingClass = null,
            pinnedKeyId = null,
            disableKeyFailover = false,
            debugAttempt = 1,
        )
        // Routing evidence for the usage row; see the legacy branch
        // above. Shard hash groups one spawn's iterations; head and
        // tools hashes (above) identify spawns that truly share a
        // prefix; burst counts sends across same-session, same-head
        // spawns in the trailing 60s.
        val subagentShard = "h" + FrozenSystemCache.sha256(parentCallId).take(8)
        var iteration = 0
        var nudged = false
        val subDeterministicFailures = DeterministicToolFailureLoop()
        val subToolCallCache = TurnToolCallCache()
        // Loop-guard parity with the main loop: varied-call loops that
        // never trip the deterministic breaker still steer, then go
        // answer-only, then stop — but STOP ends only this subagent and
        // returns a failed task result; the parent run is notified via
        // the step feed and keeps going, never Finished.
        val subLoopGuard = LoopGuard()
        var subLoopStage = LoopGuardStage.NONE
        val loopBreakerNotes = mutableListOf<String>()
        val loopBreakerNotified = mutableSetOf<String>()
        // No step cap (user decision): a subagent runs until it answers, fails
        // structurally, or its provider stops responding. long research
        // passes are legitimate, and the parent sees real failures only.
        while (true) {
            kotlin.coroutines.coroutineContext[TaskBudget]?.check()
            iteration++
            val text = StringBuilder()
            val calls = mutableListOf<ToolCallData>()
            val subThinking = StringBuilder()
            var subState: com.androidharness.app.core.ProviderMessageState? = null
            var subReasoningTokens: Int? = null
            var subReasoningSetting: String? = null
            var subThinkingTiming = ThinkingTiming()
            var previewAt = 0L
            suspend fun preview() {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - previewAt >= 160 && text.isNotEmpty()) {
                    previewAt = now
                    emitEvent(AgentEvent.SubagentPreview(parentCallId, text.takeLast(360).toString()))
                }
            }
            val subTools = frozenSubTools
            val liveSystem = frozenSubSystem
            val managedFallback = kotlin.coroutines.coroutineContext[com.androidharness.app.llm.FallbackRun]?.policy()?.enabled == true
            var subKeyId: String? = null
            var subAttemptOptions = subOptions
            val subStallWindow = if (managedFallback) maxOf(host.stallSettingMs(), 600_000) + 10_000 else host.stallSettingMs()
            val subFirstWindow = StreamRetrier.firstOutputWindow(subStallWindow, requestOptions, config)
            val subRecovery = !managedFallback && !StreamRetrier.selfHosted(config) &&
                subStallWindow < StreamRetrier.NO_STALL_LIMIT_MS / 2
            val (subRecoveryFirst, subRecoveryGap) = StreamRetrier.recoveryWindows(
                subStallWindow, subFirstWindow, requestOptions.thinking != ThinkingLevel.OFF, subRecovery)

            // Same transient-failure retry policy as the main loop. Unlike the
            // main loop, thinking output does not block a retry here: the
            // subagent streams no deltas to the UI, so nothing can duplicate.
            // Burst window scoped to the shared head and provider serving the
            // spawn: a configured subagent provider can carry the same
            // model id as the parent on a different endpoint, and
            // merging their windows would inflate both counts. The key
            // is in-memory only; usage rows persist just the count.
            val subagentBurst60s = com.androidharness.app.llm.PromptCachePolicy
                .recordBurst("subagent:" + (if (mainPrefix != null) "mainPrefix" else "legacyShared") +
                    ":" + FrozenSystemCache.sha256(sessionId).take(12) +
                    ":" + subagentHead +
                    ":" + config.id + ":" + config.model)
            val failure = StreamRetrier.run(
                streamFor = {
                    provider.streamChat(config, apiKey, liveSystem, history, subTools, subAttemptOptions)
                },
                onAttemptStart = {
                    text.clear()
                    calls.clear()
                    subThinking.setLength(0)
                    subState = null
                    subReasoningTokens = null
                    subReasoningSetting = null
                    subThinkingTiming = ThinkingTiming()
                },
                hasOutput = { text.isNotEmpty() || calls.isNotEmpty() },
                handleEvent = { event ->
                    subThinkingTiming = subThinkingTiming.observe(event, ThinkingTiming.now())
                    when (event) {
                        is StreamEvent.ProviderChanged -> {
                            config = event.config
                            emitEvent(AgentEvent.ProviderUsed(config.id))
                            step(event.reason)
                        }
                        is StreamEvent.Retrying -> emitEvent(AgentEvent.Retrying(event.attempt, event.delayMs, event.reason))
                        is StreamEvent.KeySelected -> subKeyId = event.keyId
                        is StreamEvent.NetworkPhase -> emitEvent(AgentEvent.NetworkPhase(event.phase, event.host))
                        is StreamEvent.TextDelta -> { text.append(event.text); preview() }
                        is StreamEvent.ThinkingDelta -> subThinking.append(event.text)
                        is StreamEvent.ResponseState -> subState = event.state
                        is StreamEvent.ThinkingConfigured -> subReasoningSetting = event.label
                        is StreamEvent.ToolCallReady -> calls += host.workspaceCall(event.call, workspace)
                        is StreamEvent.ToolCallBatch -> calls += event.calls.map { host.workspaceCall(it, workspace) }
                        is StreamEvent.Batch -> event.events.forEach { nested ->
                            when (nested) {
                                is StreamEvent.TextDelta -> { text.append(nested.text); preview() }
                                is StreamEvent.ThinkingDelta -> subThinking.append(nested.text)
                                is StreamEvent.ToolCallReady -> calls += host.workspaceCall(nested.call, workspace)
                                is StreamEvent.ToolCallBatch -> calls += nested.calls.map { host.workspaceCall(it, workspace) }
                                else -> {}
                            }
                        }
                        is StreamEvent.Usage -> {
                            subReasoningTokens = event.reasoningTokens
                            emitEvent(AgentEvent.Usage(
                                event.inputTokens, event.outputTokens,
                                event.cachedInputTokens, event.cacheWriteTokens,
                                config.model, config.name, cacheReported = event.cacheReported,
                                cachePrices = if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(config.id)) null else com.androidharness.app.llm.ModelsDev.exactCachePrices(config.baseUrl, config.model),
                                parentCallId = parentCallId,
                                providerKey = com.androidharness.app.llm.ModelsDev.providerKeyFor(config.baseUrl),
                                providerId = config.id,
                                diagnostics = cacheDiagnosticsFor(config, subOptions, event.inputTokens,
                                    identityDetail = "subagentRoute=" +
                                        (if (mainPrefix != null) "mainPrefix" else "legacyShared") +
                                        ";subagentIter=" + iteration +
                                        ";subagentHead=" + subagentHead +
                                        ";subagentShard=" + subagentShard +
                                        ";subagentTools=" + subagentToolsHash +
                                        ";subagentBurst60s=" + subagentBurst60s),
                            ))
                        }
                        else -> {}
                    }
                },
                retryReason = { f -> "subagent: ${f.take(160)}" },
                emitEvent = { retry ->
                    subAttemptOptions = if (retry.keyScopedFault) subOptions
                        else if (retry.stall != null || retry.networkKind != NetworkFailureKind.NONE)
                            subOptions.copy(pinnedKeyId = subKeyId, disableKeyFailover = true)
                        else subAttemptOptions
                    emitEvent(retry)
                },
                stallTimeoutMs = subStallWindow,
                firstOutputTimeoutMs = subFirstWindow,
                allowRetries = !managedFallback,
                retryStalls = !StreamRetrier.selfHosted(config),
                allowStallRecovery = subRecovery,
                recoveryFirstOutputMs = subRecoveryFirst,
                recoveryGapMs = subRecoveryGap,
                partialCounts = { Triple(text.length, subThinking.length, calls.size) },
                onNetworkPhase = { phase -> host.activitySink()?.invoke(sessionId, AgentEvent.NetworkPhase(phase.phase, phase.host)) },
                onFailure = { message, kind -> host.activitySink()?.invoke(sessionId, AgentEvent.RequestFailed(message, kind)) },
            )

            if (text.isBlank() && calls.isEmpty()) {
                // One continuation nudge mirrors the main loop: reasoning models
                // sometimes stop after thinking without emitting their answer.
                if (failure == null && (subThinking.isNotBlank() || (subReasoningTokens ?: 0) > 0) && !nudged) {
                    nudged = true
                    history += ChatMessage(role = Role.USER, text = host.answerNudge)
                    continue
                }
                // Reasoning models can burn the whole budget on thinking and
                // stream zero answer tokens. say so instead of "no output".
                val detail = when {
                    failure != null -> failure!!
                    subThinking.isNotBlank() || (subReasoningTokens ?: 0) > 0 ->
                        "reasoning streamed but no answer was produced (token budget exhausted by thinking)"
                    else -> "no output"
                }
                return ToolResult(
                    false,
                    "Subagent failed: $detail. Do the research yourself with read-only tools.",
                )
            }

            // Self-correct guessed names against the frozen attached set
            // only; never widen subagent access or mutate frozen schemas.
            val frozenNames = frozenSubTools.map { it.name }.toSet()
            for (i in calls.indices) {
                if (registry.get(calls[i].name) == null) {
                    com.androidharness.app.tools.ToolNameAliases.resolve(calls[i].name, frozenNames)
                        ?.let { calls[i] = calls[i].copy(name = it) }
                }
            }
            val assistant = ChatMessage(
                role = Role.ASSISTANT, text = text.toString(), toolCalls = calls.toList(), thinking = subThinking.toString(),
                thinkingMs = subThinkingTiming.durationMs(ThinkingTiming.now()),
                generation = com.androidharness.app.core.GenerationMetadata(reasoningTokens = subReasoningTokens, reasoningSetting = subReasoningSetting),
            ).let { it.copy(generation = it.generation.copy(state = subState?.boundTo(it))) }
            history += assistant
            emitEvent(AgentEvent.SubagentMessageCommitted(parentCallId, assistant.copy(toolCallId = parentCallId)))

            if (calls.isEmpty()) {
                // No more tool calls: this is the subagent's final answer.
                if (text.isNotBlank()) step("Writing answer")
                return if (text.isBlank()) {
                    ToolResult(
                        false,
                        if (subThinking.isNotBlank()) "Subagent produced reasoning but no answer."
                        else "Subagent produced no answer.",
                    )
                } else {
                    ToolResult(true, withLoopBreakerNotes(text.toString(), loopBreakerNotes))
                }
            }

            // Answer-only defied: end only this subagent, notify the
            // parent, and let its run continue.
            if (subLoopStage == LoopGuardStage.ANSWER_ONLY) {
                step("Loop guard stopped subagent: tool calls continued after answer-only; parent run continues")
                return subagentLoopStopResult(
                    "Tool calls continued after the answer-only instruction.", loopBreakerNotes)
            }
            val roundResults = LinkedHashMap<String, ToolResult>()

            // Verify the allowed tool set even when a provider invents a call.
            // On the reused main prefix every schema is attached, so this
            // gate is the only thing between a read-only subagent and a
            // mutating tool, and between any subagent and task, ask_user,
            // remember, todo_write and the subagent control tools.
            for (call in calls) {
                step(describeToolCall(call))
                val tool = registry.get(call.name)
                val refusal = when {
                    tool == null -> com.androidharness.app.tools.ToolNameAliases.unknownMessage(
                        call.name,
                        frozenSubTools.map { it.name }.filter { name ->
                            registry.get(name)?.let { candidate ->
                                WorkspaceToolRouting.available(candidate, ctx) &&
                                    SubagentPrefix.refusal(name, candidate.isReadOnly, actionTools, caveman.storageAccessCards) == null
                            } == true
                        }.toSet())
                    !WorkspaceToolRouting.available(tool, ctx) ->
                        "${call.name} is not available to subagents."
                    else -> SubagentPrefix.refusal(
                        call.name,
                        tool.isReadOnlyCall(runCatching {
                            host.json.parseToJsonElement(call.argumentsJson).jsonObject
                        }.getOrElse { kotlinx.serialization.json.JsonObject(emptyMap()) }),
                        actionTools, caveman.storageAccessCards)
                }
                // Refusals cross the same deterministic breaker as
                // real executions: third identical refusal blocked.
                val refusalSignature = ReadOnlyToolCallPolicy.signature(call)
                val result = if (refusal != null) {
                    val blocked = subDeterministicFailures.blockedAttempt(refusalSignature)
                    if (blocked != null) {
                        DeterministicToolFailureLoop.blockedResult(call.name, blocked)
                    } else {
                        ToolResult(false, refusal).also {
                            subDeterministicFailures.record(refusalSignature, it)
                        }
                    }
                } else {
                    // No second "[took ...]" suffix here: the guard's
                    // permission path already appends one to executed
                    // results, so subagent history carried two volatile
                    // elapsed lines per result (and blocked/deduped
                    // refusals got one the main loop never adds).
                    // Tools run under the subagent's own routing identity,
                    // not the parent's: anything downstream that reads the
                    // options (catalog lookup today, a nested spawn if the
                    // gate ever loosens) must not inherit the main class
                    // and unsharded session key.
                    host.executeWithFailureGuard(
                        call, subDeterministicFailures, subToolCallCache, permissionMode, sessionAllowedTools, workspace, sessionId, turnId,
                        if (actionTools) AgentMode.ACT else AgentMode.PLAN, subOptions, config, apiKey, registry, null,
                        { event -> if (event !is AgentEvent.ToolMessageCommitted) emitEvent(event) },
                        "$sessionId:sub:$parentCallId",
                    )
                }
                val toolMessage = ChatMessage(
                    role = Role.TOOL,
                    text = result.output,
                    toolCallId = call.id,
                    toolName = call.name,
                    isError = !result.ok,
                    images = listOfNotNull(result.image), artifact = result.artifact,
                    generation = com.androidharness.app.core.GenerationMetadata(execution = result.execution, research = result.research, settings = result.settings, chatHistory = result.chatHistory, storageAccess = result.storageAccess),
                )
                history += host.withImagesResolved(toolMessage)
                emitEvent(AgentEvent.SubagentMessageCommitted(parentCallId, toolMessage))
                roundResults[call.id] = result
                if (isLoopBreakerResult(result) && loopBreakerNotified.add(call.name)) {
                    // Notify the parent now (step feed) and again in the
                    // final task result; the subagent itself continues.
                    val note = loopBreakerParentNote(call.name)
                    loopBreakerNotes += note
                    step(note)
                } else if (!result.ok) step("${call.name} failed. adjusting")
            }

            // Main-loop parity: judge the completed round. STEER and
            // ANSWER_ONLY append guidance to the subagent's own history
            // and notify the parent; STOP returns a failed task result
            // so the parent run continues with the evidence.
            val readOnlyNames = calls.mapNotNull { call ->
                registry.get(call.name)?.takeIf { it.isReadOnly }?.name
            }.toSet()
            val verdict = subLoopGuard.observeRound(
                text.toString(), subThinking.toString(), calls, roundResults, readOnlyNames)
            if (verdict.stage != LoopGuardStage.NONE) {
                subLoopStage = verdict.stage
                step("Loop guard " + verdict.stage.name.lowercase().replace('_', ' ') +
                    " in subagent; parent notified, parent run continues")
                if (verdict.stage == LoopGuardStage.STOP) {
                    return subagentLoopStopResult(verdict.note, loopBreakerNotes)
                }
                history += ChatMessage(role = Role.USER, text = verdict.note +
                    if (verdict.stage == LoopGuardStage.ANSWER_ONLY)
                        " No more tool calls: give the substantive final answer now " +
                            "from evidence already gathered, and name any blocker plainly."
                    else "")
            } else if (subLoopStage == LoopGuardStage.STEER) {
                subLoopStage = LoopGuardStage.NONE
            }
        }
    }
}
