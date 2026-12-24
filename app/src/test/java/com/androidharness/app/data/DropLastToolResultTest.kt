package com.androidharness.app.data

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DropLastToolResultTest {
    private fun tool(id: String?, text: String, images: List<ImageRef> = emptyList()) =
        ChatMessage(role = Role.TOOL, text = text, id = id, toolCallId = "call-$id", images = images)

    @Test fun `newest tool result is the drop target`() {
        val messages = listOf(
            ChatMessage(role = Role.USER, text = "go", id = "u1"),
            tool("t1", "first output"),
            ChatMessage(role = Role.ASSISTANT, text = "working", id = "a1"),
            tool("t2", "filtered output"),
        )
        assertEquals("t2", lastDroppableToolResult(messages)?.id)
    }

    @Test fun `already dropped results are skipped so a second tap goes older`() {
        val messages = listOf(
            tool("t1", "older output"),
            tool("t2", DROPPED_TOOL_RESULT_TEXT),
        )
        assertEquals("t1", lastDroppableToolResult(messages)?.id)
    }

    @Test fun `placeholder still carrying images is droppable`() {
        val messages = listOf(
            tool("t1", DROPPED_TOOL_RESULT_TEXT,
                images = listOf(ImageRef(name = "shot.png", mime = "image/png"))),
        )
        assertEquals("t1", lastDroppableToolResult(messages)?.id)
    }

    @Test fun `no tool result means nothing to drop`() {
        assertNull(lastDroppableToolResult(emptyList()))
        assertNull(lastDroppableToolResult(listOf(
            ChatMessage(role = Role.USER, text = "hi", id = "u1"),
            ChatMessage(role = Role.ASSISTANT, text = "hello", id = "a1"),
            tool("t1", DROPPED_TOOL_RESULT_TEXT),
        )))
    }

    @Test fun `unpersisted tool results are not drop targets`() {
        assertNull(lastDroppableToolResult(listOf(tool(null, "in flight"))))
    }

    @Test fun `placeholder tells the model not to repeat the call`() {
        assertTrue(DROPPED_TOOL_RESULT_TEXT.contains("do not repeat the same call"))
        assertTrue(DROPPED_TOOL_RESULT_TEXT.contains("content-policy"))
    }
}
