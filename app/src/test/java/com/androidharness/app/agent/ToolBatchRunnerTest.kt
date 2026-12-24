package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins the batch semantics extracted from AgentEngine.executeCalls:
 * contiguous safe reads and contiguous task calls overlap, everything else
 * runs at its requested position, blocked tools refuse without executing,
 * and task vs ordinary routing (permission vs failure-guard/approval path
 * in AgentEngine) is unchanged.
 */
class ToolBatchRunnerTest {

    private class FakeTool(
        override val name: String,
        override val isReadOnly: Boolean,
        private val readOnlyCall: (JsonObject) -> Boolean = { isReadOnly },
    ) : Tool {
        override val description: String = name
        override val parametersSchema: JsonObject = buildJsonObject {}
        override fun isReadOnlyCall(args: JsonObject): Boolean = readOnlyCall(args)
        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, name)
    }

    private fun call(id: String, name: String, args: String = "{}") =
        ToolCallData(id = id, name = name, argumentsJson = args)

    private val registry = ToolRegistry(
        listOf(
            FakeTool("read_file", isReadOnly = true),
            FakeTool("grep", isReadOnly = true),
            FakeTool("codegraph_sync", isReadOnly = true),
            FakeTool("browser_read", isReadOnly = true),
            FakeTool("ask_user", isReadOnly = true),
            FakeTool("shell", isReadOnly = false),
            FakeTool("todo_write", isReadOnly = false),
            FakeTool("http_request", isReadOnly = true) { args ->
                args["method"]?.toString()?.contains("GET") == true
            },
        ),
    )

    private class Harness {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val executed = Collections.synchronizedList(mutableListOf<String>())
        val taskExecuted = Collections.synchronizedList(mutableListOf<String>())
        val published = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        suspend fun track(id: String, delayMs: Long) {
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                if (delayMs > 0) delay(delayMs)
            } finally {
                inFlight.decrementAndGet()
            }
            executed += id
        }
    }

    private fun runBatch(
        calls: List<ToolCallData>,
        harness: Harness,
        blockedTools: Map<String, String> = emptyMap(),
        delayMs: Long = 0,
    ): MutableMap<String, ToolResult> {
        val results = mutableMapOf<String, ToolResult>()
        runBlocking {
            ToolBatchRunner.run(
                calls = calls,
                results = results,
                blockedTools = blockedTools,
                registry = registry,
                executeTask = { call, _ ->
                    harness.taskExecuted += call.id
                    harness.track(call.id, delayMs)
                    ToolResult(true, "task:${call.id}")
                },
                executeOrdinary = { call, _ ->
                    harness.track(call.id, delayMs)
                    ToolResult(true, "ordinary:${call.id}")
                },
                emit = { event ->
                    harness.events += when (event) {
                        is AgentEvent.ToolStarted -> "started:${event.call.id}"
                        is AgentEvent.ToolFinished -> "finished:${event.callId}"
                        is AgentEvent.ToolMessageCommitted ->
                            "committed:${event.message.toolCallId}:${event.message.text}"
                        else -> "other"
                    }
                },
                publishResults = { harness.published.incrementAndGet() },
            )
        }
        return results
    }

    @Test
    fun `stateful calls run at their requested position in order`() {
        val harness = Harness()
        val results = runBatch(
            listOf(call("1", "shell"), call("2", "read_file"), call("3", "todo_write")),
            harness,
        )
        assertEquals(listOf("1", "2", "3"), harness.executed.toList())
        assertEquals(1, harness.maxInFlight.get())
        assertEquals(3, harness.published.get())
        assertEquals(
            listOf(
                "started:1", "finished:1",
                "started:2", "finished:2",
                "started:3", "finished:3",
            ),
            harness.events.toList(),
        )
        assertEquals("ordinary:2", results["2"]?.output)
    }

    @Test
    fun `contiguous safe reads overlap and publish once per group`() {
        val harness = Harness()
        runBatch(
            listOf(call("1", "read_file"), call("2", "grep"), call("3", "shell")),
            harness,
            delayMs = 50,
        )
        assertEquals(2, harness.maxInFlight.get())
        // Both reads start before either finishes; the shell waits its turn.
        assertEquals(listOf("started:1", "started:2"), harness.events.take(2))
        assertEquals("started:3", harness.events[4])
        assertEquals(2, harness.published.get())
    }

    @Test
    fun `excluded read breaks the parallel group and runs sequentially`() {
        val harness = Harness()
        runBatch(
            listOf(call("1", "read_file"), call("2", "codegraph_sync"), call("3", "grep")),
            harness,
            delayMs = 30,
        )
        assertEquals(listOf("1", "2", "3"), harness.executed.toList())
        assertEquals(1, harness.maxInFlight.get())
        assertEquals(3, harness.published.get())
    }

    @Test
    fun `contiguous task calls overlap via the task path only`() {
        val harness = Harness()
        val results = runBatch(
            listOf(call("1", "todo_write"), call("2", "task"), call("3", "task")),
            harness,
            delayMs = 50,
        )
        assertEquals(listOf("2", "3"), harness.taskExecuted.toList())
        assertEquals(2, harness.maxInFlight.get())
        // Stateful call before the batch completes first, so progress is visible.
        assertEquals("1", harness.executed.first())
        assertEquals("task:3", results["3"]?.output)
        assertEquals(2, harness.published.get())
    }

    @Test
    fun `blocked tool refuses without executing and commits the refusal`() {
        val harness = Harness()
        val results = runBatch(
            listOf(call("1", "shell"), call("2", "read_file")),
            harness,
            blockedTools = mapOf("shell" to "blocked: schema kept for prefix stability"),
        )
        assertEquals(listOf("2"), harness.executed.toList())
        assertEquals(false, results["1"]?.ok)
        assertEquals("blocked: schema kept for prefix stability", results["1"]?.output)
        assertEquals(
            listOf(
                "started:1",
                "committed:1:blocked: schema kept for prefix stability",
                "finished:1",
                "started:2", "finished:2",
            ),
            harness.events.toList(),
        )
        assertEquals(2, harness.published.get())
    }

    @Test
    fun `parallel safe read only classification is unchanged`() {
        assertTrue(ToolBatchRunner.parallelSafeReadOnly(call("1", "read_file"), registry))
        assertTrue(
            ToolBatchRunner.parallelSafeReadOnly(
                call("2", "http_request", """{"method":"GET"}"""), registry,
            ),
        )
        // Per-call mutating http_request must not ride along with reads.
        assertFalse(
            ToolBatchRunner.parallelSafeReadOnly(
                call("3", "http_request", """{"method":"DELETE"}"""), registry,
            ),
        )
        for (name in listOf("codegraph_sync", "ask_user", "browser_read", "shell", "nope")) {
            assertFalse(name, ToolBatchRunner.parallelSafeReadOnly(call("x", name), registry))
        }
        assertFalse(
            ToolBatchRunner.parallelSafeReadOnly(call("4", "read_file", "not json"), registry),
        )
        assertEquals(
            ToolBatchRunner.PARALLEL_READ_EXCLUSIONS,
            AgentEngine.PARALLEL_READ_EXCLUSIONS,
        )
    }
}
