package com.androidharness.app.agent

import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.workspace.FileFs
import com.androidharness.app.workspace.UnboundedFileFs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the run() sub-clusters extracted verbatim into RunLoopHelpers:
 * image-relief count, execution workspace, round blocked tools, stall
 * windows, image-count hard cap, and the pending cache-prefix call
 * shape. The loop's streaming/steering/guard/fold order stays in
 * AgentEngine; these helpers must not drift, because blocked-tool
 * wording rides the ephemeral tail and the pending-prefix identity is
 * the cache diagnostic record.
 */
class RunLoopHelpersTest {

    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun relieveImagesMathAndLaziness() {
        // Summaries on: estimate/ceiling never evaluated.
        assertEquals(0, RunLoopHelpers.relieveImages(true,
            estimate = { error("must not evaluate") },
            ceiling = { error("must not evaluate") }))
        // At or under the ceiling: nothing relieved.
        assertEquals(0, RunLoopHelpers.relieveImages(false, { 900 }, { 900 }))
        assertEquals(0, RunLoopHelpers.relieveImages(false, { 800 }, { 900 }))
        // Ceiling division by the per-image allowance (1,024).
        assertEquals(1, RunLoopHelpers.relieveImages(false, { 901 }, { 900 }))
        assertEquals(1, RunLoopHelpers.relieveImages(false, { 900 + 1_024 }, { 900 }))
        assertEquals(2, RunLoopHelpers.relieveImages(false, { 900 + 1_025 }, { 900 }))
        // Estimate evaluates before ceiling, as inline.
        val order = mutableListOf<String>()
        RunLoopHelpers.relieveImages(false,
            estimate = { order += "estimate"; 2_000 },
            ceiling = { order += "ceiling"; 900 })
        assertEquals(listOf("estimate", "ceiling"), order)
    }

    @Test
    fun execWorkspaceSelection() {
        val dir = File(System.getProperty("java.io.tmpdir"), "ah2-runloop-test")
        val workspace = FileFs(dir)
        // Sandbox on: identical instance.
        assertSame(workspace, RunLoopHelpers.execWorkspace(false, workspace))
        // Full access on a real-filesystem workspace: unbounded wrapper.
        val unbounded = RunLoopHelpers.execWorkspace(true, workspace)
        assertTrue(unbounded is UnboundedFileFs)
        assertEquals(dir, unbounded.shellRoot)
        assertFalse(unbounded.isSaf)
    }

    @Test
    fun roundBlockedToolsAdditions() {
        val base = mapOf("shell" to "blocked by settings")
        // No additions: base entries only.
        assertEquals(base, RunLoopHelpers.roundBlockedTools(base, false, true))
        // Loop guard blocks todo_write with the exact tail wording.
        val loop = RunLoopHelpers.roundBlockedTools(base, true, true)
        assertEquals(
            "Loop guard: todo_write is blocked this round. Do substantive work or answer instead of updating the task list.",
            loop["todo_write"])
        assertEquals("blocked by settings", loop["shell"])
        // Vision loss gates both image tools, schemas stay attached.
        val blind = RunLoopHelpers.roundBlockedTools(base, false, false)
        assertEquals("Image input is unavailable this turn; you cannot inspect images.",
            blind["view_chat_image"])
        assertEquals("Image input is unavailable this turn; you cannot zoom images.",
            blind["zoom_chat_image"])
        // Additions overwrite a same-name base entry (map-plus order).
        val overwritten = RunLoopHelpers.roundBlockedTools(
            mapOf("todo_write" to "old"), true, true)
        assertTrue(overwritten.getValue("todo_write").startsWith("Loop guard:"))
    }

    @Test
    fun stallWindowsSelection() {
        val config = ProviderConfig("test", "Fixture", ProviderType.OPENAI_COMPAT,
            "https://example.invalid/v1", "model")
        val options = RequestOptions()
        // Plain route: user window as-is.
        val plain = RunLoopHelpers.stallWindows(90, false, false, options, config)
        assertEquals(90_000L, plain.userStall)
        assertEquals(90_000L, plain.stallWindow)
        assertEquals(
            StreamRetrier.firstOutputWindow(90_000L, options, config),
            plain.firstOutputWindow)
        // Local chat: at least the 10-minute local window.
        val local = RunLoopHelpers.stallWindows(90, false, true, options, config)
        assertEquals(600_000L, local.stallWindow)
        // Managed fallback: local floor plus the outer-guard margin.
        val managed = RunLoopHelpers.stallWindows(90, true, false, options, config)
        assertEquals(610_000L, managed.stallWindow)
        // A user window above the floor wins on every route.
        val long = RunLoopHelpers.stallWindows(900, true, true, options, config)
        assertEquals(910_000L, long.stallWindow)
    }

    @Test
    fun imageCountHardMaxFormula() {
        assertEquals(49, RunLoopHelpers.imageCountHardMax(50, null))
        assertEquals(50, RunLoopHelpers.imageCountHardMax(80, 50))
        assertEquals(79, RunLoopHelpers.imageCountHardMax(80, 200))
        assertEquals(1, RunLoopHelpers.imageCountHardMax(1, null))
        assertEquals(1, RunLoopHelpers.imageCountHardMax(2, 0))
    }

    @Test
    fun engineCallSitesAndPendingPrefixShape() {
        val engine = source("AgentEngine.kt")
        val helpers = source("RunLoopHelpers.kt")
        // Every extracted cluster is called from run(), nowhere else.
        for (call in listOf(
            "RunLoopHelpers.relieveImages(",
            "RunLoopHelpers.execWorkspace(sandboxOff, workspace)",
            "RunLoopHelpers.roundBlockedTools(",
            "RunLoopHelpers.stallWindows(",
            "RunLoopHelpers.imageCountHardMax(present, statedCap)",
        )) {
            assertEquals(call, 1, engine.split(call).size - 1)
        }
        // Four pending-prefix records per round path: initial, post-fold,
        // image-count retry, vision fallback.
        assertEquals(4, engine.split("RunLoopHelpers.pendingPrefix(").size - 1)
        assertFalse(engine.contains("CachePrefixLogger.prepare("))
        // Identity formula and evaluation order moved verbatim.
        assertTrue(helpers.contains(
            "identity = config.type.name + \"|\" + config.baseUrl + \"|\" + config.model"))
        val hashesAt = helpers.indexOf("PromptCachePolicy.diagnosticHashes(")
        val identityAt = helpers.indexOf("identityInputs = identityInputs()")
        assertTrue(hashesAt in 0 until identityAt)
        // Blocked-tool wording lives only in the helper now.
        assertFalse(engine.contains("Loop guard: todo_write is blocked"))
        assertTrue(helpers.contains("Loop guard: todo_write is blocked"))
    }
}
