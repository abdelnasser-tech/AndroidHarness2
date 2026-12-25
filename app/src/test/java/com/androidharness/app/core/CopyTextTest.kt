package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CopyTextTest {
    @Test fun copySheetUsesCompactGroupedGridAndFixedScroll() {
        val src = File("src/main/java/com/androidharness/app/ui/common/CopyOptions.kt").readText()
        assertTrue(src.contains("CopyGridChip"))
        assertTrue(src.contains("sheetGesturesEnabled = false"))
        assertTrue(src.contains("Modifier.weight(1f)"))
        assertTrue(!src.contains("FlowRow("))
    }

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
        assertTrue(!md.contains("Plan <deep>")); assertTrue(md.contains("Working"))
        assertTrue(!md.contains("Tool call: search")); assertTrue(!md.contains("Found & kept"))
        assertTrue(md.contains("Final answer"))
        val xml = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, CopyText.Format.XML)
        assertTrue(xml.contains("<think>")); assertTrue(xml.contains("Plan &lt;deep&gt;"))
        assertTrue(xml.contains("<tool_call name=\"search\">")); assertTrue(xml.contains("Found &amp; kept"))
        val plain = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, CopyText.Format.PLAIN)
        assertTrue(!plain.contains("Thoughts")); assertTrue(!plain.contains("Tool call")); assertTrue(plain.contains("Final answer"))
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
        val activity = CopyText.turn(messages, results, CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS, CopyText.Format.XML)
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

    // 2026-12-24 14:00:00 UTC; offsets below are seconds after it.
    private fun timedTurn(): Pair<List<ChatMessage>, Map<String, ChatMessage?>> {
        val base = 1_798_120_800_000L
        val call = ToolCallData("1", "search", "{\"q\":\"x\"}")
        val messages = listOf(
            ChatMessage(Role.USER, text = "Question", createdAt = base),
            ChatMessage(Role.ASSISTANT, text = "Working", thinking = "Plan",
                toolCalls = listOf(call), thinkingMs = 12_000, generationMs = 20_000,
                createdAt = base + 20_000),
            ChatMessage(Role.TOOL, text = "Found\n[took 45.0s]", toolCallId = "1",
                toolName = "search", createdAt = base + 65_000),
            ChatMessage(Role.ASSISTANT, text = "Final answer", thinkingMs = 3_000,
                generationMs = 8_000, createdAt = base + 133_000),
        )
        return messages to mapOf("1" to messages[2])
    }

    @Test fun wholeTurnShowsTimestampsDurationsAndTurnTotalAllFormats() {
        val (messages, results) = timedTurn()
        val utc = java.time.ZoneOffset.UTC
        val md = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN,
            CopyText.Format.MARKDOWN, zone = utc)
        assertTrue(md.startsWith(
            "Turn: 2026-12-24 14:00:00Z → 2026-12-24 14:02:13Z (took 2m 13s)\n\n## User · 2026-12-24 14:00:00Z"))
        assertTrue(!md.contains("## Thoughts"))
        assertTrue(md.contains("## Assistant · 2026-12-24 14:00:20Z · model 20s"))
        assertTrue(!md.contains("### Tool call"))
        assertTrue(!md.contains("### Tool result"))
        assertTrue(md.contains("## Assistant · 2026-12-24 14:02:13Z · model 8s"))

        val plain = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN,
            CopyText.Format.PLAIN, zone = utc)
        assertTrue(plain.startsWith("Turn: 2026-12-24 14:00:00Z → 2026-12-24 14:02:13Z (took 2m 13s)"))
        assertTrue(plain.contains("User · 2026-12-24 14:00:00Z\nQuestion"))
        assertTrue(!plain.contains("Thoughts"))
        assertTrue(!plain.contains("Tool result"))

        val xml = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN,
            CopyText.Format.XML, zone = utc)
        assertTrue(xml.startsWith("<turn started_at=\"2026-12-24 14:00:00Z\"" +
            " ended_at=\"2026-12-24 14:02:13Z\" duration_ms=\"133000\">"))
        assertTrue(xml.contains("<message role=\"user\" timestamp=\"2026-12-24 14:00:00Z\">"))
        assertTrue(xml.contains("<think timestamp=\"2026-12-24 14:00:20Z\" duration_ms=\"12000\">"))
        assertTrue(xml.contains(
            "<tool_result name=\"search\" timestamp=\"2026-12-24 14:01:05Z\" duration_ms=\"45000\">"))
        // Well-formed even with markup in the payload.
        val nasty = messages.map { if (it.role == Role.USER) it.copy(text = "a < b & \"c\"") else it }
        val parsed = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(CopyText.turn(nasty, results, CopyText.Scope.WHOLE_TURN,
                CopyText.Format.XML, zone = utc).byteInputStream())
        assertEquals("turn", parsed.documentElement.tagName)
        assertEquals("133000", parsed.documentElement.getAttribute("duration_ms"))
    }

    @Test fun everyScopeCarriesItsTiming() {
        val (messages, results) = timedTurn()
        val utc = java.time.ZoneOffset.UTC
        val header = "Turn: 2026-12-24 14:00:00Z → 2026-12-24 14:02:13Z (took 2m 13s)"

        val all = CopyText.turn(messages, results, CopyText.Scope.ALL_ASSISTANT,
            CopyText.Format.MARKDOWN, zone = utc)
        assertTrue(all.startsWith(header))
        assertTrue(all.contains("## Assistant · 2026-12-24 14:00:20Z · model 20s"))
        assertTrue(all.contains("## Assistant · 2026-12-24 14:02:13Z · model 8s"))
        assertTrue(!all.contains("Question")); assertTrue(!all.contains("thought 12s"))
        assertTrue(!all.contains("took 45s"))

        val activity = CopyText.turn(messages, results, CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS,
            CopyText.Format.XML, zone = utc)
        assertTrue(activity.contains("<think timestamp=\"2026-12-24 14:00:20Z\" duration_ms=\"12000\">"))
        assertTrue(activity.contains("<activity timestamp=\"2026-12-24 14:00:20Z\" duration_ms=\"20000\">"))
        assertTrue(activity.contains("<tool_result name=\"search\" timestamp=\"2026-12-24 14:01:05Z\" duration_ms=\"45000\">"))
        assertTrue(!activity.contains("Final answer"))

        val pair = CopyText.turn(messages, results, CopyText.Scope.USER_ASSISTANT,
            CopyText.Format.XML, zone = utc)
        assertTrue(pair.contains("duration_ms=\"133000\""))
        assertTrue(pair.contains("<message role=\"user\" timestamp=\"2026-12-24 14:00:00Z\">"))
        assertTrue(pair.contains(
            "<message role=\"assistant\" timestamp=\"2026-12-24 14:02:13Z\" duration_ms=\"8000\">"))
        assertTrue(!pair.contains("<think")); assertTrue(!pair.contains("tool_result"))

        // One message: its own times, but no turn total mislabelling the scope.
        val one = CopyText.turn(messages, results, CopyText.Scope.MESSAGE,
            CopyText.Format.MARKDOWN, messages[1], zone = utc)
        assertTrue(!one.contains("Turn:"))
        assertTrue(!one.contains("Thoughts"))
        assertTrue(!one.contains("Tool result"))
        assertTrue(!one.contains("Final answer"))
    }

    @Test fun onlyFailsShowsTimingAndStillRedacts() {
        val base = 1_798_120_800_000L
        val secret = "sk-abcdefghij1234567890"
        val call = ToolCallData("1", "shell", "{\"command\":\"curl -H 'key: " + secret + "'\"}")
        val messages = listOf(
            ChatMessage(Role.USER, text = "Question", createdAt = base),
            ChatMessage(Role.ASSISTANT, text = "Working", toolCalls = listOf(call),
                createdAt = base + 10_000),
            ChatMessage(Role.TOOL, text = "auth failed for " + secret + "\n[took 3.2s]",
                toolCallId = "1", toolName = "shell", isError = true,
                createdAt = base + 13_200),
        )
        val results = mapOf("1" to messages[2])
        val utc = java.time.ZoneOffset.UTC
        CopyText.Format.entries.forEach { format ->
            val text = CopyText.turn(messages, results, CopyText.Scope.ONLY_FAILS, format, zone = utc)
            assertTrue(!text.contains(secret))
            assertTrue(text.contains("[redacted]"))
        }
        val md = CopyText.turn(messages, results, CopyText.Scope.ONLY_FAILS,
            CopyText.Format.MARKDOWN, zone = utc)
        assertTrue(md.startsWith(
            "Turn: 2026-12-24 14:00:00Z → 2026-12-24 14:00:13Z (took 13.2s)"))
        assertTrue(md.contains("### Failed tool call: shell · 2026-12-24 14:00:10Z"))
        assertTrue(md.contains("### Tool error: shell · 2026-12-24 14:00:13Z · took 3.2s"))
        val xml = CopyText.turn(messages, results, CopyText.Scope.ONLY_FAILS,
            CopyText.Format.XML, zone = utc)
        assertTrue(xml.startsWith("<turn scope=\"only_fails\" started_at=\"2026-12-24 14:00:00Z\""))
        assertTrue(xml.contains(
            "<tool_result name=\"shell\" is_error=\"true\" timestamp=\"2026-12-24 14:00:13Z\" duration_ms=\"3200\">"))
    }

    @Test fun unknownTimesAreOmittedNeverInvented() {
        val (messages, results) = failsTurn()
        CopyText.Format.entries.forEach { format ->
            val text = CopyText.turn(messages, results, CopyText.Scope.WHOLE_TURN, format,
                zone = java.time.ZoneOffset.UTC)
            assertTrue(!text.contains("Turn:"))
            assertTrue(!text.contains("timestamp="))
            assertTrue(!text.contains(" · "))
        }
        // A single known timestamp shows on its block but is not a turn span.
        val one = listOf(
            ChatMessage(Role.USER, text = "Question"),
            ChatMessage(Role.ASSISTANT, text = "Final", createdAt = 1_798_120_800_000L),
        )
        val md = CopyText.turn(one, emptyMap(), CopyText.Scope.WHOLE_TURN,
            CopyText.Format.MARKDOWN, zone = java.time.ZoneOffset.UTC)
        assertTrue(!md.contains("Turn:"))
        assertTrue(md.contains("## User\n\nQuestion"))
        assertTrue(md.contains("## Assistant · 2026-12-24 14:00:00Z\n\nFinal"))
    }

    @Test fun toolDurationOnlyFromStoredMeasurement() {
        val base = 1_798_120_800_000L
        fun turnWith(resultText: String): String {
            val call = ToolCallData("1", "search", "{}")
            val messages = listOf(
                ChatMessage(Role.USER, text = "Question", createdAt = base),
                ChatMessage(Role.ASSISTANT, text = "Working", toolCalls = listOf(call),
                    createdAt = base + 5_000),
            )
            val result = ChatMessage(Role.TOOL, text = resultText, toolCallId = "1",
                createdAt = base + 65_000)
            return CopyText.turn(messages, mapOf("1" to result), CopyText.Scope.WHOLE_TURN,
                CopyText.Format.XML, zone = java.time.ZoneOffset.UTC)
        }
        // The result's stored timestamp can be the turn end.
        assertTrue(turnWith("Found").startsWith(
            "<turn started_at=\"2026-12-24 14:00:00Z\" ended_at=\"2026-12-24 14:01:05Z\" duration_ms=\"65000\">"))
        // No recorded measurement: no duration on the header, even though the
        // timestamps differ — that gap is not claimed as the tool's runtime.
        assertTrue(turnWith("Found").contains("<tool_result name=\"search\" timestamp=\"2026-12-24 14:01:05Z\">"))
        // A quoted note mid-output is not a measurement.
        assertTrue(turnWith("see [took 9.9s] here\nmore")
            .contains("<tool_result name=\"search\" timestamp=\"2026-12-24 14:01:05Z\">"))
        // Image envelope elapsed_ms is.
        assertTrue(turnWith("{\"image_attached\":true,\"elapsed_ms\":850}")
            .contains("<tool_result name=\"search\" timestamp=\"2026-12-24 14:01:05Z\" duration_ms=\"850\">"))
    }

    @Test fun turnSpanIgnoresOtherTurnsResultsInMap() {
        val (messages, results) = timedTurn()
        val polluted = results + ("other" to ChatMessage(Role.TOOL, text = "elsewhere",
            toolCallId = "other", createdAt = 1_798_120_800_000L + 86_400_000L))
        val md = CopyText.turn(messages, polluted, CopyText.Scope.WHOLE_TURN,
            CopyText.Format.MARKDOWN, zone = java.time.ZoneOffset.UTC)
        assertTrue(md.startsWith(
            "Turn: 2026-12-24 14:00:00Z → 2026-12-24 14:02:13Z (took 2m 13s)"))
    }
}
