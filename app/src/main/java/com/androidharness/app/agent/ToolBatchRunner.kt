package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.ToolResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Runs one round's tool calls into a results map. Extracted verbatim from
 * AgentEngine (god-object slice): only contiguous subagents or safe reads
 * overlap; stateful calls run at their requested position. Approval,
 * failure-guard, and permission behavior stay in AgentEngine behind the
 * [run] callbacks, so prompts, schemas, tool results, and event order are
 * byte-identical to the in-engine loop.
 */
internal object ToolBatchRunner {
    // Read-only by declaration but not parallel-safe: codegraph_sync writes
    // the index its sibling reads query, lsp mutates shared language-server
    // session state (open/version), offer_code_handoff mutates UI offer
    // state. Audited shared counters are synchronized (SearchSourceBudget,
    // TurnToolCallCache, DeterministicToolFailureLoop, sessionSkillLoads).
    val PARALLEL_READ_EXCLUSIONS = setOf(
        "ask_user", "browser_wait_for", "create_artifact", "subagent_wait", "subagent_stop",
        "codegraph_sync", "lsp", "offer_code_handoff",
    )

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [executeTask] runs one `task` (subagent) call; [executeOrdinary] runs
     * every other call. Both receive the emitter to use (mutex-serialized
     * inside parallel groups, the raw emitter for sequential calls).
     */
    suspend fun run(
        calls: List<ToolCallData>,
        results: MutableMap<String, ToolResult>,
        blockedTools: Map<String, String>,
        registry: ToolRegistry,
        executeTask: suspend (ToolCallData, suspend (AgentEvent) -> Unit) -> ToolResult,
        executeOrdinary: suspend (ToolCallData, suspend (AgentEvent) -> Unit) -> ToolResult,
        emit: suspend (AgentEvent) -> Unit,
        publishResults: () -> Unit,
    ) {
        var ordinaryIndex = 0
        while (ordinaryIndex < calls.size) {
            val first = calls[ordinaryIndex]
            val blocked = blockedTools[first.name]
            if (blocked != null) {
                // Schema stayed attached for prefix stability; execution
                // is refused and the refusal is persisted exactly as sent.
                ordinaryIndex++
                emit(AgentEvent.ToolStarted(first))
                val result = ToolResult(false, blocked)
                emit(AgentEvent.ToolMessageCommitted(ChatMessage(
                    role = Role.TOOL, text = result.output, toolCallId = first.id,
                    toolName = first.name, isError = true,
                )))
                results[first.id] = result
                emit(AgentEvent.ToolFinished(first.id, result))
                publishResults()
                continue
            }
            if (first.name == "task") {
                val subagentCalls = mutableListOf<ToolCallData>()
                while (ordinaryIndex < calls.size && calls[ordinaryIndex].name == "task") {
                    subagentCalls += calls[ordinaryIndex++]
                }
                // FlowCollector.emit is not concurrency-safe; parallel subagents
                // share one mutex-protected emitter.
                val emitLock = Mutex()
                val serialEmit: suspend (AgentEvent) -> Unit = { event ->
                    emitLock.withLock { emit(event) }
                }
                subagentCalls.forEach { call -> emit(AgentEvent.ToolStarted(call)) }
                android.util.Log.d(
                    "HarnessSpawn",
                    "batch of ${subagentCalls.size} task call(s): ${subagentCalls.map { it.id }}",
                )
                coroutineScope {
                    subagentCalls.map { call ->
                        async {
                            android.util.Log.d("HarnessSpawn", "task ${call.id} START ${System.currentTimeMillis()}")
                            val result = executeTask(call, serialEmit)
                            android.util.Log.d("HarnessSpawn", "task ${call.id} END ${System.currentTimeMillis()}")
                            serialEmit(AgentEvent.ToolFinished(call.id, result))
                            call.id to result
                        }
                    }.awaitAll().forEach { (id, result) -> results[id] = result }
                }
                publishResults()
            } else if (parallelSafeReadOnly(first, registry)) {
                val group = mutableListOf<ToolCallData>()
                while (ordinaryIndex < calls.size && calls[ordinaryIndex].name != "task" && parallelSafeReadOnly(calls[ordinaryIndex], registry)) {
                    group += calls[ordinaryIndex++]
                }
                group.forEach { emit(AgentEvent.ToolStarted(it)) }
                val emitLock = Mutex()
                val serialEmit: suspend (AgentEvent) -> Unit = { event -> emitLock.withLock { emit(event) } }
                coroutineScope {
                    group.map { call ->
                        async {
                            val result = executeOrdinary(call, serialEmit)
                            // Finished at execution completion, not batch
                            // commit: a fast local tool must not linger as
                            // a stale quiet tool while siblings still run.
                            serialEmit(AgentEvent.ToolFinished(call.id, result))
                            call.id to result
                        }
                    }.awaitAll().forEach { (id, result) -> results[id] = result }
                }
                publishResults()
            } else {
                ordinaryIndex++
                emit(AgentEvent.ToolStarted(first))
                val result = executeOrdinary(first, emit)
                results[first.id] = result
                emit(AgentEvent.ToolFinished(first.id, result))
                publishResults()
            }
        }
    }

    fun parallelSafeReadOnly(
        call: ToolCallData,
        registry: com.androidharness.app.tools.ToolRegistry,
    ): Boolean {
        val tool = registry.get(call.name) ?: return false
        // Per call: a mutating http_request must not ride along in a
        // parallel batch of reads just because plain GETs are read-only.
        val args = runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
            ?: return false
        if (!tool.isReadOnlyCall(args)) return false
        return call.name !in PARALLEL_READ_EXCLUSIONS && !call.name.startsWith("browser_")
    }
}
