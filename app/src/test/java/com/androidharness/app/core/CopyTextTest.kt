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

    @Test fun wholeTurnIncludesUserThinkAssistantToolsFull() {
        val call = ToolCallData("1", "search", "{\"q\":\"x\"}")
        val messages = listOf(
            ChatMessage(Role.USER, text = "Question"),
            ChatMessage(Role.ASSISTANT, text = "Working", thinking = "Plan <deep>", toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, text = "Found & kept", toolCallId = "1"),
            ChatMessage(Role.ASSISTANT, text = "Final answer"),
        )
        val results = mapOf("1" to messages[2])
        val md = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, CopyText.Format.MARKDOWN)
        assertTrue(md.contains("## User")); assertTrue(md.contains("Question"))
        assertTrue(md.contains("Plan <deep>")); assertTrue(md.contains("Working"))
        assertTrue(md.contains("Tool call: search")); assertTrue(md.contains("Found & kept"))
        assertTrue(md.contains("Final answer"))
        val xml = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, CopyText.Format.XML)
        assertTrue(xml.contains("<think>")); assertTrue(xml.contains("Plan &lt;deep&gt;"))
        assertTrue(xml.contains("<tool_call name=\"search\">")); assertTrue(xml.contains("Found &amp; kept"))
        val plain = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, CopyText.Format.PLAIN)
        assertTrue(plain.contains("Thoughts")); assertTrue(plain.contains("Final answer"))
    }

    @Test fun turnScopesFilter() {
        val call = ToolCallData("1", "search", "{}")
        val messages = listOf(
            ChatMessage(Role.USER, text = "Question"),
            ChatMessage(Role.ASSISTANT, text = "Working", thinking = "Plan", toolCalls = listOf(call)),
            ChatMessage(Role.ASSISTANT, text = "Final"),
        )
        val results = mapOf("1" to ChatMessage(Role.TOOL, text = "Found", toolCallId = "1"))
        val all = CopyText.turn(messages, results, CopyText.Scope.ALL_ASSISTANT, CopyText.Format.MARKDOWN)
        assertTrue(all.contains("Working")); assertTrue(all.contains("Final"))
        assertTrue(!all.contains("Question")); assertTrue(!all.contains("Plan")); assertTrue(!all.contains("Found"))
        val activity = CopyText.turn(messages, results, CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS, CopyText.Format.MARKDOWN)
        assertTrue(activity.contains("Plan")); assertTrue(activity.contains("Working")); assertTrue(activity.contains("Found"))
        assertTrue(!activity.contains("Final")); assertTrue(!activity.contains("Question"))
        val pair = CopyText.turn(messages, results, CopyText.Scope.USER_ASSISTANT, CopyText.Format.MARKDOWN)
        assertTrue(pair.contains("Question")); assertTrue(pair.contains("Final"))
        assertTrue(!pair.contains("Plan")); assertTrue(!pair.contains("Found"))
        val one = CopyText.turn(messages, results, CopyText.Scope.MESSAGE, CopyText.Format.XML, messages[1])
        assertTrue(one.contains("<think>")); assertTrue(one.contains("Working")); assertTrue(!one.contains("Final"))
    }
}
