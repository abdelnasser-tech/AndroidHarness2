package com.androidharness.app.data

import com.androidharness.app.data.db.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryStatusScopeTest {
    private fun memory(
        id: String, text: String = id, enabled: Boolean = true,
        scope: String = "GLOBAL", projectId: String? = null,
        folder: String? = null, updatedAt: Long = 100,
    ) = MemoryEntity(
        id = id, text = text, scope = scope, projectId = projectId,
        enabled = enabled, folder = folder, createdAt = 10, updatedAt = updatedAt,
    )

    @Test fun statusCountsAndFilter() {
        val entries = listOf(
            memory("a"), memory("b", enabled = false), memory("c", enabled = false),
        )
        val counts = MemoryStatusFilters.counts(entries)
        assertEquals(3, counts[MemoryStatusFilter.ALL])
        assertEquals(1, counts[MemoryStatusFilter.ENABLED])
        assertEquals(2, counts[MemoryStatusFilter.DISABLED])
        assertEquals(listOf("b", "c"),
            MemoryStatusFilters.filter(entries, MemoryStatusFilter.DISABLED).map { it.id })
        assertEquals(listOf("a"),
            MemoryStatusFilters.filter(entries, MemoryStatusFilter.ENABLED).map { it.id })
    }

    @Test fun movePlanGlobalToWorkspaceDuplicatesAndAlreadyThere() {
        val all = listOf(
            memory("g1", "Fact one"),
            memory("g2", "Fact two", enabled = false, folder = "Study"),
            memory("w1", "fact  one", scope = "PROJECT", projectId = "app"),
            memory("w2", "Already", scope = "PROJECT", projectId = "app"),
        )
        val plan = MemoryScopeMoves.plan(all, listOf("g1", "g2", "w2"),
            MemoryScope.PROJECT, "app")
        assertEquals(listOf("g2"), plan.toMove.map { it.id })
        assertEquals(1, plan.alreadyThere)
        assertEquals(listOf("g1"), plan.duplicates.map { it.id })
        // Preserved fields ride along untouched in the plan entity.
        val moving = plan.toMove.single()
        assertEquals(false, moving.enabled)
        assertEquals("Study", moving.folder)
        assertEquals(100L, moving.updatedAt)
    }

    @Test fun movePlanWorkspaceToGlobalAndWithinSelectionDuplicates() {
        val all = listOf(
            memory("w1", "Same fact", scope = "PROJECT", projectId = "app"),
            memory("w2", "same fact", scope = "PROJECT", projectId = "other"),
            memory("g1", "Other"),
        )
        val plan = MemoryScopeMoves.plan(all, listOf("w1", "w2", "g1"),
            MemoryScope.GLOBAL, null)
        assertEquals(listOf("w1"), plan.toMove.map { it.id })
        assertEquals(listOf("w2"), plan.duplicates.map { it.id })
        assertEquals(1, plan.alreadyThere)
    }
}
