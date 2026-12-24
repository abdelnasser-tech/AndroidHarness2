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
}
