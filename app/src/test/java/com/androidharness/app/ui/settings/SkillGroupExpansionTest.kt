package com.androidharness.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillGroupExpansionTest {
    @Test fun `all skill groups are closed by default`() {
        val state = SkillGroupExpansion()

        assertFalse(state.isExpanded("USER|Ungrouped", searching = false))
        assertFalse(state.isExpanded("PROJECT|device", searching = false))
        assertFalse(state.isExpanded("BUNDLED|general", searching = false))
    }

    @Test fun `tap expands and collapses only the selected group`() {
        val expanded = SkillGroupExpansion().toggle("PROJECT|device", searching = false)

        assertTrue(expanded.isExpanded("PROJECT|device", searching = false))
        assertFalse(expanded.isExpanded("PROJECT|design", searching = false))
        assertFalse(expanded.toggle("PROJECT|device", searching = false)
            .isExpanded("PROJECT|device", searching = false))
    }

    @Test fun `search reveals matches and clearing returns to closed default`() {
        val searching = SkillGroupExpansion()

        assertTrue(searching.isExpanded("PROJECT|device", searching = true))
        assertFalse(searching.resetSearchCollapse().isExpanded("PROJECT|device", searching = false))
    }

    @Test fun `clearing search keeps a group the user expanded`() {
        val expanded = SkillGroupExpansion().toggle("PROJECT|device", searching = false)

        assertTrue(expanded.isExpanded("PROJECT|device", searching = true))
        assertTrue(expanded.resetSearchCollapse().isExpanded("PROJECT|device", searching = false))
    }

    @Test fun `explicit search collapse and expand are remembered after clearing`() {
        val collapsed = SkillGroupExpansion()
            .toggle("PROJECT|device", searching = false)
            .toggle("PROJECT|device", searching = true)
        assertFalse(collapsed.isExpanded("PROJECT|device", searching = true))
        assertFalse(collapsed.resetSearchCollapse().isExpanded("PROJECT|device", searching = false))

        val expanded = collapsed.toggle("PROJECT|device", searching = true)
        assertTrue(expanded.isExpanded("PROJECT|device", searching = true))
        assertTrue(expanded.resetSearchCollapse().isExpanded("PROJECT|device", searching = false))
    }

    @Test fun `selection toolbar uses two rows with two labeled actions each`() {
        assertEquals(
            listOf(
                listOf(SkillSelectionAction.ENABLE, SkillSelectionAction.DISABLE),
                listOf(SkillSelectionAction.MOVE, SkillSelectionAction.DELETE),
            ),
            skillSelectionToolbarRows,
        )
    }
}
