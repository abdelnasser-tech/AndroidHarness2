package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolError
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.ToolRetryability
import com.androidharness.app.workspace.UnboundedFileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins the guard semantics extracted from AgentEngine
 * (executeWithFailureGuard / executeWithPermission): deterministic-failure
 * loop blocking, read dedupe with mutating-call invalidation, and the
 * permission wrapper's perform callback + commit event. Approval itself
 * lives in ToolExecutionGuard.performWithPermission behind the
 * PerformHost seam (see PerformWithPermissionExtractionTest).
 */
class ToolExecutionGuardTest {

    @get:Rule val tmp = TemporaryFolder()

    private class FakeTool(
        override val name: String,
        override val isReadOnly: Boolean,
        override val parametersSchema: JsonObject = buildJsonObject {},
    ) : Tool {
        override val description: String = name
        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult(true, name)
    }

    private val registry = ToolRegistry(
        listOf(
            FakeTool("read_file", isReadOnly = true, parametersSchema = buildJsonObject {
                putJsonArray("required") { add(kotlinx.serialization.json.JsonPrimitive("path")) }
            }),
            FakeTool("shell", isReadOnly = false),
        ),
    )

    private fun call(id: String, name: String, args: String = "{}") =
        ToolCallData(id = id, name = name, argumentsJson = args)

    private class Harness {
        val failures = DeterministicToolFailureLoop()
        val cache = TurnToolCallCache()
        val skillLoads = ConcurrentHashMap<String, String>()
        val events = mutableListOf<AgentEvent>()
        val loopStates = mutableListOf<String>()
        val executions = AtomicInteger(0)
    }

    private fun guarded(
        harness: Harness,
        call: ToolCallData,
        result: () -> ToolResult,
    ): ToolResult = runBlocking {
        ToolExecutionGuard.executeWithFailureGuard(
            call = call,
            deterministicFailures = harness.failures,
            toolCallCache = harness.cache,
            mode = PermissionMode.CONFIRM_RISKY,
            workspace = UnboundedFileFs(tmp.root),
            sessionId = "session",
            registry = registry,
            emitEvent = { harness.events += it },
            skillScope = "session",
            sessionSkillLoads = harness.skillLoads,
            activitySink = {
                { _, event ->
                    if (event is AgentEvent.ToolLoopState) harness.loopStates += event.loopBreakerState
                }
            },
        ) {
            harness.executions.incrementAndGet()
            result()
        }
    }

    @Test
    fun `third identical deterministic failure is blocked without executing`() {
        val harness = Harness()
        val failing = { ToolResult(false, "Missing required argument: path") }
        val args = """{"path":"/nope"}"""
        assertFalse(guarded(harness, call("1", "read_file", args), failing).ok)
        assertFalse(guarded(harness, call("2", "read_file", args), failing).ok)
        val third = guarded(harness, call("3", "read_file", args), failing)
        assertEquals(2, harness.executions.get())
        assertFalse(third.ok)
        assertTrue(third.output.startsWith("Loop breaker: this exact read_file call already failed 2 times"))
        assertEquals(
            listOf(
                "tracking repeated deterministic failure",
                "armed: next identical deterministic failure blocked",
                "blocked identical deterministic failure",
            ),
            harness.loopStates,
        )
        // The blocked result is committed exactly once, as an error tool message.
        val committed = harness.events.filterIsInstance<AgentEvent.ToolMessageCommitted>()
        assertEquals(1, committed.size)
        assertEquals("3", committed.single().message.toolCallId)
        assertTrue(committed.single().message.isError)
    }

    @Test
    fun `identical read dedupes until a mutating call invalidates`() {
        val harness = Harness()
        val args = """{"path":"/a"}"""
        assertEquals("contents", guarded(harness, call("1", "read_file", args)) {
            ToolResult(true, "contents")
        }.output)
        val repeat = guarded(harness, call("2", "read_file", args)) {
            ToolResult(true, "contents")
        }
        assertEquals(1, harness.executions.get())
        assertTrue(repeat.output.startsWith("Deduped: this exact read_file call already ran"))

        // A mutating call clears read cache and failure counts: re-read runs.
        guarded(harness, call("3", "shell", """{"command":"rm /a"}""")) {
            ToolResult(true, "removed")
        }
        assertEquals("contents", guarded(harness, call("4", "read_file", args)) {
            ToolResult(true, "contents")
        }.output)
        assertEquals(3, harness.executions.get())
    }

    @Test
    fun `permission wrapper passes hook decision through and commits once`() {
        val events = mutableListOf<AgentEvent>()
        var seenHookAsk: String? = "unset"
        var seenHookAllow: Boolean? = null
        val result = runBlocking {
            ToolExecutionGuard.executeWithPermission(
                call = call("1", "read_file", """{"path":"/a"}"""),
                workspace = UnboundedFileFs(tmp.root),
                registry = registry,
                emitEvent = { events += it },
            ) { _, hookAsk, hookAllow ->
                seenHookAsk = hookAsk
                seenHookAllow = hookAllow
                ToolResult(true, "contents")
            }
        }
        assertTrue(result.ok)
        assertEquals("contents", result.output)
        assertEquals(null, seenHookAsk)
        assertEquals(false, seenHookAllow)
        val committed = events.filterIsInstance<AgentEvent.ToolMessageCommitted>()
        assertEquals(1, committed.size)
        assertEquals("contents", committed.single().message.text)
        assertFalse(committed.single().message.isError)
    }

    @Test
    fun `permission wrapper prefixes empty-arguments hint on failure`() {
        val result = runBlocking {
            ToolExecutionGuard.executeWithPermission(
                call = call("1", "read_file", "{}"),
                workspace = UnboundedFileFs(tmp.root),
                registry = registry,
                emitEvent = {},
            ) { _, _, _ -> ToolResult(false, "Missing required argument: path") }
        }
        assertFalse(result.ok)
        assertTrue(result.output.startsWith("read_file received empty arguments ({})."))
        assertTrue(result.output.endsWith("Missing required argument: path"))
    }

    @Test
    fun `varied structured failures class block the fourth call until progress`() {
        val harness = Harness()
        val failing = { ToolResult(false, "exit code: 1\nstderr: boom",
            error = ToolError("shell_exit", ToolRetryability.AFTER_CHANGE, "change the command")) }
        for ((id, cmd) in listOf("1" to "make a", "2" to "make b", "3" to "make c")) {
            assertFalse(guarded(harness, call(id, "shell", """{"command":"$cmd"}"""), failing).ok)
        }
        assertEquals(3, harness.executions.get())
        val fourth = guarded(harness, call("4", "shell", """{"command":"make d"}"""), failing)
        assertEquals(3, harness.executions.get())
        assertFalse(fourth.ok)
        assertTrue(fourth.output, fourth.output.startsWith(
            "Loop breaker: shell calls already failed 3 times"))
        assertEquals("loop_breaker", fourth.error?.code)
        assertTrue(harness.loopStates.contains("blocked repeated structured failure class"))
        // A successful recovery step re-arms the tool for a corrected call.
        assertTrue(guarded(harness, call("5", "read_file", """{"path":"/a"}""")) {
            ToolResult(true, "contents")
        }.ok)
        assertFalse(guarded(harness, call("6", "shell", """{"command":"make d"}"""), failing).ok)
        assertEquals(5, harness.executions.get())
    }

    @Test
    fun `never retryable identical call executes once`() {
        val harness = Harness()
        val failing = { ToolResult(false, "The secure connection failed (certificate or TLS problem).",
            error = ToolError("ssl", ToolRetryability.NEVER, "verify the address")) }
        val args = """{"path":"/nope"}"""
        assertFalse(guarded(harness, call("1", "read_file", args), failing).ok)
        val second = guarded(harness, call("2", "read_file", args), failing)
        assertEquals(1, harness.executions.get())
        assertTrue(second.output, second.output.contains("already failed 1 time "))
        assertEquals("loop_breaker", second.error?.code)
    }
}
