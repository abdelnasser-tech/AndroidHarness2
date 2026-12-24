package com.androidharness.app.core

import org.junit.Assert.*
import org.junit.Test

class ToolOutputTextTest {
    @Test fun normalOutputKeepsWholeLinesAndAllCharacters() {
        val text = (0..400).joinToString("\n") { "Output line $it: inspect this line and verify the implementation." }
        val chunks = ToolOutputText.chunks(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.dropLast(1).all { it.endsWith('\n') })
        assertTrue(chunks.all { it.length <= 4_096 })
    }
    @Test fun longLinesAndUnicodeRemainBoundedWithoutSplittingSurrogates() {
        val text = "a".repeat(2_047) + "🙂" + "Long unbroken output ".repeat(4_000)
        val chunks = ToolOutputText.chunks(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 4_096 })
        assertTrue(chunks.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
        assertTrue(ToolOutputText.chunks("").isEmpty())
    }
    @Test fun safeCutsNeverSplitSurrogatePairs() {
        val text = "ab\uD83D\uDE42cd"
        // Cut inside the pair backs off / advances past it.
        assertEquals(2, ToolOutputText.safeHeadEnd(text, 3))
        assertEquals(4, ToolOutputText.safeTailStart(text, 3))
        // Cuts on boundaries and out of range are unchanged/clamped.
        assertEquals(2, ToolOutputText.safeHeadEnd(text, 2))
        assertEquals(4, ToolOutputText.safeHeadEnd(text, 4))
        assertEquals(0, ToolOutputText.safeHeadEnd(text, -5))
        assertEquals(text.length, ToolOutputText.safeHeadEnd(text, 99))
        assertEquals(0, ToolOutputText.safeTailStart(text, 0))
        assertEquals(text.length, ToolOutputText.safeTailStart(text, 99))
        // A lone surrogate in the source is not a pair; cut stands.
        val lone = "a\uD83Db"
        assertEquals(2, ToolOutputText.safeHeadEnd(lone, 2))
        assertEquals(2, ToolOutputText.safeTailStart(lone, 2))
    }

    // Producer-faithful encoding: exactly what ShellTool stores.
    private fun storedShell(stdout: String?, stderr: String?, exit: Int = 1): String = buildString {
        append("exit code: $exit\n")
        if (stdout != null) append("stdout (JSON string): ${kotlinx.serialization.json.JsonPrimitive(stdout)}\n")
        if (stderr != null) append("stderr (JSON string): ${kotlinx.serialization.json.JsonPrimitive(stderr)}")
    }.trimEnd()

    @Test fun shellStreamsRenderWithRealNewlinesAndQuotes() {
        val stored = storedShell("STYLE f3\nSTYLE f4 \"quoted\"\ttabbed", "boom: \"nope\"\nsecond line")
        // The stored form really is the escaped soup seen on device.
        assertTrue(stored.contains("\\nSTYLE f4"))
        assertEquals(
            "exit code: 1\nstdout:\nSTYLE f3\nSTYLE f4 \"quoted\"\ttabbed\nstderr:\nboom: \"nope\"\nsecond line",
            ToolOutputText.displayText("shell", stored),
        )
    }

    @Test fun shellSingleLineAndEmptyStreamsStayCompact() {
        val stored = storedShell("hello", "", exit = 0)
        assertEquals(
            "exit code: 0\nstdout: hello\nstderr: (empty)",
            ToolOutputText.displayText("device_owner_shell", stored),
        )
        // Trailing newline in the stream does not add a blank display line.
        assertEquals(
            "exit code: 0\nstdout: hello",
            ToolOutputText.displayText("shell", storedShell("hello\n", null, exit = 0)),
        )
    }

    @Test fun shellNotesAndPlainOutputAreUntouched() {
        val plain = "exit code: 0\n(no output)"
        assertSame(plain, ToolOutputText.displayText("shell", plain))
        val noted = "[note: fell back to toybox sh]\n" + storedShell("a\nb", null, exit = 0)
        assertEquals(
            "[note: fell back to toybox sh]\nexit code: 0\nstdout:\na\nb",
            ToolOutputText.displayText("shell", noted),
        )
    }

    @Test fun malformedOrPartialJsonFallsBackToRaw() {
        // Unterminated (storage/display cut severed the closing quote).
        val unterminated = "exit code: 1\nstdout (JSON string): \"STYLE f3\\nSTYLE f4"
        assertSame(unterminated, ToolOutputText.displayText("shell", unterminated))
        // Invalid escape.
        val badEscape = "exit code: 1\nstderr (JSON string): \"bad \\x escape\""
        assertSame(badEscape, ToolOutputText.displayText("shell", badEscape))
        // Dangling escape at the cut.
        val dangling = "exit code: 1\nstdout (JSON string): \"abc\\"
        assertSame(dangling, ToolOutputText.displayText("shell", dangling))
        // Trailing junk after the closing quote is not a JSON string.
        val junk = "exit code: 1\nstdout (JSON string): \"abc\" extra"
        assertSame(junk, ToolOutputText.displayText("shell", junk))
        // Two literals on one line are not one JSON string.
        val twoLiterals = "exit code: 1\nstdout (JSON string): \"a\" \"b\""
        assertSame(twoLiterals, ToolOutputText.displayText("shell", twoLiterals))
        // One malformed stream does not block decoding the other.
        val mixed = "exit code: 1\nstdout (JSON string): \"a\\nb\"\nstderr (JSON string): \"unterminated"
        assertEquals(
            "exit code: 1\nstdout:\na\nb\nstderr (JSON string): \"unterminated",
            ToolOutputText.displayText("shell", mixed),
        )
    }

    @Test fun unicodeEscapesAndSurrogatePairsDecode() {
        val stored = "exit code: 0\nstdout (JSON string): \"\\u0041\\ud83d\\ude42\\u00e9\""
        assertEquals("exit code: 0\nstdout: A🙂é", ToolOutputText.displayText("shell", stored))
    }

    @Test fun nonShellToolsKeepLabelledContentVerbatim() {
        // A grep/read_file hit on the producer source is content, not encoding.
        val grepHit = "ShellTool.kt:160: stdout (JSON string): \"a\\nb\""
        assertSame(grepHit, ToolOutputText.displayText("grep", grepHit))
        val plain = "just some output\nwith lines"
        assertSame(plain, ToolOutputText.displayText("web_fetch", plain))
        // A bare quoted string with no escapes keeps its quotes.
        val quoted = "\"hello\""
        assertSame(quoted, ToolOutputText.displayText("mcp_tool", quoted))
    }

    @Test fun wholeJsonStringResultUnescapes() {
        assertEquals("line one\nline \"two\"",
            ToolOutputText.displayText("mcp_tool", "\"line one\\nline \\\"two\\\"\""))
        // Malformed whole-string results stay raw.
        val malformed = "\"line one\\nunterminated"
        assertSame(malformed, ToolOutputText.displayText("mcp_tool", malformed))
    }

    @Test fun decodeBeforeDisplayTruncation() {
        // Encoded form far exceeds the 4000-char panel cut; decoding first
        // means the cut lands on readable text, not severed escapes.
        val stored = storedShell((0..400).joinToString("\n") { "STYLE line $it" }, null, exit = 0)
        assertTrue(stored.length > 4_000)
        val shown = ToolOutputText.displayText("shell", stored).take(4_000)
        assertTrue(shown.contains("STYLE line 0\nSTYLE line 1"))
        assertFalse(shown.contains("\\nSTYLE"))
    }

    @Test fun copyPayloadKeepsStoredBytes() {
        // Display unescaping must not leak into copy/export: CopyText still
        // carries the stored result verbatim.
        val stored = storedShell("a\nb", "c\"d")
        assertTrue(CopyText.toolResult("shell", stored, isError = true).contains(stored))
        assertTrue(CopyText.toolBoth("shell", "{}", stored, isError = true).contains(stored))
    }
}
