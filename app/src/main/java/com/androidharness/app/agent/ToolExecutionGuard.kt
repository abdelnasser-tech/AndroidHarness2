package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Diff
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.data.CapabilityMode
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.tools.FuzzyEdit
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolError
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.ToolRetryability
import com.androidharness.app.tools.WorkspaceToolRouting
import com.androidharness.app.workspace.ChatWorkspaceFs
import com.androidharness.app.workspace.WorkspaceFs
import com.androidharness.app.workspace.workspacePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Every tool result crosses this before it can reach the model, the chat DB
 * or the screen. Single canonical copy: the guard's execution paths and the
 * engine's environment-repair re-run both redact through here.
 */
internal fun ToolResult.redacted(): ToolResult =
    copy(output = com.androidharness.app.tools.SecretRedactor.redact(output))

/**
 * Tool execution guard cluster extracted verbatim from AgentEngine
 * (god-object slice): the deterministic-failure / read-dedupe / skill-load
 * guard and the permission wrapper (plugin hooks, recovery ledger, result
 * redaction/clamp/spill, network guidance, commit event) and the
 * approval/execution core itself ([performWithPermission]: exact grants,
 * read-only per-call approval, hook ask/allow, checkpoints, subagentRuns,
 * ask_user/task handling). Engine dependencies arrive through
 * [PerformHost] providers read at call time, so approval, failure-loop,
 * steering-reset, and key-scoped retry semantics — and every prompt,
 * schema, tool result, and event byte — are identical to the in-engine
 * code.
 */
internal object ToolExecutionGuard {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Guard refusal with its typed error attached. Output bytes are the
     * producer text verbatim (history/cache unchanged); the internal
     * code/retryable/nextAction are what let anti-thrash arm on these
     * refusals instead of only on text shapes it recognizes. Custom
     * codes are used where the bare text carried no recovery hint, so
     * withRecoveryHint appends nothing new to the first failure.
     */
    private fun structuredFailure(
        output: String,
        code: String,
        nextAction: String,
        retryable: ToolRetryability = ToolRetryability.AFTER_CHANGE,
    ): ToolResult = ToolResult(false, output, error = ToolError(code, retryable, nextAction))

    suspend fun executeWithFailureGuard(
        call: ToolCallData,
        deterministicFailures: DeterministicToolFailureLoop,
        toolCallCache: TurnToolCallCache,
        mode: PermissionMode,
        workspace: WorkspaceFs,
        sessionId: String,
        registry: ToolRegistry,
        emitEvent: suspend (AgentEvent) -> Unit,
        skillScope: String,
        sessionSkillLoads: java.util.concurrent.ConcurrentHashMap<String, String>,
        activitySink: () -> ((String, AgentEvent) -> Unit)?,
        execute: suspend () -> ToolResult,
    ): ToolResult {

        val signature = ReadOnlyToolCallPolicy.signature(call)
        suspend fun emitResult(result: ToolResult) {
            emitEvent(AgentEvent.ToolMessageCommitted(ChatMessage(role = Role.TOOL, text = result.output,
                toolCallId = call.id, toolName = call.name, isError = !result.ok)))
        }
        val preTool = registry.get(call.name)
        val preArgs = runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }
            .getOrElse { kotlinx.serialization.json.JsonObject(emptyMap()) }
        val readOnlyRecovery = preTool?.isReadOnly == true ||
            preTool?.isReadOnlyCall(preArgs) == true ||
            ReadOnlyToolCallPolicy.eligible(call, preTool?.isReadOnly)
        deterministicFailures.blockedAttempt(signature, allowReadOnlyRecovery = readOnlyRecovery)?.let { previous ->
            val blocked = DeterministicToolFailureLoop.blockedResult(call.name, previous)
            activitySink()?.invoke(sessionId, AgentEvent.ToolLoopState(
                call.name, previous.count,
                if (previous.blockedAttempts >= 2)
                    "loop breaker ignored ${previous.blockedAttempts} times: escalating"
                else if (previous.classScope) "blocked repeated structured failure class"
                else "blocked identical deterministic failure", previous.errorClass,
                suggestedFix = previous.hint, blocked = true))
            emitResult(blocked)
            // Charge ignored breakers to run budget after answering,
            // so no orphan tool call is left in history.
            kotlin.coroutines.coroutineContext[TaskBudget]?.noteLoopBreakerIgnored()
            return blocked
        }
        val tool = registry.get(call.name)
        val eligible = ReadOnlyToolCallPolicy.eligible(call, tool?.isReadOnly)

        // A skill loads once per session scope. The fingerprint covers the
        // winning file stamp and content, so an edited skill reloads.
        var skillKey: String? = null
        var skillFingerprint: String? = null
        if (call.name == "skill_view" && tool != null) {
            val args = runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
            if (args != null) {
                val runConfig = kotlin.coroutines.coroutineContext[com.androidharness.app.config.ConfigRunContext]
                val ctx = ToolContext(workspace, mode == PermissionMode.FULL_ACCESS, sessionId,
                    configuration = runConfig?.config, skills = runConfig?.skills)
                skillFingerprint = runCatching {
                    when (tool) {
                        is com.androidharness.app.tools.SkillViewTool -> tool.fingerprint(args, ctx)
                        is com.androidharness.app.tools.ChatAgentSkillTool -> tool.fingerprint(args)
                        else -> null
                    }
                }.getOrNull()
                if (skillFingerprint != null) {
                    skillKey = "$skillScope|${workspace.displayPath}|$signature"
                    if (sessionSkillLoads[skillKey] == skillFingerprint) {
                        val note = ToolResult(true,
                            "Deduped: this skill was already loaded in this session and its file is unchanged, " +
                                "so it was not loaded again. Use the earlier skill instructions in context. " +
                                "Load a different file_path if you need a supporting file.")
                        emitResult(note)
                        return note
                    }
                }
            }
        }

        suspend fun executeOnce(): ToolResult {
            val result = execute()
            val loopState = deterministicFailures.record(signature, result)
            if (loopState != null) {
                activitySink()?.invoke(sessionId, AgentEvent.ToolLoopState(
                    call.name, loopState.count,
                    if (loopState.armed) "armed: next identical deterministic failure blocked"
                    else "tracking repeated deterministic failure",
                    loopState.errorClass, suggestedFix = loopState.hint))
            } else if (result.ok) {
                deterministicFailures.clear(signature)
            }
            // Recovery guidance was appended in performWithPermission
            // before the ToolMessageCommitted persistence emit, so the
            // working copy sent this turn and the DB bytes reloaded next
            // turn are identical. Appending it only here mutated sent
            // history on reload (965 -> 726 chars, 28,953 uncached).
            val guided = result
            if (result.ok && skillKey != null && skillFingerprint != null) {
                sessionSkillLoads[skillKey] = skillFingerprint
            }
            if (!eligible && tool != null && !tool.isReadOnlyCall(
                    runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }
                        .getOrElse { kotlinx.serialization.json.JsonObject(emptyMap()) })) {
                // State may have changed; earlier reads and deterministic
                // failure counts are stale, so a retry is legitimate again.
                toolCallCache.invalidate()
                // Only a successful change can fix a deterministic
                // failure, and only one it plausibly touches: a failed
                // or unrelated mutation must not reset the breaker.
                if (result.ok) deterministicFailures.noteStateChange(
                    call.name + " " + call.argumentsJson)
                if (call.name == "skill_manage") {
                    sessionSkillLoads.keys.removeIf { it.startsWith("$skillScope|") }
                }
            }
            return guided
        }

        if (!eligible) return executeOnce()

        while (true) {
            when (val decision = toolCallCache.begin(signature, ReadOnlyToolCallPolicy.validityMs(call))) {
                is TurnToolCallCache.Decision.Cached -> {
                    val note = ToolResult(true, TurnToolCallCache.repeatNote(call.name, decision.count))
                    emitResult(note)
                    return note
                }
                is TurnToolCallCache.Decision.Wait -> {
                    val first = try { decision.claim.await() } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { null }
                    if (first?.ok == true) {
                        val note = ToolResult(true, TurnToolCallCache.repeatNote(call.name, decision.count))
                        emitResult(note)
                        return note
                    }
                    // First attempt failed; loop to claim or join the next one.
                }
                is TurnToolCallCache.Decision.Execute -> {
                    return try {
                        val result = executeOnce()
                        toolCallCache.finish(signature, decision.claim, result)
                        result
                    } catch (e: Throwable) {
                        toolCallCache.abandon(signature, decision.claim, e)
                        throw e
                    }
                }
            }
        }
    }

    /**
     * Executes one tool call with the current permission gating. [emitEvent]
     * is injected rather than taken from a FlowCollector receiver so parallel
     * subagents can share a serialized emitter. [perform] is AgentEngine's
     * approval + execution core; it receives the possibly hook-rewritten
     * call plus the hook ask/allow decision.
     */
    suspend fun executeWithPermission(
        call: ToolCallData,
        workspace: WorkspaceFs,
        registry: ToolRegistry,
        emitEvent: suspend (AgentEvent) -> Unit,
        capability: CapabilityMode = CapabilityMode.FULL,
        agentMode: AgentMode = AgentMode.ACT,
        perform: suspend (ToolCallData, String?, Boolean) -> ToolResult,
    ): ToolResult {

        kotlin.coroutines.coroutineContext[TaskBudget]?.check()
        val runConfig = kotlin.coroutines.coroutineContext[com.androidharness.app.config.ConfigRunContext]
        val hooked = runConfig?.hooks != null && runConfig.config.plugins.isNotEmpty()
        fun hookEvent(target: ToolCallData, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) = kotlinx.serialization.json.buildJsonObject {
            put("tool", target.name); put("call_id", target.id); put("arguments", runConfig?.redact(target.argumentsJson) ?: target.argumentsJson); extra()
        }
        // Capability/plan pre-check before plugin hooks (plugin shell code)
        // and before recovery-ledger replay (a cached mutation success must
        // never report a write in ReadOnly/Plan). Authoritative re-check on
        // hook-rewritten args happens in performWithPermission.
        val capabilityRefusal = registry.get(call.name)?.let { tool ->
            val args = runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }
                .getOrElse { kotlinx.serialization.json.JsonObject(emptyMap()) }
            CapabilityGate.refusal(capability, agentMode, tool, args)
        }
        val before = if (hooked && capabilityRefusal == null) runConfig!!.fire(com.androidharness.app.config.HookEvents.TOOL_BEFORE, hookEvent(call)) else null
        before?.messages?.forEach { emitEvent(AgentEvent.Notice(it)) }
        before?.instructions?.takeIf(String::isNotBlank)?.let { runConfig?.pendingInstructions?.add(it) }
        // A PreToolUse hook may rewrite the arguments; the rewritten call is what runs and what later hooks see.
        val call = before?.updatedInput?.let { call.copy(argumentsJson = it.toString()) } ?: call
        val ledger = kotlin.coroutines.coroutineContext[RecoveryLedger]
        val cached = if (registry.get(call.name)?.isReadOnly == false) ledger?.result(call) else null
        val rawResult = (if (capabilityRefusal != null) structuredFailure(capabilityRefusal.text, capabilityRefusal.code, capabilityRefusal.nextAction) else if (before?.denied != null) structuredFailure("Plugin hook blocked ${call.name}: ${before.denied}", "plugin_hook_blocked", "change the arguments or use a different tool") else cached ?: perform(call, before?.ask, before?.allow == true)).let { result -> result.copy(output = runConfig?.redact(result.output) ?: result.output) }.let { result ->
            // Leading with the tool name keeps this out of the unchanged-retry cache.
            val hint = if (result.ok) null else registry.get(call.name)?.let { emptyArgumentsHint(call.name, call.argumentsJson, it.parametersSchema) }
            if (hint == null) result else result.copy(output = "$hint\n${result.output}")
        }.let { result ->
            // Fresh-result cap with lossless workspace spill, applied
            // once before commit so DB and working bytes stay identical
            // and the cached prefix never rewrites. Full text stays
            // retrievable at the path named in the notice; a failed
            // spill keeps the full output. Spill runs BEFORE the
            // storage clamp: clamping first cut the text at the
            // storage cap and the spill file then held the clamped
            // bytes while the notice claimed the full output was
            // saved (shell stdout+stderr JSON-escaped can pass the
            // storage cap even though each stream is capped lower).
            if (result.image != null) result else result.copy(
                output = com.androidharness.app.tools.ToolOutputSpill.cap(call.name, result.output) { full ->
                    val path = com.androidharness.app.tools.ToolOutputSpill.spillPath(call.id, full)
                    com.androidharness.app.tools.ToolOutputSpill
                        .writeAtomically(workspace::resolve, path, full)
                },
            )
        }.let { result ->
            // Clamp before persistence and before the working copy is
            // built from it, so both carry identical bytes next turn.
            // After the spill cap this only bites exempt/unspillable
            // results; a spilled result is already far below the cap.
            result.copy(output = com.androidharness.app.data.clampForStorage(result.output))
        }
        val resultWithNetworkGuidance = run {
            val metadata = RunActivity.toolMetadata(call, System.currentTimeMillis())
            if (metadata.networkChanging && "Network-change safety:" !in rawResult.output) {
                rawResult.copy(output = rawResult.output + "\n\nNetwork-change safety: snapshot rules before changing them, " +
                    "use a timed automatic rollback, and verify AH2 model endpoint DNS/TCP, YouTube DNS/TCP, and the " +
                    "user-critical allowlist before committing. Distinguish intentional block, DNS failure, TCP drop, " +
                    "TLS failure, and possible site down. Never leave device-wide DNS/TCP broken.")
            } else rawResult
        }
        // Recovery hint before commit, then clamp: persisted bytes,
        // working-copy bytes, and sent bytes are one and the same.
        val guided = withRecoveryHint(resultWithNetworkGuidance)
        val result = guided.copy(
            output = com.androidharness.app.data.clampForStorage(guided.output))
        if (hooked && before?.denied == null) {
            val after = runConfig!!.fire(if (result.ok) com.androidharness.app.config.HookEvents.TOOL_AFTER else com.androidharness.app.config.HookEvents.TOOL_FAILED,
                hookEvent(call) { put("ok", result.ok); put("output", result.output) })
            after.messages.forEach { emitEvent(AgentEvent.Notice(it)) }
            after.instructions.takeIf(String::isNotBlank)?.let { runConfig.pendingInstructions.add(it) }
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            emitEvent(AgentEvent.ToolMessageCommitted(ChatMessage(
                role = Role.TOOL, text = result.output, toolCallId = call.id,
                toolName = call.name, isError = !result.ok, images = listOfNotNull(result.image), artifact = result.artifact,
                    generation = com.androidharness.app.core.GenerationMetadata(execution = result.execution, research = result.research, settings = result.settings, chatHistory = result.chatHistory, storageAccess = result.storageAccess),
            )))
        }
        return result
    }

    /**
     * AgentEngine dependencies for [performWithPermission]. Every member is
     * the engine's own value or a provider read at call time, so approval
     * and containment semantics are identical to the in-engine code.
     */
    internal class PerformHost(
        val cavemanSettings: suspend () -> com.androidharness.app.data.AppSettings,
        val configuredSubagent: suspend () -> SubagentConnection?,
        val prepareGitHub: suspend () -> Unit,
        val deviceAccess: com.androidharness.app.data.env.DeviceAccessManager?,
        val linuxEnv: com.androidharness.app.data.env.LinuxEnvironmentManager,
        val checkpointer: com.androidharness.app.data.CheckpointStore,
        val activitySink: () -> ((String, AgentEvent) -> Unit)?,
        val askUserDumpRejections: java.util.concurrent.ConcurrentHashMap<String, Int>,
        val subagentsOffMessage: String,
        val runSubagent: suspend (
            prompt: String, title: String?, parentCallId: String, config: ProviderConfig,
            apiKey: String, workspace: WorkspaceFs, requestOptions: RequestOptions,
            emitEvent: suspend (AgentEvent) -> Unit, registry: ToolRegistry,
            permissionMode: PermissionMode, sessionAllowedTools: MutableSet<String>,
            sessionId: String, turnId: String, actionTools: Boolean,
        ) -> ToolResult,
    )

    suspend fun performWithPermission(
        host: PerformHost,
        call: ToolCallData,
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
        subagentRuns: SubagentRuns? = null,
        /** A PreToolUse hook asked for the user's approval, with its reason. */
        hookAsk: String? = null,
        /** A PreToolUse hook approved the call, so the usual approval prompt is skipped. */
        hookAllow: Boolean = false,
        capability: CapabilityMode = CapabilityMode.FULL,
    ): ToolResult {
        val tool = registry.get(call.name)
            ?: return structuredFailure(
                com.androidharness.app.tools.ToolNameAliases.unknownMessage(call.name, registry.names()),
                com.androidharness.app.tools.ToolErrorCodes.UNKNOWN_TOOL,
                "pick the exact name from the available tools, or call tool_search")
        val runConfig = kotlin.coroutines.coroutineContext[com.androidharness.app.config.ConfigRunContext]
        val hooked = runConfig?.hooks != null && runConfig.config.plugins.isNotEmpty()
        if (runConfig?.denies(tool) == true) return structuredFailure("${call.name} is disabled by this Code agent's tool rules.", "tool_disabled", "use an enabled tool")
        val configPermission = runConfig?.config?.let { com.androidharness.app.config.ConfigToolPolicy.permission(it, tool, mode) } ?: "allow"
        if (configPermission == "deny") return structuredFailure("${call.name} is denied by project configuration.", "tool_denied_config", "use a tool the project configuration allows")
        val checkpointWorkspace = workspace
        val parsedArgs = try { json.parseToJsonElement(call.argumentsJson).jsonObject }
        catch (e: Exception) { return structuredFailure("Invalid tool arguments: ${e.message}", com.androidharness.app.tools.ToolErrorCodes.INVALID_ARGUMENTS, "fix the argument values to match the tool schema") }
        val route = try { WorkspaceToolRouting.route(tool, parsedArgs, workspace, ToolContext(workspace, mode == PermissionMode.FULL_ACCESS && workspace !is ChatWorkspaceFs, sessionId))
            .also { WorkspaceToolRouting.requireStorage(tool, parsedArgs, it) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { return structuredFailure(e.message ?: "Workspace access was denied.", "workspace_access", "verify the workspace and path, or use an allowed route") }
        val workspace = route.workspace
        val sandboxOff = mode == PermissionMode.FULL_ACCESS && capability == CapabilityMode.FULL && checkpointWorkspace !is ChatWorkspaceFs
        val toolContext = ToolContext(workspace, sandboxOff, sessionId,
            onPackageProgress = { emitEvent(AgentEvent.PackageProgress(call.id, it)) },
            onToolProgress = { info ->
                host.activitySink()?.invoke(sessionId, AgentEvent.ToolProgress(call.id, info))
            },
            configuration = runConfig?.config,
            skills = runConfig?.skills,
            imageInputAllowed = requestOptions.modelCatalogs[config.id]?.firstOrNull { it.id == config.model }?.imageInput
                ?: com.androidharness.app.llm.visionCapable(config.model))

        // Capability + plan execution gate: schemas stay frozen/attached;
        // writes are blocked here, at execution, with an append-only result.
        CapabilityGate.refusal(capability, agentMode, tool, parsedArgs)?.let {
            return structuredFailure(it.text, it.code, it.nextAction)
        }

        // task spawns a nested read-only agent; handled here, never executed.
        if (call.name == "task") {
            // The schema already hides the tool; this covers a call that was in flight when the switch turned off.
            if (!host.cavemanSettings().subagentsEnabled) return structuredFailure(host.subagentsOffMessage, "subagent_disabled", "do the work directly or ask the user to enable subagents")
            val args = runCatching {
                json.parseToJsonElement(call.argumentsJson).jsonObject
            }.getOrNull()
            val prompt = args?.get("prompt")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return structuredFailure("task requires a prompt.", "missing_prompt", "resend task with a prompt")
            val title = (args["name"] ?: args["title"])?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.take(40)
            val background = args["background"]?.jsonPrimitive?.booleanOrNull == true
            if (background && (subagentRuns == null || !host.cavemanSettings().backgroundSubagents)) {
                return structuredFailure("Background delegation is disabled. The user can enable Allow background delegation in Sub-Agent settings. Use a foreground task instead.", "background_delegation_disabled", "use a foreground task instead")
            }
            val childContext = try { args["agent"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let { runConfig?.child(it) } ?: runConfig }
                catch (e: IllegalArgumentException) { return structuredFailure(e.message ?: "Unknown agent.", "unknown_agent", "pick a configured agent or omit the agent argument") }
            val requestedModel = args["model"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            // A plugin agent's own model (sonnet, opus, a model id) is used when it resolves here; otherwise the usual subagent model runs it.
            val agentModel = childContext?.config?.agents?.get(childContext.agent)?.model?.takeIf { it.isNotBlank() && it != "inherit" }
            val connection = try {
                if (requestedModel == null && agentModel != null && resolveSubagentModel != null)
                    runCatching { SubagentConfiguration.forTask(config, apiKey, agentModel, host.configuredSubagent, resolveSubagentModel) }
                        .getOrElse { e -> if (e is CancellationException) throw e; SubagentConfiguration.forTask(config, apiKey, null, host.configuredSubagent, resolveSubagentModel) }
                else SubagentConfiguration.forTask(config, apiKey, requestedModel, host.configuredSubagent, resolveSubagentModel)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return structuredFailure(e.message ?: "Could not configure the subagent model.", "subagent_config_error", "check the subagent model configuration or do the work directly")
            }
            val agentType = childContext?.agent ?: "default"
            val execute: suspend (suspend (AgentEvent) -> Unit) -> ToolResult = { events ->
                withContext(childContext ?: kotlin.coroutines.EmptyCoroutineContext) {
                    val hookEvent = kotlinx.serialization.json.buildJsonObject { put("agent_id", call.id); put("agent_type", agentType); put("prompt", prompt) }
                    val start = if (hooked) childContext!!.fire(com.androidharness.app.config.HookEvents.SUBAGENT_START, hookEvent) else null
                    start?.messages?.forEach { events(AgentEvent.Notice(it)) }
                    val fullPrompt = start?.instructions?.takeIf(String::isNotBlank)?.let { "$prompt\n\n$it" } ?: prompt
                    val outcome = host.runSubagent(fullPrompt, title, call.id, connection.config, connection.apiKey, workspace, requestOptions, events,
                        registry, mode, sessionAllowedTools, sessionId, turnId,
                        !background && agentMode == AgentMode.ACT && capability != CapabilityMode.READ_ONLY && host.cavemanSettings().subagentFullAccess)
                    if (!hooked) outcome else {
                        val stop = childContext!!.fire(com.androidharness.app.config.HookEvents.SUBAGENT_STOP, hookEvent)
                        stop.messages.forEach { events(AgentEvent.Notice(it)) }
                        val feedback = listOfNotNull(stop.keepGoing, stop.instructions.takeIf(String::isNotBlank)).joinToString("\n")
                        if (feedback.isBlank()) outcome else outcome.copy(output = outcome.output + "\n\nPlugin hook feedback on this subagent:\n" + feedback)
                    }
                }
            }
            val runs = subagentRuns ?: return execute(emitEvent)
            val run = SubagentRun(sessionId, turnId, call, title ?: "Subagent", prompt,
                connection.config.model, connection.config.id, background,
                workspacePaths = workspace.workspacePaths())
            if (background) {
                runs.background(run, kotlin.coroutines.coroutineContext, execute)
                return ToolResult(true, "Started ${run.name} in the background. task_id=${run.id}. " +
                    "Continue independent work or the conversation. Use subagent_status to check activity, " +
                    "subagent_wait when you need its result, or subagent_stop to cancel it. Background tasks are read-only.")
            }
            return runs.foreground(run, emitEvent, execute)
        }

        // ask_user is handled by the UI, never executed here.
        if (call.name == "ask_user") {
            val args = runCatching {
                json.parseToJsonElement(call.argumentsJson).jsonObject
            }.getOrNull()
            val rawQuestion = args?.let { a ->
                a["question"]?.jsonPrimitive?.contentOrNull
                    ?: a["text"]?.jsonPrimitive?.contentOrNull
                    ?: a["query"]?.jsonPrimitive?.contentOrNull
            }?.takeIf { it.isNotBlank() }
                ?: return structuredFailure("ask_user requires a question.", "missing_question", "resend ask_user with a question")

            if (agentMode == AgentMode.PLAN) {
                val qLower = rawQuestion.lowercase()
                if (qLower.contains("proceed") ||
                    qLower.contains("execute") ||
                    qLower.contains("implement") ||
                    qLower.contains("build this") ||
                    qLower.contains("apply these") ||
                    qLower.contains("start working") ||
                    qLower.contains("ready to start") ||
                    qLower.contains("approve") ||
                    qLower.contains("should i start") ||
                    qLower.contains("shall i begin") ||
                    qLower.contains("want me to build")
                ) {
                    return structuredFailure(
                        "Plan mode is active: do not ask the user for approval to execute. " +
                            "The app UI automatically displays native 'Approve & execute' buttons to the user when your turn ends. " +
                            "Present your complete plan in your final text response and STOP without calling tools.",
                        "plan_mode", "present the plan and stop without calling tools")
                }
            }
            val multiSelectFlag = (args["multi_select"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.contentOrNull == "true"
            var richOptions = AskUserOptions.parseRich(args["options"])
            var options = richOptions.map { it.label }
            var questionText = rawQuestion
            var multiSelect = multiSelectFlag
            if (options.isEmpty()) {
                // Models often bake the choices into the question as a markdown
                // bullet list and leave `options` empty, pull them out so the
                // user gets tappable rows instead of a wall of text.
                val (cleanQuestion, extracted) = EstimateHelpers.extractOptionsFromQuestion(rawQuestion)
                if (extracted.isNotEmpty()) {
                    questionText = cleanQuestion
                    options = extracted
                    richOptions = extracted.map { AskUserOption(it) }
                    if (!multiSelect &&
                        Regex(
                            "all that apply|multiple (answers|choices|select)|select (all|every)",
                            RegexOption.IGNORE_CASE,
                        ).containsMatchIn(rawQuestion)
                    ) multiSelect = true
                }
            }
            // Minimal report-dump check only (see AskUserOptions);
            // vanilla behavior otherwise. Synthetic BoundedChoiceGuard
            // cards go through the same check: exempting them let a
            // report checklist with a choose cue card as a synthetic
            // ask_user, skipping the check entirely (Gemini line
            // review, 4.1-79). Genuine synthetic choices ask something
            // and pass unchanged.
            run {
                val dumpKey = "$sessionId/$turnId"
                val rejection = askUserReportDumpRejection(
                    questionText, richOptions, host.askUserDumpRejections[dumpKey] ?: 0)
                if (rejection != null) {
                    if (host.askUserDumpRejections.size > 64) host.askUserDumpRejections.clear()
                    host.askUserDumpRejections[dumpKey] =
                        (host.askUserDumpRejections[dumpKey] ?: 0) + 1
                    return structuredFailure(rejection, "ask_user_rejected", "ask a genuine bounded question or continue without asking")
                }
                host.askUserDumpRejections.remove(dumpKey)
            }
            val shownRich = richOptions.take(8)
            val shown = shownRich.map { it.label }
            val namedRecommended = AskUserOptions.parseRecommended(args) +
                shownRich.mapIndexedNotNull { index, option ->
                    if (option.recommended) (index + 1).toString() else null
                }
            val choices = QuestionAutoContinue.resolve(shown, namedRecommended, multiSelect)
            val request = QuestionRequest(
                call.id,
                questionText,
                choices.labels,
                multiSelect = multiSelect,
                recommended = choices.recommended,
                descriptions = shownRich.map { it.description },
            )
            emitEvent(AgentEvent.QuestionNeeded(request))
            val rawAnswer = request.response.await()
            val answer = rawAnswer.split("; ").joinToString("; ") { part ->
                val index = choices.labels.indexOf(part.trim())
                val description = shownRich.getOrNull(index)?.description
                if (index >= 0 && !description.isNullOrBlank()) "$part - $description" else part
            }
            return ToolResult(true, if (request.autoAnswered) QuestionAutoContinue.toolResult(answer) else QuestionAutoContinue.answeredToolResult(answer))
        }

        val command = if (com.androidharness.app.tools.ShellPolicy.isShellTool(call.name)) {
            com.androidharness.app.tools.ShellPolicy.commandOf(call.argumentsJson)
        } else null
        val root = workspace.shellRoot
        // Full access skips the shell denylist entirely, that is the point of the mode.
        if (mode != PermissionMode.FULL_ACCESS || capability != CapabilityMode.FULL) {
            com.androidharness.app.tools.ShellPolicy.denyReason(command.orEmpty(), root, root, runConfig?.skills?.folders().orEmpty())?.let { reason ->
                if (com.androidharness.app.tools.ShellPolicy.isShellTool(call.name)) {
                    return structuredFailure(reason, "shell_denied", "change the command to an allowed form or use a file tool")
                }
            }
        }
        val shellAccessArg = runCatching { parsedArgs["access"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        val shellCwdArg = runCatching { parsedArgs["cwd"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        val baseGrantKey = tool.grantKeyFor(parsedArgs)
            ?: if (com.androidharness.app.tools.ExactArgumentGrants.requiresExactArguments(call.name)) {
                // Mutating tools: "Always" binds these exact arguments,
                // never the tool name alone.
                com.androidharness.app.tools.ExactArgumentGrants.grantKey(call.name, parsedArgs)
            } else {
                com.androidharness.app.tools.ShellPolicy.grantKey(call.name, command, shellAccessArg, shellCwdArg)
            }
        val grantKey = route.binding?.let { "workspace:${it.id}:$baseGrantKey" } ?: baseGrantKey
        val isSdkInstall = call.name == com.androidharness.app.tools.AndroidSdkInstallTool.NAME
        val isPkgInstall = call.name == "pkg_install" || isSdkInstall
        // Claude Code's PermissionRequest hook can answer an approval prompt; Notification hooks hear that one is shown.
        suspend fun askUser(request: ApprovalRequest): Boolean {
            if (hooked) {
                val event = kotlinx.serialization.json.buildJsonObject {
                    put("tool", call.name); put("call_id", call.id); put("arguments", runConfig!!.redact(call.argumentsJson))
                }
                val decision = runConfig!!.fire(com.androidharness.app.config.HookEvents.PERMISSION, event)
                decision.messages.forEach { emitEvent(AgentEvent.Notice(it)) }
                if (decision.denied != null) return false
                if (decision.allow) return true
                runConfig.fire(com.androidharness.app.config.HookEvents.NOTIFICATION, kotlinx.serialization.json.buildJsonObject {
                    put("message", "AndroidHarness needs your permission to use ${com.androidharness.app.config.claudeTools[call.name] ?: call.name}"); put("notification_type", "permission_prompt")
                }).messages.forEach { emitEvent(AgentEvent.Notice(it)) }
            }
            emitEvent(AgentEvent.ApprovalNeeded(request))
            return request.response.await()
        }
        val approved = when {
            hookAsk != null && !isPkgInstall && tool !is com.androidharness.app.tools.AppSettingsChangeTool &&
                tool !is com.androidharness.app.tools.AppPluginsTool -> askUser(ApprovalRequest(call,
                "Plugin hook asks for approval (${hookAsk.take(300)}) · ${tool.description}", computeDiffPreview(call, workspace) ?: command?.take(400), "hook:${call.id}"))
            configPermission == "ask" -> {
                val request = ApprovalRequest(call, "Project configuration requires confirmation · ${tool.description}",
                    computeDiffPreview(call, workspace) ?: command?.take(400), "config:${runConfig?.config?.fingerprint}:$grantKey")
                askUser(request)
            }
            tool is com.androidharness.app.tools.AppSettingsChangeTool -> {
                // The tool decides: sensitive settings ask in every mode, the rest follow the user's choice.
                val preview = tool.approvalPreview(parsedArgs, mode)
                if (preview == null) true else {
                    val request = ApprovalRequest(call, "Change app settings", preview, "app_settings:${call.id}")
                    emitEvent(AgentEvent.ApprovalNeeded(request))
                    request.response.await()
                }
            }
            tool is com.androidharness.app.tools.AppPluginsTool -> {
                // Installing, switching on, auto-updating and uninstalling can start or remove code, so they ask in every mode.
                val preview = tool.approvalPreview(parsedArgs, mode)
                if (preview == null) true else {
                    val request = ApprovalRequest(call, "Manage plugins", preview, "app_plugins:${call.id}")
                    emitEvent(AgentEvent.ApprovalNeeded(request))
                    request.response.await()
                }
            }
            call.name in com.androidharness.app.tools.ReminderTools.confirmed -> {
                // Confirmed every time, so nothing read in the chat can plant a reminder, alarm or timer on its own.
                val preview = when (tool) {
                    is com.androidharness.app.tools.ReminderSetTool -> tool.approvalPreview(parsedArgs)
                    is com.androidharness.app.tools.AlarmSetTool -> tool.approvalPreview(parsedArgs)
                    is com.androidharness.app.tools.TimerSetTool -> tool.approvalPreview(parsedArgs)
                    else -> call.argumentsJson.take(400)
                }
                val label = when (call.name) {
                    com.androidharness.app.tools.ReminderTools.ALARM -> "Set an alarm"
                    com.androidharness.app.tools.ReminderTools.TIMER -> "Start a timer"
                    else -> "Set a reminder"
                }
                val request = ApprovalRequest(call, label, preview, "reminder:${call.id}")
                emitEvent(AgentEvent.ApprovalNeeded(request))
                request.response.await()
            }
            tool is com.androidharness.app.tools.AutomationCreateTool -> {
                // A schedule later runs unattended, so it is confirmed in every mode and never remembered.
                val request = ApprovalRequest(call, "Schedule a message in this chat", tool.approvalPreview(parsedArgs), "automation:${call.id}")
                emitEvent(AgentEvent.ApprovalNeeded(request))
                request.response.await()
            }
            isPkgInstall && !InstallApproval.required(mode) -> true
            isPkgInstall -> {
                // Installs download and run outside code, so they ask in every
                // mode short of Full access, Full auto included (#187).
                val preview = when {
                    workspace is com.androidharness.app.workspace.SshFs -> "Install requested packages on the SSH host for ${workspace.root}."
                    isSdkInstall -> com.androidharness.app.tools.AndroidSdkInstallTool.preview(call.argumentsJson)
                    else -> computePkgInstallPreview(call)
                }
                val request = ApprovalRequest(call, route.label?.let { "$it · ${tool.description}" } ?: tool.description, preview, grantKey)
                emitEvent(AgentEvent.ApprovalNeeded(request))
                request.response.await()
            }
            mode == PermissionMode.FULL_ACCESS -> true
            hookAllow -> true
            (grantKey in sessionAllowedTools || (route.binding == null && tool.grantKeyFor(parsedArgs) == null &&
                com.androidharness.app.tools.ShellPolicy.isGranted(call.name, command, sessionAllowedTools, shellAccessArg, shellCwdArg))) -> true
            mode == PermissionMode.FULL_AUTO -> true
            // Saving a short memory touches only the app's memory table, never
            // the workspace. It should not interrupt a normal conversation.
            call.name == "remember" -> true
            mode == PermissionMode.CONFIRM_RISKY && tool.isReadOnlyCall(parsedArgs) -> true
            else -> {
                val preview = computeDiffPreview(call, workspace)
                    ?: command?.take(400)
                val request = ApprovalRequest(call, route.label?.let { "$it · ${tool.description}" } ?: tool.description, preview, grantKey)
                askUser(request)
            }
        }
        if (!approved) {
            return ToolResult(false, "The user denied permission to run ${call.name}.")
        }

        val args = try {
            json.parseToJsonElement(call.argumentsJson).jsonObject
        } catch (e: Exception) {
            return structuredFailure("Invalid tool arguments: ${e.message}", com.androidharness.app.tools.ToolErrorCodes.INVALID_ARGUMENTS, "fix the argument values to match the tool schema")
        }

        // Snapshot everything this tool might touch before it runs, and keep
        // the before-text for "+N −M" diff stats. existed flags distinguish
        // "file absent" (empty baseline) from "file too big to capture".
        val beforeTexts = LinkedHashMap<String, Pair<Boolean, String?>>()
        val shellBefore = if (call.name == "shell") CodeActivityCapture.capture(workspace) else null
        checkpointTargets(call.name, args).forEach { path ->
            try { host.checkpointer.snapshot(sessionId, turnId, checkpointWorkspace, route.path(path)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { return structuredFailure("Could not save undo for ${route.label ?: "workspace"}/$path: ${e.message}. No edit was made.", "checkpoint_failed", "check workspace storage, or use a tool that needs no undo snapshot") }
            runCatching {
                val node = workspace.resolve(path)
                beforeTexts[path] =
                    if (node.exists && node.isFile) {
                        true to (if (node.length <= 512_000) node.readText() else null)
                    } else {
                        false to null
                    }
            }
        }

        kotlin.coroutines.coroutineContext[TaskBudget]?.check()
        val startedAt = System.currentTimeMillis()
        val linuxWasReady = host.linuxEnv.isReady
        // Path-aware routing: an auto shell command naming another app's
        // private data or root-owned system state upgrades to root when
        // root is already ready and allowed. Explicit access choices and
        // SSH workspaces are never overridden, and the phone-control card
        // and root allowance still gate the upgraded call.
        val shellAccess = args["access"]?.jsonPrimitive?.content
        val protectedAutoRoot = call.name in setOf("shell", "shell_background") &&
            workspace !is com.androidharness.app.workspace.SshFs &&
            (shellAccess == null || shellAccess == "auto") &&
            com.androidharness.app.data.env.ProtectedPaths.references(command)
        val requireRootCall = shellAccess == "root" || call.name == "copy_protected_file"
        // Asked at most once per chat, when the user turned on "Ask before controlling the phone".
        val phoneGate = com.androidharness.app.data.env.PhoneControlGate(sessionId, turnId) { backend, privileged, risk ->
            val request = ApprovalRequest(call, PHONE_CONTROL_TITLE,
                com.androidharness.app.data.env.PhoneControlPreview.describe(backend, privileged, risk),
                if (risk == com.androidharness.app.data.env.PhoneCommandRisk.DESTRUCTIVE) "$PHONE_CONTROL_KEY$PHONE_CONTROL_ONCE$sessionId"
                else "$PHONE_CONTROL_KEY$sessionId")
            emitEvent(AgentEvent.ApprovalNeeded(request))
            request.response.await()
        }
        var executed = try {
            if (call.name in setOf("git_push", "git_pull", "github_create_pull_request", "http_request", "shell", "shell_background") &&
                workspace !is com.androidharness.app.workspace.SshFs) host.prepareGitHub()
            val execute = suspend {
                var outcome: ToolResult? = null
                try {
                    // Hard per-tool ceiling after approval: a hung MCP or
                    // plugin tool cannot stall the turn forever. Shell keeps
                    // its own 600s budget plus overhead; cancellation
                    // propagates into the tool, whose process cleanup kills
                    // its process group.
                    val toolTimeoutMs = if (call.name == "shell") 660_000L else 600_000L
                    val completed = withTimeoutOrNull(toolTimeoutMs) {
                        kotlinx.coroutines.withContext(phoneGate) {
                        host.deviceAccess?.traceTool(route.binding?.id ?: (route.workspace as? ChatWorkspaceFs)?.primaryId, sessionId, requireRootCall, shellAccess == "shizuku", protectedPath = protectedAutoRoot) {
                            tool.execute(args, toolContext)
                        } ?: tool.execute(args, toolContext)
                        }
                    } ?: structuredFailure(
                        "[hang guard: ${call.name} produced no result within ${toolTimeoutMs / 1000}s " +
                        "and was cancelled. Do not retry unchanged; shrink the request, " +
                        "check whether it partially ran, or use a background alternative.]",
                        com.androidharness.app.tools.ToolErrorCodes.TIMEOUT,
                        "shrink the request, check whether it partially ran, or use a background alternative",
                        ToolRetryability.TRANSIENT)
                    outcome = completed
                    completed
                } finally {
                    // Only the checkpoint save is non-cancellable: if the
                    // turn is cancelled mid-tool, the tool itself aborts,
                    // but the after-state of any file it touched is still
                    // recorded for recovery.
                    if (beforeTexts.isNotEmpty()) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        beforeTexts.keys.forEach { path ->
                            host.checkpointer.saveVersion(sessionId, checkpointWorkspace, route.path(path), "after ${call.name}",
                                recordMissing = outcome?.ok == true && call.name in setOf("delete_file", "move_file", "apply_patch"))
                        }
                    }
                }
            }
            val raw = execute()
            raw.redacted()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            com.androidharness.app.tools.plainToolErrorResult(call.name, e).redacted()
        }

        // Only offer setup after Android actually reported a missing tool. The
        // command may already have changed files, so never replay it here.
        if (call.name == "shell" && !executed.ok && !linuxWasReady &&
            workspace !is com.androidharness.app.workspace.SshFs
        ) {
            val hint = missingAndroidToolchain(executed.output)
            if (hint != null) {
                val failed = host.linuxEnv.state.value as? com.androidharness.app.data.env.EnvState.Failed
                val note = if (failed != null) {
                    "Linux setup failed earlier: ${failed.message}. Use Android-native file tools or available Android commands where possible; the user can retry setup in Settings."
                } else {
                    val request = EnvironmentRequest(call, command.orEmpty(), listOf(hint))
                    emitEvent(AgentEvent.EnvironmentNeeded(request))
                    if (request.response.await() && host.linuxEnv.isReady) {
                        "Linux setup completed. The previous command already ran and may have partially changed files; inspect its result before deciding whether to retry."
                    } else {
                        "Linux is not available. Continue with Android-native file tools and available Android commands where possible; do not repeatedly request setup."
                    }
                }
                executed = executed.copy(output = executed.output + "\n[note: $note]")
            }
        }

        // Broken-environment repair: a headline tool died with "not found"
        // while the environment claims Ready. That is the harness's bug (a
        // half-installed toolchain), not the task's, surface a repair card
        // in chat instead of letting the model retry blindly. The presence
        // check keeps project-level failures ("vite: not found") out: those
        // are not fixable by reinstalling the toolchain.
        if (call.name == "shell" && !executed.ok && workspace !is com.androidharness.app.workspace.SshFs &&
            linuxWasReady && host.linuxEnv.isReady && host.linuxEnv.state.value !is com.androidharness.app.data.env.EnvState.Failed
        ) {
            val missingTool = detectMissingHeadlineTool(executed.output)
            val binaries = missingTool?.let { HEADLINE_TOOL_BINARIES[it] }
            if (binaries != null &&
                binaries.none { java.io.File(host.linuxEnv.prefix, it).exists() }
            ) {
                val request = EnvironmentRequest(
                    call, command ?: missingTool, listOf(missingTool),
                    repair = true, missingTool = missingTool,
                )
                emitEvent(AgentEvent.EnvironmentNeeded(request))
                if (request.response.await()) {
                    // Repaired: run the exact same command again for the model.
                    kotlin.coroutines.coroutineContext[TaskBudget]?.check()
                    val retry = try {
                        kotlinx.coroutines.withContext(phoneGate) {
                            host.deviceAccess?.traceTool(route.binding?.id ?: (route.workspace as? ChatWorkspaceFs)?.primaryId, sessionId, requireRootCall, shellAccess == "shizuku", protectedPath = protectedAutoRoot) {
                                tool.execute(args, toolContext)
                            } ?: tool.execute(args, toolContext)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        com.androidharness.app.tools.plainToolErrorResult(call.name, e).let { it.copy(output = it.output + " (after environment repair)") }.redacted()
                    }
                    val scrubbed = retry.redacted()
                    return scrubbed.copy(
                        output = "[Linux environment repaired: $missingTool is now installed]\n" + scrubbed.output,
                    )
                }
                return executed.copy(
                    output = executed.output +
                        "\n[note: the user declined repairing the Linux environment ($missingTool is missing). " +
                        "Do NOT retry commands that need it this session; continue with what works " +
                        "or tell the user to repair from Settings → Linux environment.]",
                )
            }
        }

        // Surface tool-call latency so the model can tell work from hangs and batch
        // or split accordingly.
        val elapsedMs = System.currentTimeMillis() - startedAt
        val result = if (executed.output.length < 100_000) {
            val secs = elapsedMs / 1000.0
            val note = if (elapsedMs >= 60_000) "[took ${"%.0f".format(secs)}s]" else "[took ${"%.1f".format(secs)}s]"
            val envelope = runCatching { Json.parseToJsonElement(executed.output).jsonObject.takeIf { "image_attached" in it } }.getOrNull()
            executed.copy(output = if (envelope != null) kotlinx.serialization.json.JsonObject(envelope +
                ("elapsed_ms" to kotlinx.serialization.json.JsonPrimitive(elapsedMs))).toString()
                else executed.output + (if (executed.output.isEmpty()) "" else "\n") + note)
        } else {
            executed
        }

        if (shellBefore != null) {
            CodeActivityCapture.capture(workspace)?.let { after ->
                CodeActivityCapture.changes(shellBefore, after).forEach { change ->
                    val path = route.path(change.path)
                    emitEvent(AgentEvent.CodeActivity(path, change.added, change.removed, "$sessionId:$turnId:${call.id}:$path"))
                }
            }
        }
        // Diff stats: only when the tool succeeded and actually changed lines.
        // Newly created directories must not surface as file changes.
        if (result.ok && beforeTexts.isNotEmpty()) {
            for ((path, pre) in beforeTexts) {
                val (existedBefore, before) = pre
                runCatching {
                    val node = workspace.resolve(path)
                    val nodeIsFile = node.exists && node.isFile
                    val after =
                        if (nodeIsFile && node.length <= 512_000) node.readText() else ""
                    val textsKnown = (!existedBefore || before != null) && (!nodeIsFile || node.length <= 512_000) &&
                        before?.contains('\u0000') != true && !after.contains('\u0000')
                    val exactCounts = if (textsKnown) com.androidharness.app.core.Diff.exactLineCounts(before.orEmpty(), after) else null
                    val (added, removed) = exactCounts ?: com.androidharness.app.core.Diff.lineCounts(before.orEmpty(), after)
                    val changedLines = added > 0 || removed > 0
                    val newlyCreated = !existedBefore && !node.isDirectory
                    val deleted = existedBefore && !nodeIsFile
                    when {
                        node.isDirectory && !existedBefore -> Unit
                        changedLines || newlyCreated || deleted -> emitEvent(
                            // Normalized so "./x.html" and "x.html" land in the
                            // same change row instead of splitting the counts.
                            AgentEvent.FileEdited(
                                turnId, com.androidharness.app.workspace.normalizeRelPath(route.path(path)),
                                added.toLong(), removed.toLong(),
                                existedBefore = existedBefore,
                                existsAfter = nodeIsFile,
                                beforeText = before,
                                callId = call.id,
                                countsKnown = exactCounts != null,
                            ),
                        )
                    }
                }
            }
        }
        return route.label?.let { result.copy(output = "[Workspace: $it]\n${result.output}") } ?: result
    }

    /** Files a tool call is about to touch, for pre-execution snapshots. */
    private fun checkpointTargets(toolName: String, args: kotlinx.serialization.json.JsonObject): List<String> {
        fun str(name: String) = args[name]?.jsonPrimitive?.content
        return when (toolName) {
            "write_file", "edit_file", "multi_edit", "delete_file", "create_dir", "file_restore" ->
                listOfNotNull(str("path"))
            "move_file" -> listOfNotNull(str("source"), str("destination"))
        "apply_patch" -> str("patch")?.let { patch ->
            // Mirror ApplyPatchTool's own path cleanup (a/ b/ prefixes, tab
            // suffixes) and also capture DELETED files ("--- x" + "+++ /dev/null"),
            // which the old regex silently dropped, those were unrecoverable.
            val targets = LinkedHashSet<String>()
            var oldPath: String? = null
            patch.lines().forEach { line ->
                when {
                    line.startsWith("--- ") ->
                        oldPath = line.removePrefix("--- ").trim()
                            .removePrefix("a/").substringBefore('\t').ifBlank { null }
                    line.startsWith("+++ ") -> {
                        val newPath = line.removePrefix("+++ ").trim()
                        if (newPath == "/dev/null") {
                            oldPath?.let { targets += it }
                        } else {
                            targets += newPath.removePrefix("b/").substringBefore('\t')
                        }
                        oldPath = null
                    }
                }
            }
            targets.filter { it.isNotBlank() }.toList()
        } ?: emptyList()
            else -> emptyList()
        }
    }

    /** Unified diff preview for approval cards on file-modifying tools. */
    private suspend fun computeDiffPreview(call: ToolCallData, workspace: WorkspaceFs): String? {
        return try {
            val args = json.parseToJsonElement(call.argumentsJson).jsonObject
            val path = args["path"]?.jsonPrimitive?.content ?: return null
            val oldText = runCatching {
                val node = workspace.resolve(path)
                if (node.exists && node.isFile) node.readText() else ""
            }.getOrDefault("")

            when (call.name) {
                "write_file" -> {
                    val content = args["content"]?.jsonPrimitive?.content ?: return null
                    Diff.unified(oldText, content, path)
                }
                "edit_file" -> {
                    val old = args["old_string"]?.jsonPrimitive?.content ?: return null
                    val new = args["new_string"]?.jsonPrimitive?.content ?: return null
                    val replaceAll = args["replace_all"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    val updated = when (
                        val r = FuzzyEdit.replace(oldText, old, new, replaceAll)
                    ) {
                        is FuzzyEdit.Result.Ok -> r.newText
                        else -> oldText
                    }
                    Diff.unified(oldText, updated, path)
                }
                "multi_edit" -> {
                    var updated = oldText
                    args["edits"]?.jsonArray?.forEach { el ->
                        val edit = el.jsonObject
                        val o = edit["old_string"]?.jsonPrimitive?.content ?: return@forEach
                        val n = edit["new_string"]?.jsonPrimitive?.content ?: return@forEach
                        val ra = edit["replace_all"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                        when (val r = FuzzyEdit.replace(updated, o, n, ra)) {
                            is FuzzyEdit.Result.Ok -> updated = r.newText
                            else -> {}
                        }
                    }
                    Diff.unified(oldText, updated, path)
                }
                "apply_patch" -> args["patch"]?.jsonPrimitive?.content?.take(6000)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Formats a preview for package installation approval warnings. */
    private fun computePkgInstallPreview(call: ToolCallData): String? = runCatching {
        val args = json.parseToJsonElement(call.argumentsJson).jsonObject
        val pkgs = when (val p = args["packages"]) {
            is kotlinx.serialization.json.JsonArray -> p.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim() }.filter { it.isNotEmpty() }
            else -> listOfNotNull((args["package"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()).filter { it.isNotEmpty() }
        }
        val reason = (args["reason"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        buildString {
            append("Packages to install:\n")
            pkgs.forEach { append("  • ").append(it).append('\n') }
            if (!reason.isNullOrBlank()) {
                append("\nReason: ").append(reason).append('\n')
            }
            append("\nNote: Installing packages downloads data and modifies your Linux environment.")
        }.trim()
    }.getOrNull()
}
