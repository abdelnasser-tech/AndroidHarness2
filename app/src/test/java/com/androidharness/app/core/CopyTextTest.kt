package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CopyTextTest {
    @Test fun codeMarkdownUsesLongerFence() {
        assertEquals("````kotlin\nval s = \"```\"\n````", CopyText.codeMarkdown("val s = \"```\"\n", "kotlin"))
    }

    @Test fun tableMarkdownEscapesPipes() {
        assertEquals("| A | B |\n| --- | --- |\n| x\\|y | z |", CopyText.tableMarkdown(listOf(listOf("A", "B"), listOf("x|y", "z"))))
    }

    @Test fun toolBothIncludesCallAndResult() {
        val text = CopyText.toolBoth("read_file", "{\"path\":\"a\"}", "contents")
        assertTrue(text.contains("Tool call: read_file"))
        assertTrue(text.contains("Tool result: read_file"))
        assertTrue(text.contains("contents"))
    }

    @Test fun activityIncludesThoughtsTextAndTools() {
        val call = ToolCallData("1", "search", "{}")
        val message = ChatMessage(Role.ASSISTANT, text = "Done", thinking = "Plan", toolCalls = listOf(call))
        val result = ChatMessage(Role.TOOL, text = "Found", toolCallId = "1")
        val text = CopyText.activity(listOf(message), mapOf("1" to result))
        assertTrue(text.contains("Thoughts\nPlan"))
        assertTrue(text.contains("Done"))
        assertTrue(text.contains("Found"))
    }

    @Test fun plainMarkdownStripsMarkupKeepsCode() {
        val text = CopyText.plainMarkdown("# Title\n\n**Bold** [link](https://example.com)\n\n```kotlin\nval x = 1\n```")
        assertEquals("Title\n\nBold link (https://example.com)\n\nval x = 1", text)
    }

    @Test fun xmlSourceEscapesMarkup() {
        assertEquals("<message role=\"assistant\">\nA &amp; &lt;B&gt;\n</message>", CopyText.xmlSource("assistant", "A & <B>"))
    }

    @Test fun clipboardCapsBinderRisk() {
        assertEquals(CopyText.MAX_CLIPBOARD_CHARS, CopyText.clipboard("x".repeat(CopyText.MAX_CLIPBOARD_CHARS + 10)).length)
    }
}
