package com.androidharness.app.data

import com.androidharness.app.data.db.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dedupe-by-id target choice: a re-save updates the same/near-duplicate record. */
class MemoryDedupeTest {

    private fun memory(id: String, text: String, updatedAt: Long = 1, isSummary: Boolean = false) =
        MemoryEntity(id = id, text = text, createdAt = 1, updatedAt = updatedAt, isSummary = isSummary)

    private val mistakeLog = memory(
        "7bee21e8",
        "Search retry rule: use Tavily LangSearch and Marginalia with ten results each and retry failures on another provider",
    )

    @Test fun `exact re-save targets the existing record`() {
        val target = MemoryMatch.dedupeTarget(listOf(mistakeLog), mistakeLog.text.lowercase() + ".")
        assertEquals("7bee21e8", target?.id)
    }

    @Test fun `near-duplicate re-save targets the existing record instead of blocking`() {
        val resave = "Search retry rule: use Tavily, LangSearch and Marginalia, ten results each, and retry failures on another provider"
        assertTrue(MemoryMatch.similar(mistakeLog.text, resave))
        assertEquals("7bee21e8", MemoryMatch.dedupeTarget(listOf(mistakeLog), resave)?.id)
    }

    @Test fun `the most similar candidate wins`() {
        val closer = memory(
            "closer",
            "Search retry rule: use Tavily LangSearch and Marginalia with ten results each and retry failures on a different provider",
            updatedAt = 2,
        )
        val resave = "Search retry rule: use Tavily LangSearch and Marginalia with ten results each and retry failures on a different provider always"
        assertEquals("closer", MemoryMatch.dedupeTarget(listOf(mistakeLog, closer), resave)?.id)
    }

    @Test fun `a distinct fact and a digest are never dedupe targets`() {
        assertNull(MemoryMatch.dedupeTarget(listOf(mistakeLog), "The user trains for hypertrophy and prefers Samsung drift suggestions"))
        val digest = memory("digest", mistakeLog.text, isSummary = true)
        assertNull(MemoryMatch.dedupeTarget(listOf(digest), mistakeLog.text))
        assertNull(MemoryMatch.dedupeTarget(emptyList(), mistakeLog.text))
    }
}
