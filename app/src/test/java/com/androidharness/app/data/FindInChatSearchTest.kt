package com.androidharness.app.data

import com.androidharness.app.data.db.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FindInChatSearchTest {
    private fun row(id: String, role: String, text: String, at: Long, toolCallId: String? = null, thinking: String = "", toolCallsJson: String = "[]") =
        MessageEntity(id, "s1", role, text, toolCallsJson, toolCallId, null, false, thinking = thinking, createdAt = at)

    private val rows = listOf(
        row("old-user", "USER", "Gallery old mention", 100),
        row("tool", "TOOL", "pm list packages Gallery com.example.gallery", 400, toolCallId = "c1"),
        row("thought", "ASSISTANT", "visible answer", 300, thinking = "Gallery thought"),
        row("activity", "ASSISTANT", "Gallery activity", 350, toolCallId = "c2"),
        row("new-assistant", "ASSISTANT", "Gallery newest answer", 500),
        row("embedded", "ASSISTANT", "<thinking>Gallery hidden</thinking>visible", 450),
        row("intermediate", "ASSISTANT", "Gallery memory checking", 600,
            toolCallsJson = """[{"id":"c3","name":"memory_search","argumentsJson":"{}"}]"""),
        row("search-card", "TOOL", "Search result\nGallery memory dump", 610, toolCallId = "c3"),
        row("harness", "SYSTEM", "[Harness context v1 section=memory]\nGallery dump", 620),
        row("user2", "USER", "Gallery again", 700),
        row("final2", "ASSISTANT", "Gallery final", 800),
    )

    @Test fun defaultExcludesToolThoughtActivityInAgentSessions() {
        val hits = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        assertEquals(listOf("final2", "user2", "new-assistant", "old-user"), hits.map { it.id })
    }

    @Test fun includeToolsAndThoughtsOptsBackIn() {
        val hits = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ALL, 200)
        assertTrue(hits.map { it.id }.containsAll(listOf("tool", "thought", "activity", "embedded", "intermediate", "search-card", "harness")))
    }

    @Test fun roleFilterAndNewestFirst() {
        assertEquals(listOf("user2", "old-user"), FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.USER, 200).map { it.id })
        assertEquals(listOf("final2", "new-assistant"), FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ASSISTANT, 200).map { it.id })
        val ordered = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        assertEquals(800L, ordered.first().createdAt)
    }

    @Test fun galleryCountsReconcileAndToolsOnlyAdds() {
        val all = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        val you = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.USER, 200)
        val assistant = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ASSISTANT, 200)
        assertEquals(all.size, you.size + assistant.size)
        assertTrue(you.all { it.role == "USER" })
        assertTrue(assistant.all { FindInChatSearch.isVisibleMessage(it) })
        val withTools = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ALL, 200)
        assertTrue(withTools.size > all.size)
        // You stays user-only even when Tools is on; Assistant+Tools adds
        // assistant thoughts/activity and tool rows, never user rows.
        assertEquals(you.map { it.id },
            FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.USER, 200).map { it.id })
        val assistantTools = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ASSISTANT, 200)
        assertTrue(assistantTools.map { it.id }.containsAll(assistant.map { it.id }))
        assertTrue(assistantTools.size > assistant.size)
        assertTrue(assistantTools.none { it.role == "USER" })
    }
}
