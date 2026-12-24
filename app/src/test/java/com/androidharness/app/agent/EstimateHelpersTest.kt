package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the estimate/options/memory helpers extracted verbatim from
 * AgentEngine into EstimateHelpers: estimate numbers feed compaction
 * economics, so the math, the empty-answer wording, and the option
 * extraction must not drift with the move. AgentEngine keeps identical
 * private delegates; call sites are unchanged.
 */
class EstimateHelpersTest {

    @Test
    fun emptyAnswerReasonBranches() {
        assertNull(EstimateHelpers.emptyAnswerReason("answer", "thinking", "length", 10))
        assertEquals(
            "Model reached the output limit while reasoning. Increase the output limit or lower thinking, then retry.",
            EstimateHelpers.emptyAnswerReason("", "thinking", "max_tokens"))
        assertEquals(
            "Model stopped after reasoning without producing an answer.",
            EstimateHelpers.emptyAnswerReason(" ", null, "stop", reasoningTokens = 5))
        assertEquals(
            "Model hit the token limit before producing output.",
            EstimateHelpers.emptyAnswerReason("", "", "LENGTH"))
        assertEquals(
            "Model returned no output at all: the model may be down, rate-limited, or incompatible.",
            EstimateHelpers.emptyAnswerReason("", null, null))
    }

    @Test
    fun estimateContextMathIsUnchanged() {
        val empty = EstimateHelpers.estimateContext(emptyList(), "", emptyList())
        assertEquals(0L, empty.serializedChars)
        assertEquals(0, empty.messagesTokens)
        assertEquals(0, empty.systemTokens)
        assertEquals(0, empty.toolsTokens)
        assertEquals(256, empty.total)

        // 400 system chars at the default ratio, split wholly to system.
        val systemOnly = EstimateHelpers.estimateContext(emptyList(), "x".repeat(400), emptyList())
        assertEquals(400L, systemOnly.serializedChars)
        assertEquals(0, systemOnly.messagesTokens)
        assertEquals(0, systemOnly.toolsTokens)
        assertEquals(systemOnly.total - 256, systemOnly.systemTokens)
        assertTrue(systemOnly.systemTokens > 0)
    }

    @Test
    fun extractOptionsNeedsTwoTrailingBullets() {
        val (question, options) = EstimateHelpers.extractOptionsFromQuestion(
            "Ship it?\n- Yes\n- No")
        assertEquals("Ship it?", question)
        assertEquals(listOf("Yes", "No"), options)

        val (single, none) = EstimateHelpers.extractOptionsFromQuestion("Ship it?\n- Yes")
        assertEquals("Ship it?\n- Yes", single)
        assertTrue(none.isEmpty())

        val (_, numbered) = EstimateHelpers.extractOptionsFromQuestion(
            "Pick:\n1. One\n2) Two\n3. Three")
        assertEquals(listOf("One", "Two", "Three"), numbered)
    }

    @Test
    fun memoryHelpersAreUnchanged() {
        val history = listOf(
            ChatMessage(Role.USER, "first"),
            ChatMessage(Role.ASSISTANT, "reply"),
            ChatMessage(Role.USER, "second"),
            ChatMessage(Role.USER, "third"),
            ChatMessage(Role.USER, "fourth"),
        )
        assertEquals("second\nthird\nfourth", EstimateHelpers.recentMemoryQuery(history))
        assertEquals(42, EstimateHelpers.estimateMemoryChars("s1", mapOf("s1" to 42)))
        assertEquals(
            com.androidharness.app.data.MemoryPrompt.MAX_CHARS,
            EstimateHelpers.estimateMemoryChars("missing", emptyMap()))
        assertEquals(
            com.androidharness.app.data.MemoryPrompt.MAX_CHARS,
            EstimateHelpers.estimateMemoryChars(null, mapOf("s1" to 42)))
    }

    @Test
    fun markSilentWriteGatingIsUnchanged() = runBlocking {
        val write = ToolSchema("write_file", "w", buildJsonObject {})
        val read = ToolSchema("read_file", "r", buildJsonObject {})
        val marked = mutableListOf<String>()
        val mark: suspend (String) -> Unit = { marked += it }

        EstimateHelpers.markSilentWrite("k1", "", "thinking", null, listOf(write), mark)
        assertEquals(listOf("k1"), marked)
        // Visible text, no thinking, no write tool, non-stall failure: no mark.
        EstimateHelpers.markSilentWrite("k2", "text", "thinking", null, listOf(write), mark)
        EstimateHelpers.markSilentWrite("k3", "", "", null, listOf(write), mark)
        EstimateHelpers.markSilentWrite("k4", "", "thinking", null, listOf(read), mark)
        EstimateHelpers.markSilentWrite("k5", "", "thinking", "HTTP 500", listOf(write), mark)
        assertEquals(listOf("k1"), marked)
    }

    @Test
    fun engineDelegatesAndHelpersHoldTheBodies() {
        val engine = File("src/main/java/com/androidharness/app/agent/AgentEngine.kt").readText()
        val helpers = File("src/main/java/com/androidharness/app/agent/EstimateHelpers.kt").readText()
        for (delegate in listOf(
            "EstimateHelpers.markSilentWrite(key, text, thinking, failure, tools, markBufferedToolCalls)",
            "EstimateHelpers.emptyAnswerReason(text, thinking, finishReason, reasoningTokens)",
            "EstimateHelpers.estimateContext(",
            "EstimateHelpers.estimateMemoryChars(sessionId, memoryBudgets)",
            "EstimateHelpers.recentMemoryQuery(history)",
        )) assertTrue(delegate, engine.contains(delegate))
        // Bodies moved out; estimateFor (many private dependencies) stayed.
        assertFalse(engine.contains("Model stopped after reasoning"))
        assertFalse(engine.contains("OPTION_BULLET"))
        // Option extraction's one caller is the guard's ask_user path; the
        // engine delegate was removed when performWithPermission moved out,
        // and the guard must not regrow its own copy.
        val guard = File("src/main/java/com/androidharness/app/agent/ToolExecutionGuard.kt").readText()
        assertTrue(guard.contains("EstimateHelpers.extractOptionsFromQuestion(rawQuestion)"))
        assertFalse(guard.contains("OPTION_BULLET"))
        assertTrue(engine.contains("suspend fun estimateFor("))
        for (literal in listOf(
            "internal object EstimateHelpers",
            "AgentEngine.IMAGE_ESTIMATE_TOKENS",
            "val total = ContextEstimator.estimate(",
            "serializedChars, imageTokens, ratio, anchor, anchorKey) + 256",
            "opts.take(8)",
            ".takeLast(3).joinToString(\"\\n\") { it.text.take(2_000) }",
        )) assertTrue(literal, helpers.contains(literal))
    }
}
