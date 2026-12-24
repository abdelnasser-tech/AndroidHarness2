package com.androidharness.app.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the runSubagent extraction: the nested-agent loop lives
 * in SubagentRunner behind the Host seam, AgentEngine only delegates with
 * its own members as providers, and the prefix/cache semantics moved
 * verbatim — frozen subagent system/tools, main-prefix reuse, routing
 * that follows the prefix actually sent, the forbidden-tool execution
 * gate, and the parent's thinking level inherited untouched. No
 * subagent behavior change may ride along with the extraction.
 */
class SubagentRunnerExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun engineDelegatesWithOwnMembersAsHost() {
        val engine = source("AgentEngine.kt")
        assertTrue(engine.contains("SubagentRunner.run("))
        assertTrue(engine.contains("subagentHost(), prompt, title, parentCallId"))
        for (wiring in listOf(
            "providerFactory = providerFactory",
            "cavemanSettings = cavemanSettings",
            "skills = skills",
            "stallSettingMs = { stallSettingMs() }",
            "activitySink = { activityEventSink }",
            "answerNudge = ANSWER_NUDGE",
            "json = json",
            "withImagesResolved = { it.withImagesResolved() }",
        )) {
            assertTrue(wiring, engine.contains(wiring))
        }
        // The loop itself no longer lives in the engine: only the delegate
        // definition and the performHost callback call remain.
        assertFalse(engine.contains("You are a read-only research subagent"))
        assertFalse(engine.contains("frozenSubTools"))
        assertFalse(engine.contains("Subagent failed:"))
        assertEquals(2, Regex("runSubagent\\(").findAll(engine).count())
    }

    @Test
    fun prefixAndRoutingSemanticsMovedVerbatim() {
        val runner = source("SubagentRunner.kt")
        val steps = listOf(
            "val frozenSubTools = mainPrefix?.tools ?: subagentTools(",
            "val frozenSubSystem = if (mainPrefix != null) mainPrefix.systemPrompt",
            "SubagentPrefix.firstUserMessage(",
            "cacheRoutingClass = requestOptions.cacheRoutingClass ?: requestOptions.cacheClass,",
            "cacheKey = SubagentPrefix.legacyCacheKey(requestOptions.cacheKey, subagentHeadHash),",
            "val failure = StreamRetrier.run(",
            "history += ChatMessage(role = Role.USER, text = host.answerNudge)",
            "SubagentPrefix.refusal(",
            "\"\$sessionId:sub:\$parentCallId\",",
        )
        val positions = steps.map { runner.indexOf(it) }
        assertTrue("every prefix/routing step present", positions.all { it >= 0 })
        assertEquals("prefix/routing steps keep their exact order",
            positions.sorted(), positions)
        // Both routing branches label the diagnostics class subagent; only
        // the legacy branch rewrites the cache key (shared per head).
        assertEquals(2, Regex("cacheClass = \"subagent\"").findAll(runner).count())
        assertEquals(2, Regex("requestOptions\\.copy\\(").findAll(runner).count())
    }

    @Test
    fun gatePromptsAndThinkingInheritanceUnchanged() {
        val runner = source("SubagentRunner.kt")
        for (literal in listOf(
            "You are a coding subagent inside a coding harness.",
            "You are a read-only research subagent inside a coding harness. ",
            "You cannot ask questions or spawn subagents; if something ",
            "Do the research yourself with read-only tools.",
            "Subagent produced reasoning but no answer.",
            "host.executeWithFailureGuard(",
            "host.withImagesResolved(toolMessage)",
        )) {
            assertTrue(literal, runner.contains(literal))
        }
        // Unknown and workspace-unavailable tools refuse identically.
        assertEquals(2, Regex("is not available to subagents\\.").findAll(runner).count())
        // Thinking is the parent's level, read for stall windows only —
        // never overridden for the subagent.
        assertTrue(runner.contains("requestOptions.thinking != ThinkingLevel.OFF"))
        assertFalse(runner.contains("thinking = ThinkingLevel"))
    }

    @Test
    fun noSecondTookSuffixOnSubagentResults() {
        // The guard's permission path already appends "[took ...]" to
        // executed results; a second volatile elapsed line in subagent
        // history is pure prefix weight.
        assertFalse(source("SubagentRunner.kt").contains("\"[took \${"))
    }

    @Test
    fun loopGuardParityNotifiesParentWithoutFinishingParentRun() {
        val runner = source("SubagentRunner.kt")
        for (literal in listOf(
            "val subLoopGuard = LoopGuard()",
            "subLoopGuard.observeRound(",
            "subagentLoopStopResult(verdict.note, loopBreakerNotes)",
            "loopBreakerParentNote(call.name)",
            "withLoopBreakerNotes(text.toString(), loopBreakerNotes)",
            "subDeterministicFailures.record(refusalSignature, it)",
        )) {
            assertTrue(literal, runner.contains(literal))
        }
        // STOP ends only the subagent: no Finished/Error event may kill
        // the parent turn from inside the runner.
        assertFalse(runner.contains("AgentEvent.Finished"))
        assertFalse(runner.contains("AgentEvent.Error"))
    }
}
