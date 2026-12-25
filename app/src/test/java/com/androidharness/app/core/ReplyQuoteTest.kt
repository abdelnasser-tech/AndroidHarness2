package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyQuoteTest {

    @Test
    fun `compose puts quote block before user text`() {
        val quote = ReplyQuote("assistant message", "line one\nline two", "m1")
        assertEquals(
            "[Replying to assistant message]\n> line one\n> line two\n[/Reply]\n\nWhat about this?",
            ReplyQuote.compose("What about this?", quote),
        )
    }

    @Test
    fun `compose without quote is identity, quote only still instructs`() {
        assertEquals("hello", ReplyQuote.compose("hello", null))
        val quote = ReplyQuote("your message", "earlier ask")
        assertTrue(ReplyQuote.compose("  ", quote).endsWith("Reply to the quoted message."))
    }

    @Test
    fun `from caps huge quotes and rejects blank`() {
        val huge = ChatMessage(Role.ASSISTANT, text = "x".repeat(10_000), id = "big")
        val quote = ReplyQuote.from(huge, huge.text)!!
        assertEquals(ReplyQuote.MAX_QUOTE_CHARS + 1, quote.text.length)
        assertTrue(quote.text.endsWith("…"))
        assertEquals("assistant message", quote.roleLabel)
        assertEquals("big", quote.messageId)
        assertNull(ReplyQuote.from(huge, "   "))
    }

    @Test
    fun `role labels and chip label collapse whitespace`() {
        assertEquals("your message", ReplyQuote.roleLabel(Role.USER))
        assertEquals("tool result", ReplyQuote.roleLabel(Role.TOOL))
        val quote = ReplyQuote("assistant message", "a\n\n  b   c")
        assertEquals("a b c", quote.chipLabel)
    }

    @Test
    fun `quoting never mutates the quoted message or earlier history`() {
        val earlier = listOf(
            ChatMessage(Role.USER, text = "first", id = "1"),
            ChatMessage(Role.ASSISTANT, text = "answer", id = "2"),
        )
        val before = earlier.map { it.copy() }
        val quote = ReplyQuote.from(earlier[1], earlier[1].text)!!
        val sent = ReplyQuote.compose("follow up", quote)
        // History is untouched; only the appended new message carries the quote.
        assertEquals(before, earlier)
        assertTrue(sent.contains("> answer"))
        assertTrue(sent.endsWith("follow up"))
    }
}
