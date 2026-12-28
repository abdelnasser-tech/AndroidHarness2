package com.androidharness.app.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the side-question aside extraction: the ask/stream/
 * execute loop lives in SideQuestionRunner behind the Host seam,
 * AgentEngine only delegates with its own members as providers, and the
 * warm-prefix reuse, event sequence, and read-only gating moved
 * verbatim — no cache, thinking, or approval semantics change may ride
 * along with the extraction.
 */
class SideQuestionRunnerExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun engineDelegatesWithOwnMembersAsHost() {
        val engine = source("AgentEngine.kt")
        assertTrue(engine.contains("SideQuestionRunner.askAside(asideHost(), context, question, history)"))
        assertTrue(engine.contains("SideQuestionRunner.streamAside(asideHost(), context, initial, allows, refusal, intercept)"))
        for (wiring in listOf(
            "providerFactory = providerFactory",
            "registry = registry",
            "stallSettingMs = { stallSettingMs() }",
            "activitySink = { activityEventSink }",
            "imageText = imageText",
            "imageTextEnabled = imageTextEnabled",
            "withImagesResolved = { it.withImagesResolved() }",
            "withImageText = { it.withImageText() }",
        )) {
            assertTrue(wiring, engine.contains(wiring))
        }
        // The aside loop itself no longer lives in the engine.
        assertFalse(engine.contains("The side question used its tool budget"))
        assertFalse(engine.contains("needs approval here, and side questions never ask"))
        assertEquals(1, Regex("fun askAside\\(").findAll(engine).count())
        assertEquals(1, Regex("fun streamAside\\(").findAll(engine).count())
    }

    @Test
    fun warmPrefixReuseAndThinkingAreUntouched() {
        val runner = source("SideQuestionRunner.kt")
        // Warm context normalization first, then the captured request is
        // replayed as-is: same system prompt, tools, options (thinking
        // included), only the working message tail grows.
        assertTrue(runner.contains("val context = SideQuestion.warmContext(context)"))
        assertTrue(runner.contains(
            "provider.streamChat(config, context.apiKey, context.systemPrompt, working.toList(), context.tools, asideOptions)"))
        assertTrue(runner.contains("var asideOptions = context.options"))
        // Key pinning on retry is the only options copy, exactly as before.
        assertEquals(1, Regex("context\\.options\\.copy\\(").findAll(runner).count())
        assertTrue(runner.contains("context.options.copy(pinnedKeyId = asideKeyId, disableKeyFailover = true)"))
        // Thinking is only read (stall-recovery window), never rewritten.
        assertEquals(1, Regex("ThinkingLevel\\.OFF").findAll(runner).count())
        assertTrue(runner.contains("context.options.thinking != ThinkingLevel.OFF"))
    }

    @Test
    fun eventSequenceAndRoundBudgetAreUnchanged() {
        val runner = source("SideQuestionRunner.kt")
        val events = listOf(
            "send(SideEvent.Text(event.text))",
            "send(SideEvent.Thinking(event.text))",
            "send(SideEvent.Usage(AgentEvent.Usage(",
            "send(SideEvent.Failed(failure))",
            "send(SideEvent.AssistantCommitted(assistant))",
            "calls.forEach { send(SideEvent.ToolStarted(it)) }",
            "send(SideEvent.ToolFinished(message))",
            "send(SideEvent.Finished(\"The side question used its tool budget before answering. Ask a narrower question.\"))",
        )
        var at = -1
        for (event in events) {
            val next = runner.indexOf(event)
            assertTrue(event, next > at)
            at = next
        }
        assertTrue(runner.contains("for (round in 1..SideQuestion.MAX_ROUNDS)"))
        assertTrue(runner.contains("if (lastRound) working += ChatMessage(role = Role.USER, text = SideQuestion.ROUND_LIMIT_NOTE)"))
        assertTrue(runner.contains("call to if (lastRound) ToolResult(false, SideQuestion.ROUND_LIMIT_NOTE)"))
    }

    @Test
    fun readOnlyGatingOrderIsUnchanged() {
        val runner = source("SideQuestionRunner.kt")
        val gates = listOf(
            "failureLoop.blockedAttempt(signature, allowReadOnlyRecovery = true)",
            "val scoped = context.registry.get(call.name)",
            "if (!allows(scoped)) return ToolResult(false, refusal(call.name))",
            "if (runConfig?.denies(tool) == true)",
            "if (permission != \"allow\" || context.permissionMode == PermissionMode.CONFIRM_ALL)",
            "val route = try { WorkspaceToolRouting.route(tool, args, context.workspace",
            "val result = try { tool.execute(args, toolContext) }",
            "val cleaned = result.redacted()",
        )
        var at = -1
        for (gate in gates) {
            val next = runner.indexOf(gate)
            assertTrue(gate, next > at)
            at = next
        }
        // Chat research tools run unscoped; everything else stays scoped.
        assertTrue(runner.contains(
            "if (call.name == \"web_search\" || call.name == \"web_fetch\") host.registry.get(call.name) ?: scoped else scoped"))
    }
}
