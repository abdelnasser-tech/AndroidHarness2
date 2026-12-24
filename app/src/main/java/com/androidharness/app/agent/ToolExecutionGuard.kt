package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Tool execution guard cluster extracted verbatim from AgentEngine
 * (god-object slice): the deterministic-failure / read-dedupe / skill-load
 * guard and the permission wrapper (plugin hooks, recovery ledger, result
 * redaction/clamp/spill, network guidance, commit event). Approval and
 * actual execution stay in AgentEngine behind the [executeWithFailureGuard]
 * execute callback and the [executeWithPermission] perform callback, so
 * approval, failure-loop, steering-reset, and key-scoped retry semantics —
 * and every prompt, schema, tool result, and event byte — are identical to
 * the in-engine code.
 */
internal object ToolExecutionGuard {
    private val json = Json { ignoreUnknownKeys = true }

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
        deterministicFailures.blocked(signature)?.let { previous ->
            val blocked = DeterministicToolFailureLoop.blockedResult(call.name, previous)
            activitySink()?.invoke(sessionId, AgentEvent.ToolLoopState(
                call.name, previous.count, "blocked third identical deterministic failure", previous.errorClass))
            emitResult(blocked)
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
                    if (loopState.count >= 2) "armed: next identical deterministic failure blocked"
                    else "tracking repeated deterministic failure",
                    loopState.errorClass))
            } else if (result.ok) {
                deterministicFailures.clear(signature)
            }
            if (result.ok && skillKey != null && skillFingerprint != null) {
                sessionSkillLoads[skillKey] = skillFingerprint
            }
            if (!eligible && tool != null && !tool.isReadOnlyCall(
                    runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }
                        .getOrElse { kotlinx.serialization.json.JsonObject(emptyMap()) })) {
                // State may have changed; earlier reads and deterministic
                // failure counts are stale, so a retry is legitimate again.
                toolCallCache.invalidate()
                deterministicFailures.invalidate()
                if (call.name == "skill_manage") {
                    sessionSkillLoads.keys.removeIf { it.startsWith("$skillScope|") }
                }
            }
            return result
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
        perform: suspend (ToolCallData, String?, Boolean) -> ToolResult,
    ): ToolResult {

        kotlin.coroutines.coroutineContext[TaskBudget]?.check()
        val runConfig = kotlin.coroutines.coroutineContext[com.androidharness.app.config.ConfigRunContext]
        val hooked = runConfig?.hooks != null && runConfig.config.plugins.isNotEmpty()
        fun hookEvent(target: ToolCallData, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) = kotlinx.serialization.json.buildJsonObject {
            put("tool", target.name); put("call_id", target.id); put("arguments", runConfig?.redact(target.argumentsJson) ?: target.argumentsJson); extra()
        }
        val before = if (hooked) runConfig!!.fire(com.androidharness.app.config.HookEvents.TOOL_BEFORE, hookEvent(call)) else null
        before?.messages?.forEach { emitEvent(AgentEvent.Notice(it)) }
        before?.instructions?.takeIf(String::isNotBlank)?.let { runConfig?.pendingInstructions?.add(it) }
        // A PreToolUse hook may rewrite the arguments; the rewritten call is what runs and what later hooks see.
        val call = before?.updatedInput?.let { call.copy(argumentsJson = it.toString()) } ?: call
        val ledger = kotlin.coroutines.coroutineContext[RecoveryLedger]
        val cached = if (registry.get(call.name)?.isReadOnly == false) ledger?.result(call) else null
        val rawResult = (if (before?.denied != null) ToolResult(false, "Plugin hook blocked ${call.name}: ${before.denied}") else cached ?: perform(call, before?.ask, before?.allow == true)).let { result -> result.copy(output = runConfig?.redact(result.output) ?: result.output) }.let { result ->
            // Leading with the tool name keeps this out of the unchanged-retry cache.
            val hint = if (result.ok) null else registry.get(call.name)?.let { emptyArgumentsHint(call.name, call.argumentsJson, it.parametersSchema) }
            if (hint == null) result else result.copy(output = "$hint\n${result.output}")
        }.let { result ->
            // Clamp before persistence and before the working copy is
            // built from it, so both carry identical bytes next turn.
            result.copy(output = com.androidharness.app.data.clampForStorage(result.output))
        }.let { result ->
            // Fresh-result cap with lossless workspace spill, applied
            // once before commit so DB and working bytes stay identical
            // and the cached prefix never rewrites. Full text stays
            // retrievable at the path named in the notice; a failed
            // spill keeps the full output.
            if (result.image != null) result else result.copy(
                output = com.androidharness.app.tools.ToolOutputSpill.cap(call.name, result.output) { full ->
                    val path = com.androidharness.app.tools.ToolOutputSpill.spillPath(call.id)
                    runCatching { workspace.resolve(path).writeText(full); path }.getOrNull()
                },
            )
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
        val result = resultWithNetworkGuidance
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
}
