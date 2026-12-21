package com.androidharness.app.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the Anthropic prompt-cache breakpoint strategy: a rolling marker on
 * the final message (cache write each turn -> cache read next turn) plus a
 * stable anchor on the first user message, never exceeding one breakpoint per
 * message and never touching thinking blocks.
 */
class AnthropicCacheBreakpointsTest {

    private val provider = AnthropicProvider(
        client = okhttp3.OkHttpClient(),
        json = Json { ignoreUnknownKeys = true },
    )

    private fun parse(json: String): JsonObject =
        provider::class.java.classLoader.let { Json.parseToJsonElement(json).jsonObject }

    private fun userMessage(text: String): JsonObject = parse(
        """{"role":"user","content":"$text"}"""
    )

    private fun toolResultMessage(): JsonObject = parse(
        """{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}"""
    )

    private fun assistantWithToolUse(): JsonObject = parse(
        """{"role":"assistant","content":[{"type":"text","text":"let me check"},
           {"type":"tool_use","id":"t1","name":"read_file","input":{"path":"a.py"}}]}"""
    )

    private fun countBreakpoints(msg: JsonObject): Int {
        val content = msg["content"] ?: return 0
        return when (content) {
            is kotlinx.serialization.json.JsonArray -> content.count { el ->
                el is JsonObject && el.containsKey("cache_control")
            }
            else -> if (msg.containsKey("cache_control")) 1 else 0
        }
    }

    private fun hasBreakpoint(msg: JsonObject): Boolean {
        val content = msg["content"] ?: return false
        return when (content) {
            is kotlinx.serialization.json.JsonArray ->
                content.any { el -> el is JsonObject && el.containsKey("cache_control") }
            else -> msg.containsKey("cache_control")
        }
    }

    @Test
    fun `rolling breakpoint lands on last message and anchor on first user message`() {
        val messages = listOf(
            userMessage("first user turn"),
            assistantWithToolUse(),
            toolResultMessage(),
            assistantWithToolUse(),
            toolResultMessage(),
        )

        val marked = provider.applyCacheBreakpoints(messages)

        assertEquals(5, marked.size)
        // exactly two marked messages: first user + last
        assertEquals(2, marked.count(::hasBreakpoint))
        assertTrue(hasBreakpoint(marked[0]))
        assertFalse(hasBreakpoint(marked[1]))
        assertFalse(hasBreakpoint(marked[2]))
        assertFalse(hasBreakpoint(marked[3]))
        assertTrue(hasBreakpoint(marked[4]))
        // at most one breakpoint per message (Anthropic caps 4 per request;
        // system + tools already carry two)
        assertTrue(marked.all { countBreakpoints(it) <= 1 })
    }

    @Test
    fun `prefix is byte-stable when one message is appended`() {
        val base = listOf(userMessage("hi"), assistantWithToolUse(), toolResultMessage())
        val turn1 = provider.applyCacheBreakpoints(base)
        val turn2 = provider.applyCacheBreakpoints(base + userMessage("next turn"))

        // Turn 1: tool result is last -> carries the rolling breakpoint.
        assertTrue(hasBreakpoint(turn1[2]))

        // Turn 2: the breakpoint rolls to the new last message, and the old
        // last message reverts to EXACTLY its original bytes (content is
        // untouched; cache_control markers are not part of the cached prefix).
        assertEquals(base[2].toString(), turn2[2].toString())
        assertFalse(hasBreakpoint(turn2[2]))
        assertTrue(hasBreakpoint(turn2[3]))
        // anchor + new rolling = 2
        assertEquals(2, turn2.count(::hasBreakpoint))
    }

    @Test
    fun `single message conversation gets exactly one breakpoint`() {
        val marked = provider.applyCacheBreakpoints(listOf(userMessage("hello")))
        assertEquals(1, marked.count(::hasBreakpoint))
    }

    @Test
    fun `empty conversation is a no-op`() {
        assertTrue(provider.applyCacheBreakpoints(emptyList()).isEmpty())
    }

    @Test
    fun `string content is promoted to a marked text block`() {
        val marked = provider.withCacheBreakpoint(userMessage("plain"))
        val content = marked["content"]!!.jsonArray
        assertEquals(1, content.size)
        val block = content[0].jsonObject
        assertEquals("text", block["type"]!!.jsonPrimitive.content)
        assertEquals("ephemeral", block["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("plain", block["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `breakpoint anchors on last non-thinking block`() {
        val msg = parse(
            """{"role":"assistant","content":[
                 {"type":"thinking","thinking":"hmm"},
                 {"type":"text","text":"answer"},
                 {"type":"redacted_thinking","data":"x"}
               ]}"""
        )
        val marked = provider.withCacheBreakpoint(msg)
        val blocks = marked["content"]!!.jsonArray
        assertNull(blocks[0].jsonObject["cache_control"])          // thinking
        assertNotNull(blocks[1].jsonObject["cache_control"])       // text
        assertNull(blocks[2].jsonObject["cache_control"])          // redacted_thinking
    }

    @Test
    fun `assistant tool_use trailing block can carry the breakpoint`() {
        val marked = provider.withCacheBreakpoint(assistantWithToolUse())
        val blocks = marked["content"]!!.jsonArray
        assertNull(blocks[0].jsonObject["cache_control"])
        assertNotNull(blocks[1].jsonObject["cache_control"])
    }

    @Test
    fun `tool result with image serializes image block in tool_result`() {
        val toolMsg = com.androidharness.app.core.ChatMessage(
            role = com.androidharness.app.core.Role.TOOL,
            text = "screenshot taken",
            toolCallId = "call_123",
            imageData = listOf(com.androidharness.app.core.ImageData("image/png", "base64bytes")),
        )
        val serialized = provider.serializeMessages(listOf(toolMsg))
        assertEquals(1, serialized.size)
        val userContent = serialized[0]["content"]!!.jsonArray
        assertEquals(1, userContent.size)
        val toolResult = userContent[0].jsonObject
        assertEquals("tool_result", toolResult["type"]!!.jsonPrimitive.content)
        assertEquals("call_123", toolResult["tool_use_id"]!!.jsonPrimitive.content)
        val parts = toolResult["content"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals("text", parts[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("image", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("base64", parts[1].jsonObject["source"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `thinking-only last message walks rolling breakpoint back`() {
        val thinkingOnly = parse(
            """{"role":"assistant","content":[{"type":"thinking","thinking":"hmm"}]}"""
        )
        val marked = provider.applyCacheBreakpoints(
            listOf(userMessage("first"), toolResultMessage(), thinkingOnly))
        assertTrue(hasBreakpoint(marked[0]))
        assertTrue(hasBreakpoint(marked[1]))
        assertFalse(hasBreakpoint(marked[2]))
    }

    @Test
    fun `anchor skips compaction note serialized as user`() {
        val note = userMessage("[Auto-compacted context: summary of the earlier conversation] stuff")
        val marked = provider.applyCacheBreakpoints(
            listOf(note, userMessage("real first"), toolResultMessage()))
        assertFalse(hasBreakpoint(marked[0]))
        assertTrue(hasBreakpoint(marked[1]))
        assertTrue(hasBreakpoint(marked[2]))
    }

    @Test
    fun `minimum length guard suppresses breakpoints below minimum`() {
        val marked = provider.applyCacheBreakpoints(
            listOf(userMessage("hi"), toolResultMessage()),
            minPrefixTokens = 4096, prefixTokensBeforeMessages = 0)
        assertEquals(0, marked.count(::hasBreakpoint))
        val allowed = provider.applyCacheBreakpoints(
            listOf(userMessage("hi"), toolResultMessage()),
            minPrefixTokens = 4096, prefixTokensBeforeMessages = 5000)
        assertEquals(2, allowed.count(::hasBreakpoint))
    }

    @Test
    fun `one hour ttl only on anchor and exact anthropic host`() {
        val marked = provider.applyCacheBreakpoints(
            listOf(userMessage("first"), toolResultMessage()), anchorTtl1h = true)
        val anchorCc = marked[0]["content"]!!.jsonArray[0].jsonObject["cache_control"]!!.jsonObject
        assertEquals("1h", anchorCc["ttl"]!!.jsonPrimitive.content)
        val rollingCc = marked[1]["content"]!!.jsonArray[0].jsonObject["cache_control"]!!.jsonObject
        assertNull(rollingCc["ttl"])
        assertTrue(provider.supportsOneHourTtl(ProviderConfig(
            "a", "A", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6")))
        assertFalse(provider.supportsOneHourTtl(ProviderConfig(
            "a", "A", ProviderType.ANTHROPIC, "https://gateway.example.com", "claude-sonnet-4-6")))
        assertFalse(provider.supportsOneHourTtl(ProviderConfig(
            "a", "A", ProviderType.ANTHROPIC, "https://api.anthropic.com", "deepseek-v4")))
    }

    @Test
    fun `minimum cacheable tokens by model`() {
        assertEquals(512, provider.minCacheableTokens("claude-opus-5"))
        assertEquals(1024, provider.minCacheableTokens("claude-sonnet-4-6"))
        assertEquals(2048, provider.minCacheableTokens("claude-opus-4-7"))
        assertEquals(4096, provider.minCacheableTokens("claude-haiku-4-5"))
        assertEquals(4096, provider.minCacheableTokens("unknown-model"))
    }

    private fun longHistory(blocks: Int): List<JsonObject> =
        (0 until blocks).map { i ->
            if (i % 2 == 0) userMessage("turn $i with some text")
            else parse("""{"role":"assistant","content":[{"type":"text","text":"reply $i"}]}""")
        }

    @Test
    fun `intermediate breakpoint bridges a 20 plus block gap within budget`() {
        val messages = longHistory(30)
        // Tools + system already spent 2 of 4: messages get rolling +
        // intermediate, and the first-user anchor is dropped.
        val marked = provider.applyCacheBreakpoints(messages, reservedBreakpoints = 2)
        val markedIndices = marked.indices.filter { hasBreakpoint(marked[it]) }
        assertEquals(2, markedIndices.size)
        assertEquals(messages.lastIndex, markedIndices.last())
        assertFalse(hasBreakpoint(marked[0]))
        // Intermediate sits 19 positions behind the rolling breakpoint,
        // so its 20-position lookback window touches the rolling one.
        assertEquals(messages.lastIndex - 19, markedIndices.first())
        assertTrue(marked.all { countBreakpoints(it) <= 1 })
    }

    @Test
    fun `anchor survives when budget allows rolling intermediate and anchor`() {
        val messages = longHistory(30)
        val marked = provider.applyCacheBreakpoints(messages, reservedBreakpoints = 1)
        val markedIndices = marked.indices.filter { hasBreakpoint(marked[it]) }
        assertEquals(listOf(0, messages.lastIndex - 19, messages.lastIndex), markedIndices)
        // No reserved markers: two intermediates chain back, total 4.
        val long = longHistory(57)
        val markedLong = provider.applyCacheBreakpoints(long, reservedBreakpoints = 0)
        val longIndices = markedLong.indices.filter { hasBreakpoint(markedLong[it]) }
        assertEquals(4, longIndices.size)
        assertEquals(0, longIndices.first())
        assertEquals(long.lastIndex, longIndices.last())
        // Consecutive marks are at most 19 positions apart: each
        // lookback window reaches the previous breakpoint.
        longIndices.zipWithNext().forEach { (a, b) -> assertTrue(b - a <= 19) }
    }

    @Test
    fun `no intermediate when gap is under twenty blocks`() {
        val messages = longHistory(19)
        val marked = provider.applyCacheBreakpoints(messages, reservedBreakpoints = 2)
        assertEquals(listOf(0, messages.lastIndex),
            marked.indices.filter { hasBreakpoint(marked[it]) })
        // Exactly 20 positions from anchor to rolling is already outside
        // the lookback, so the intermediate appears.
        val twenty = longHistory(21)
        val markedTwenty = provider.applyCacheBreakpoints(twenty, reservedBreakpoints = 2)
        assertEquals(2, markedTwenty.count(::hasBreakpoint))
        assertFalse(hasBreakpoint(markedTwenty[0]))
    }

    @Test
    fun `parallel tool runs count as one lookback position`() {
        val toolUses = (0 until 25).joinToString(",") { i ->
            """{"type":"tool_use","id":"t$i","name":"read_file","input":{}}"""
        }
        val toolResults = (0 until 25).joinToString(",") { i ->
            """{"type":"tool_result","tool_use_id":"t$i","content":"ok"}"""
        }
        val messages = listOf(
            userMessage("first"),
            parse("""{"role":"assistant","content":[$toolUses]}"""),
            parse("""{"role":"user","content":[$toolResults]}"""),
            userMessage("next"),
        )
        val marked = provider.applyCacheBreakpoints(messages, reservedBreakpoints = 2)
        // 52 raw blocks but 4 lookback positions: anchor + rolling only.
        assertEquals(listOf(0, 3), marked.indices.filter { hasBreakpoint(marked[it]) })
    }

    @Test
    fun `thinking and effort change rewrites config while same setting is byte stable`() {
        val config = ProviderConfig(
            "a", "A", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-opus-4-8")
        val history = listOf(com.androidharness.app.core.ChatMessage(
            role = com.androidharness.app.core.Role.USER, text = "hi"))
        val system = "system ".repeat(600)
        fun body(level: com.androidharness.app.agent.ThinkingLevel) = provider.buildRequestBody(
            config, system, history, emptyList(),
            RequestOptions(thinking = level))
        val high = body(com.androidharness.app.agent.ThinkingLevel.HIGH)
        val highAgain = body(com.androidharness.app.agent.ThinkingLevel.HIGH)
        val low = body(com.androidharness.app.agent.ThinkingLevel.LOW)
        // Unchanged thinking/effort: identical bytes, cache preserved.
        assertEquals(high.toString(), highAgain.toString())
        // Changed effort is rendered into the request, which Anthropic
        // documents as cache-invalidating; breakpoints are still placed
        // so the new configuration writes its own cache entries.
        assertTrue(high["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content !=
            low["output_config"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertTrue(low.toString().contains("cache_control"))
    }

    @Test
    fun `blank system prompt gets no cache marker and short prompt none either`() {
        val config = ProviderConfig(
            "a", "A", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-haiku-4-5")
        val body = provider.buildRequestBody(config, "short",
            listOf(com.androidharness.app.core.ChatMessage(
                role = com.androidharness.app.core.Role.USER, text = "hi")),
            emptyList(), RequestOptions())
        assertFalse(body.toString().contains("cache_control"))
    }
}
