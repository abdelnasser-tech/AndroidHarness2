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

    @Test fun `system and blank notices between calls and results do not break the exchange`() {
        val notice = ChatMessage(role = Role.SYSTEM, text = "[Context compacted: earlier messages were summarized]")
        val messages = listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"), call("b"))),
            notice,
            result("b"),
            ChatMessage(role = Role.SYSTEM, text = "  "),
            ChatMessage(role = Role.USER, text = ""),
            result("a"),
            ChatMessage(role = Role.USER, text = "next"),
        )
        val out = CompatHistory.normalize(messages)
        // Structured exchange first, results in call order, the notice
        // after it, blanks dropped, then the real user turn.
        assertEquals(listOf("a", "b"), out.drop(1).take(2).map { it.toolCallId })
        assertEquals(notice, out[3])
        assertEquals("next", out[4].text)
        assertEquals(5, out.size)
    }

    @Test fun `ephemeral insertion between call and result is held after the exchange`() {
        val tail = ChatMessage(role = Role.USER, text = "<harness-context>todo</harness-context>", ephemeral = true)
        val out = CompatHistory.normalize(listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"))), tail, result("a")))
        assertEquals(listOf("a"), out.drop(1).take(1).map { it.toolCallId })
        assertEquals(tail, out.last())
    }

    @Test fun `results are never pulled across a real user message`() {
        val notice = ChatMessage(role = Role.SYSTEM, text = "notice")
        val out = CompatHistory.normalize(listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"), call("b"))),
            notice, result("a"),
            ChatMessage(role = Role.USER, text = "stop, do this instead"),
            result("b"),
        ))
        // The exchange downgrades with only the result before the user
        // turn; the notice follows it, then the user turn, then the late
        // result as recorded text. Nothing crosses the user message.
        assertTrue(out.all { it.toolCalls.isEmpty() && it.role != Role.TOOL })
        assertTrue(out[0].text.contains("result-a")); assertFalse(out[0].text.contains("result-b"))
        assertEquals(notice, out[1])
        assertEquals("stop, do this instead", out[2].text)
        assertTrue(out[3].text.contains("result-b"))
    }

    @Test fun `foreign and duplicate results held while waiting become recorded text after a valid exchange`() {
        val out = CompatHistory.normalize(listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"), call("b"))),
            result("x"), result("a"), result("a"), result("b"),
            ChatMessage(role = Role.SYSTEM, text = "after"),
            result("y"),
        ))
        assertEquals(listOf("a", "b"), out.drop(1).take(2).map { it.toolCallId })
        assertTrue(out[3].text.contains("result-x")); assertEquals(Role.USER, out[3].role)
        assertTrue(out[4].text.contains("result-a")); assertEquals(Role.USER, out[4].role)
        // Trailing notice and orphan after the complete exchange were
        // not pulled into it and keep their order.
        assertEquals("after", out[5].text)
        assertTrue(out[6].text.contains("result-y"))
    }

    @Test fun `notice after a complete exchange keeps its exact place`() {
        val notice = ChatMessage(role = Role.SYSTEM, text = "notice")
        val messages = listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(call("a"))),
            result("a"), notice, result("orphan"))
        val out = CompatHistory.normalize(messages)
        assertEquals(notice, out[2])
        assertTrue(out[3].text.contains("result-orphan"))
        assertEquals(1, out.count { it.toolCalls.isNotEmpty() })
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
