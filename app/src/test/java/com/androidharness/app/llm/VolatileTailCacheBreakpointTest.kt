package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Volatile tail must never carry an Anthropic cache breakpoint. */
class VolatileTailCacheBreakpointTest {

    private val provider = AnthropicProvider(
        client = okhttp3.OkHttpClient(),
        json = Json { ignoreUnknownKeys = true },
    )

    private fun tail(text: String = "<harness-context>memory</harness-context>") =
        ChatMessage(role = Role.USER, text = text, ephemeral = true)

    private fun markedBlocks(msg: kotlinx.serialization.json.JsonObject): List<Int> {
        val content = msg["content"] ?: return emptyList()
        return if (content is kotlinx.serialization.json.JsonArray)
            content.indices.filter { i ->
                (content[i] as? kotlinx.serialization.json.JsonObject)?.containsKey("cache_control") == true
            } else emptyList()
    }

    @Test
    fun `tail merges into preceding user turn and breakpoint skips it`() {
        val messages = listOf(
            ChatMessage(Role.USER, "first"),
            ChatMessage(Role.ASSISTANT, "answer"),
            ChatMessage(Role.USER, "second"),
            tail(),
        )
        val serialized = provider.serializeMessages(messages)
        assertEquals(3, serialized.size)
        val marked = provider.applyCacheBreakpoints(serialized, tailMergedLastBlocks = 1)
        val blocks = marked.last()["content"]!!.jsonArray
        assertEquals(2, blocks.size)
        assertEquals("second", blocks[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertTrue(blocks[0].jsonObject.containsKey("cache_control"))
        assertFalse(blocks[1].jsonObject.containsKey("cache_control"))
    }

    @Test
    fun `standalone tail after assistant gets no breakpoint`() {
        val messages = listOf(
            ChatMessage(Role.USER, "first"),
            ChatMessage(Role.ASSISTANT, "answer"),
            tail(),
        )
        val serialized = provider.serializeMessages(messages)
        assertEquals(3, serialized.size)
        val marked = provider.applyCacheBreakpoints(serialized, ephemeralTailCount = 1)
        assertFalse(marked.last().toString().contains("cache_control"))
        assertTrue(marked[0].toString().contains("cache_control"))
    }

    @Test
    fun `tail after tool result anchors on tool result block`() {
        val messages = listOf(
            ChatMessage(Role.USER, "first"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(
                com.androidharness.app.core.ToolCallData("t1", "read_file", "{}"))),
            ChatMessage(Role.TOOL, "ok", toolCallId = "t1"),
            tail(),
        )
        val serialized = provider.serializeMessages(messages)
        val marked = provider.applyCacheBreakpoints(serialized, tailMergedLastBlocks = 1)
        val blocks = marked.last()["content"]!!.jsonArray
        assertEquals(listOf(0), markedBlocks(marked.last()))
        assertEquals("tool_result", blocks[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(blocks[1].jsonObject.containsKey("cache_control"))
    }

    @Test
    fun `stable prefix bytes unchanged when only tail changes`() {
        val base = listOf(ChatMessage(Role.USER, "first"), ChatMessage(Role.ASSISTANT, "a"),
            ChatMessage(Role.USER, "second"))
        val one = provider.serializeMessages(base + tail("memory v1"))
        val two = provider.serializeMessages(base + tail("memory v2 changed"))
        assertEquals(one.dropLast(1).toString(), two.dropLast(1).toString())
        val lastOne = one.last()["content"]!!.jsonArray
        val lastTwo = two.last()["content"]!!.jsonArray
        assertEquals(lastOne[0].toString(), lastTwo[0].toString())
    }
}
