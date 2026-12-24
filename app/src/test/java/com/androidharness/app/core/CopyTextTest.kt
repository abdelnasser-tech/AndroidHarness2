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

    @Test fun wholeTurnXmlLongTurnOverClipboardCapKeepsEverything() {
        val big = "x".repeat(150_000)
        val messages = mutableListOf(ChatMessage(Role.USER, text = "Question $big"))
        val results = mutableMapOf<String, ChatMessage?>()
        repeat(3) { i ->
            val call = ToolCallData("c$i", "shell", "{\"cmd\":\"$big\"}")
            messages += ChatMessage(Role.ASSISTANT, text = "Step $i $big", thinking = "Think $i $big", toolCalls = listOf(call))
            val result = ChatMessage(Role.TOOL, text = "Result $i $big", toolCallId = "c$i")
            messages += result
            results["c$i"] = result
        }
        messages += ChatMessage(Role.TOOL, text = "Orphan result kept", toolCallId = "missing", toolName = "shell")
        messages += ChatMessage(Role.ASSISTANT, text = "Final $big")
        val xml = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, CopyText.Format.XML)
        assertTrue(xml.length > CopyText.MAX_CLIPBOARD_CHARS)
        assertTrue(CopyText.needsFile(xml))
        assertTrue(xml.contains("Question")); assertTrue(xml.contains("Think 0"))
        assertTrue(xml.contains("Step 2")); assertTrue(xml.contains("Result 2"))
        assertTrue(xml.contains("Orphan result kept")); assertTrue(xml.contains("Final"))
        assertEquals(3, Regex("<tool_call").findAll(xml).count())
        assertEquals(4, Regex("<tool_result").findAll(xml).count())
        assertTrue(xml.trimEnd().endsWith("</turn>"))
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

    private fun failsTurn(): Pair<List<ChatMessage>, Map<String, ChatMessage?>> {
        val ok = ToolCallData("1", "search", "{\"q\":\"x\"}")
        val bad = ToolCallData("2", "shell", "{\"command\":\"make test\"}")
        val messages = listOf(
            ChatMessage(Role.USER, text = "Question"),
            ChatMessage(Role.ASSISTANT, text = "Working", thinking = "Plan", toolCalls = listOf(ok, bad)),
            ChatMessage(Role.TOOL, text = "Found", toolCallId = "1", toolName = "search"),
            ChatMessage(Role.TOOL, text = "exit code: 2\nboom", toolCallId = "2", toolName = "shell", isError = true),
            ChatMessage(Role.ASSISTANT, text = "Final answer"),
        )
        return messages to mapOf("1" to messages[2], "2" to messages[3])
    }

    @Test fun onlyFailsKeepsFailedToolDropsEverythingElse() {
        val (messages, results) = failsTurn()
        val md = CopyText.turn(messages, results, CopyText.Scope.ONLY_FAILS, CopyText.Format.MARKDOWN)
        assertTrue(md.contains("### Failed tool call: shell"))
        assertTrue(md.contains("make test"))
        assertTrue(md.contains("### Tool error: shell"))
        assertTrue(md.contains("boom"))
        assertTrue(!md.contains("Question")); assertTrue(!md.contains("Plan"))
        assertTrue(!md.contains("Working")); assertTrue(!md.contains("Final answer"))
        assertTrue(!md.contains("search")); assertTrue(!md.contains("Found"))
        // Result present in both the turn list and the results map counts once.
        assertEquals(1, Regex("Tool error: shell").findAll(md).count())
        val plain = CopyText.turn(messages, results, CopyText.Scope.ONLY_FAILS, CopyText.Format.PLAIN)
        assertTrue(plain.contains("Failed tool call: shell"))
        assertTrue(plain.contains("Tool error: shell"))
        assertTrue(!plain.contains("###"))
    }

    @Test fun onlyFailsXmlEscapesAndMarksFailures() {
        val call = ToolCallData("1", "shell", "{\"command\":\"echo <hi>\"}")
        val messages = listOf(
            ChatMessage(Role.ASSISTANT, text = "Working", toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, text = "failed & <broken>", toolCallId = "1", toolName = "shell", isError = true),
        )
        val xml = CopyText.turn(messages, mapOf("1" to messages[1]),
            CopyText.Scope.ONLY_FAILS, CopyText.Format.XML)
        assertTrue(xml.startsWith("<turn scope=\"only_fails\">"))
        assertTrue(xml.contains("<tool_call name=\"shell\" failed=\"true\">"))
        assertTrue(xml.contains("echo &lt;hi&gt;"))
        assertTrue(xml.contains("<tool_result name=\"shell\" is_error=\"true\">"))
        assertTrue(xml.contains("failed &amp; &lt;broken&gt;"))
        assertTrue(xml.trimEnd().endsWith("</turn>"))
    }

    @Test fun onlyFailsUsesExitCodeWhenErrorFlagClear() {
        fun turnWith(name: String, output: String): String {
            val call = ToolCallData("1", name, "{}")
            val messages = listOf(
                ChatMessage(Role.ASSISTANT, text = "Working", toolCalls = listOf(call)),
                ChatMessage(Role.TOOL, text = output, toolCallId = "1", toolName = name),
            )
            return CopyText.turn(messages, mapOf("1" to messages[1]),
                CopyText.Scope.ONLY_FAILS, CopyText.Format.PLAIN)
        }
        assertTrue(turnWith("shell", "exit code: 1\nnope").contains("nope"))
        assertTrue(turnWith("shell", "exit code: killed (timeout)\npartial").contains("partial"))
        assertTrue(turnWith("git_commit", "rejected\nexit code: 128").contains("rejected"))
        assertEquals("", turnWith("shell", "exit code: 0\nfine"))
        // A non-shell tool merely quoting an exit code line is not a failure.
        assertEquals("", turnWith("read_file", "exit code: 1"))
    }

    @Test fun onlyFailsIncludesErrorSegmentsAndOrphanResults() {
        val messages = listOf(
            ChatMessage(Role.USER, text = "Question"),
            ChatMessage(Role.ASSISTANT, text = "Provider blew up", isError = true),
            ChatMessage(Role.SYSTEM, text = "Policy blocked the run", isError = true),
            ChatMessage(Role.SYSTEM, text = "Compaction summary"),
            ChatMessage(Role.TOOL, text = "orphan failure", toolCallId = "gone",
                toolName = "fetch", isError = true),
            ChatMessage(Role.ASSISTANT, text = "Recovered"),
        )
        val plain = CopyText.turn(messages, emptyMap(), CopyText.Scope.ONLY_FAILS, CopyText.Format.PLAIN)
        assertTrue(plain.contains("Error\nProvider blew up"))
        assertTrue(plain.contains("Error\nPolicy blocked the run"))
        assertTrue(plain.contains("Tool error: fetch"))
        assertTrue(plain.contains("orphan failure"))
        assertTrue(!plain.contains("Question")); assertTrue(!plain.contains("Compaction summary"))
        assertTrue(!plain.contains("Recovered"))
        val xml = CopyText.turn(messages, emptyMap(), CopyText.Scope.ONLY_FAILS, CopyText.Format.XML)
        assertTrue(xml.contains("<error role=\"assistant\">"))
        assertTrue(xml.contains("<error role=\"system\">"))
    }

    @Test fun onlyFailsEmptyWhenNothingFailed() {
        val (messages, _) = failsTurn()
        val clean = messages.map { if (it.isError) it.copy(isError = false, text = "exit code: 0\nok") else it }
        val results = mapOf("1" to clean[2], "2" to clean[3])
        CopyText.Format.entries.forEach { format ->
            assertEquals("", CopyText.turn(clean, results, CopyText.Scope.ONLY_FAILS, format))
        }
        assertEquals("", CopyText.turn(emptyList(), emptyMap(),
            CopyText.Scope.ONLY_FAILS, CopyText.Format.MARKDOWN))
    }

    @Test fun onlyFailsRedactsSecretsInArgsAndOutput() {
        val secret = "sk-abcdefghij1234567890"
        val call = ToolCallData("1", "shell", "{\"command\":\"curl -H 'key: $secret'\"}")
        val messages = listOf(
            ChatMessage(Role.ASSISTANT, text = "Working", toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, text = "auth failed for $secret", toolCallId = "1",
                toolName = "shell", isError = true),
        )
        CopyText.Format.entries.forEach { format ->
            val text = CopyText.turn(messages, mapOf("1" to messages[1]),
                CopyText.Scope.ONLY_FAILS, format)
            assertTrue(!text.contains(secret))
            assertTrue(text.contains("[redacted]"))
        }
    }

    @Test fun onlyFailsSummarizesHugeArgs() {
        val call = ToolCallData("1", "write_file", "{\"content\":\"" + "x".repeat(5_000) + "\"}")
        val messages = listOf(
            ChatMessage(Role.ASSISTANT, text = "Working", toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, text = "disk full", toolCallId = "1",
                toolName = "write_file", isError = true),
        )
        val plain = CopyText.turn(messages, mapOf("1" to messages[1]),
            CopyText.Scope.ONLY_FAILS, CopyText.Format.PLAIN)
        assertTrue(plain.contains("args truncated"))
        assertTrue(plain.contains("disk full"))
        assertTrue(plain.length < 3_000)
    }
}
