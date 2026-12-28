package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MarkdownFastPathTest {
    @Test
    fun stripForDisplayFastPathReturnsSameInstanceWithoutSentinel() {
        val text = "hello\nworld without directives"
        assertSame(text, FollowUpSuggestions.stripForDisplay(text))
    }

    @Test
    fun stripForDisplayStillHidesFollowups() {
        val text = "answer\n::followups\n- next\n::"
        assertEquals("answer", FollowUpSuggestions.stripForDisplay(text))
    }

    @Test
    fun stripDirectivesRemovesActualPreviewDirective() {
        val text = "answer\n::web-preview{target=\"index.html\"}"
        assertEquals("answer", WebResourceExtractor.stripDirectives(text))
    }

    @Test
    fun stripDirectivesFastPathReturnsSameInstanceWithoutSentinel() {
        val text = "preview word but no directive"
        assertSame(text, WebResourceExtractor.stripDirectives(text))
    }
}
