package com.androidharness.app.data

import com.androidharness.app.data.db.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FindInChatSearchTest {
    private fun row(id: String, role: String, text: String, at: Long, toolCallId: String? = null, thinking: String = "") =
        MessageEntity(id, "s1", role, text, "[]", toolCallId, null, false, thinking = thinking, createdAt = at)

    private val rows = listOf(
        row("old-user", "USER", "Gallery old mention", 100),
        row("tool", "TOOL", "pm list packages Gallery com.example.gallery", 400, toolCallId = "c1"),
        row("thought", "ASSISTANT", "visible answer", 300, thinking = "Gallery thought"),
        row("activity", "ASSISTANT", "Gallery activity", 350, toolCallId = "c2"),
        row("new-assistant", "ASSISTANT", "Gallery newest answer", 500),
        row("embedded", "ASSISTANT", "<thinking>Gallery hidden</thinking>visible", 450),
    )

    @Test fun defaultExcludesToolThoughtActivityInAgentSessions() {
        val hits = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        assertEquals(listOf("new-assistant", "old-user"), hits.map { it.id })
    }

    @Test fun includeToolsAndThoughtsOptsBackIn() {
        val hits = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ALL, 200)
        assertTrue(hits.map { it.id }.containsAll(listOf("tool", "thought", "activity", "embedded")))
    }

    @Test fun roleFilterAndNewestFirst() {
        assertEquals(listOf("old-user"), FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.USER, 200).map { it.id })
        assertEquals(listOf("new-assistant"), FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ASSISTANT, 200).map { it.id })
        val ordered = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        assertEquals(500L, ordered.first().createdAt)
    }
}
