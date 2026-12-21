package com.androidharness.app.llm

import com.androidharness.app.core.*
import org.junit.Assert.*
import org.junit.Test

class CompatHistoryTest {
    private fun call(id: String) = ToolCallData(id, "shell", "{}")
    private fun result(id: String) = ChatMessage(role = Role.TOOL, toolCallId = id, text = "result-$id")
    @Test fun `complete parallel exchange stays structured with results in call order`() {
        val messages = listOf(ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"), call("b"))), result("b"), result("a"))
        val out = CompatHistory.normalize(messages)
        assertEquals(listOf("a", "b"), out.drop(1).map { it.toolCallId })
        assertEquals(messages.first(), out.first())
    }
    @Test fun `blank placeholders and blank system notes are dropped`() {
        val messages = listOf(
            ChatMessage(role = Role.SYSTEM, text = "  "),
            ChatMessage(role = Role.USER, text = ""),
            ChatMessage(role = Role.ASSISTANT, text = ""),
            ChatMessage(role = Role.USER, text = "real", ephemeral = true),
            ChatMessage(role = Role.USER, text = "", ephemeral = true),
        )
        assertEquals(listOf("real"), CompatHistory.normalize(messages).map { it.text })
    }
    @Test fun `downgraded exchange strips native state and preserves result images`() {
        val state = ProviderMessageState.of(
            ProviderConfig("p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "m"),
            "anthropic",
            listOf(kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("tool_use"))
                put("id", kotlinx.serialization.json.JsonPrimitive("a"))
            }),
        )
        val assistant = ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"), call("b")),
            generation = GenerationMetadata(state = state))
        val withImage = result("a").copy(imageData = listOf(ImageData("image/png", "bytes")))
        val out = CompatHistory.normalize(listOf(assistant, withImage))
        assertTrue(out.all { it.toolCalls.isEmpty() && it.role != Role.TOOL })
        assertNull(out.first().generation.state)
        assertEquals(listOf("bytes"), out.last().imageData.map { it.base64 })
        assertEquals(Role.USER, out.last().role)
    }
    @Test fun `missing duplicate and malformed calls become recorded text without changing originals`() {
        for (calls in listOf(listOf(call("a"), call("b")), listOf(call("a"), call("a")),
            listOf(call("a").copy(argumentsJson = "unfinished")))) {
            val original = listOf(ChatMessage(role = Role.ASSISTANT, toolCalls = calls), result("a"))
            val repaired = CompatHistory.normalize(original)
            assertTrue(repaired.all { it.role != Role.TOOL && it.toolCalls.isEmpty() })
            assertTrue(repaired.first().text.contains("result-a")); assertEquals(calls, original.first().toolCalls)
        }
    }
    @Test fun `orphan results and reused IDs cannot produce invalid wire history`() {
        val original = listOf(result("orphan"), ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"))), result("a"),
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"))), result("a"))
        val out = CompatHistory.normalize(original)
        assertEquals(Role.USER, out.first().role); assertEquals(1, out.count { it.toolCalls.isNotEmpty() })
        assertTrue(out.last().text.contains("result-a"))
    }

    @Test fun `image delivery envelope is updated on every wire`() {
        val original = ChatMessage(Role.TOOL,
            """{"ok":false,"image_attached":false,"error":"not_in_current_context","available_image":{"attachment_id":"img_1"}}""",
            toolCallId = "a", toolName = "zoom_chat_image",
            imageData = listOf(ImageData("image/png", "bytes")))
        val messages = listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"))), original)
        val out = CompatHistory.normalize(messages)
        assertTrue(out.last().text.contains("\"image_attached\":true"))
        assertEquals(1, out.last().imageData.size)
    }
}
