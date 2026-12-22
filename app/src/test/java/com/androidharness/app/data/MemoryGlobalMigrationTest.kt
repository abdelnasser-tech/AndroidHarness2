package com.androidharness.app.data

import com.androidharness.app.data.db.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGlobalMigrationTest {
    private fun memory(
        id: String, text: String, scope: String = "GLOBAL", projectId: String? = null,
        section: String = "SHARED", enabled: Boolean = true, pinned: Boolean = false,
        createdAt: Long = 10, updatedAt: Long = 100, agentId: String? = null,
        folder: String? = null, keywords: String = "", consolidatedInto: String? = null,
        isSummary: Boolean = false, useCount: Int = 0,
    ) = MemoryEntity(
        id = id, text = text, scope = scope, projectId = projectId, section = section,
        enabled = enabled, pinned = pinned, createdAt = createdAt, updatedAt = updatedAt,
        agentId = agentId, folder = folder, keywords = keywords,
        consolidatedInto = consolidatedInto, isSummary = isSummary, useCount = useCount,
    )

    @Test fun workspaceAndSectionMemoriesBecomeGlobalPreservingEverythingElse() {
        val plan = MemoryGlobalMigration.plan(listOf(
            memory("w", "App fact", scope = "PROJECT", projectId = "app", section = "CODE",
                enabled = false, pinned = true, updatedAt = 42),
            memory("g", "Global fact"),
        ))
        assertTrue(plan.deletes.isEmpty())
        val moved = plan.upserts.single()
        assertEquals("w", moved.id)
        assertEquals("GLOBAL", moved.scope)
        assertEquals(null, moved.projectId)
        assertEquals("SHARED", moved.section)
        assertEquals(false, moved.enabled)
        assertEquals(true, moved.pinned)
        assertEquals(42L, moved.updatedAt)
    }

    @Test fun crossScopeDuplicatesCollapseToGlobalCanonicalWithMergedFlags() {
        val plan = MemoryGlobalMigration.plan(listOf(
            memory("w", "fact one", scope = "PROJECT", projectId = "app", section = "CODE",
                pinned = true, keywords = "alpha", useCount = 2),
            memory("g", "Fact one.", enabled = false, keywords = "beta", useCount = 3),
        ))
        assertEquals(listOf("w"), plan.deletes)
        val canonical = plan.upserts.single()
        assertEquals("g", canonical.id)
        assertEquals(true, canonical.enabled)
        assertEquals(true, canonical.pinned)
        assertEquals("beta, alpha", canonical.keywords)
        assertEquals(5, canonical.useCount)
    }

    @Test fun privateAndFolderDuplicatesStaySeparate() {
        val plan = MemoryGlobalMigration.plan(listOf(
            memory("a", "Same", agentId = "tutor", section = "CHAT"),
            memory("b", "Same", section = "CODE"),
            memory("c", "Same", folder = "Study", scope = "PROJECT", projectId = "app"),
        ))
        assertTrue(plan.deletes.isEmpty())
        assertEquals(setOf("a", "b", "c"), plan.upserts.map { it.id }.toSet())
        assertEquals("tutor", plan.upserts.first { it.id == "a" }.agentId)
    }

    @Test fun digestsAndOriginalsAreNeverDedupedAndMigrationIsIdempotent() {
        val data = listOf(
            memory("d", "Facts:\n• Same", isSummary = true, scope = "PROJECT", projectId = "app", section = "CODE"),
            memory("o", "Same", consolidatedInto = "d", scope = "PROJECT", projectId = "app", section = "CODE"),
        )
        val plan = MemoryGlobalMigration.plan(data)
        assertTrue(plan.deletes.isEmpty())
        assertEquals(2, plan.upserts.size)
        val migrated = data.map { MemoryGlobalMigration.globalized(it) }
        val again = MemoryGlobalMigration.plan(migrated)
        assertTrue(again.upserts.isEmpty() && again.deletes.isEmpty())
    }
}
