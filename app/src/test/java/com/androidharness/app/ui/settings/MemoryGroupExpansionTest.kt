package com.androidharness.app.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGroupExpansionTest {
    @Test fun `all memory categories and folders are closed by default`() {
        val state = MemoryGroupExpansion()

        assertFalse(state.isExpanded("c:PROFILE", searching = false))
        assertFalse(state.isExpanded("c:PREFERENCE", searching = false))
        assertFalse(state.isExpanded("c:PROJECT", searching = false))
        assertFalse(state.isExpanded("c:DECISION", searching = false))
        assertFalse(state.isExpanded("c:FACT", searching = false))
        assertFalse(state.isExpanded("f:Trips", searching = false))
    }

    @Test fun `tap expands and collapses only the selected group`() {
        val expanded = MemoryGroupExpansion().toggle("c:FACT", searching = false)

        assertTrue(expanded.isExpanded("c:FACT", searching = false))
        assertFalse(expanded.isExpanded("c:PROFILE", searching = false))
        assertFalse(expanded.toggle("c:FACT", searching = false)
            .isExpanded("c:FACT", searching = false))
    }

    @Test fun `search reveals matches and clearing returns to closed default`() {
        val searching = MemoryGroupExpansion()

        assertTrue(searching.isExpanded("c:FACT", searching = true))
        assertFalse(searching.resetSearchCollapse().isExpanded("c:FACT", searching = false))
    }

    @Test fun `clearing search keeps a group the user expanded`() {
        val expanded = MemoryGroupExpansion().toggle("f:Trips", searching = false)

        assertTrue(expanded.isExpanded("f:Trips", searching = true))
        assertTrue(expanded.resetSearchCollapse().isExpanded("f:Trips", searching = false))
    }

    @Test fun `explicit search collapse and expand are remembered after clearing`() {
        val collapsed = MemoryGroupExpansion()
            .toggle("c:DECISION", searching = false)
            .toggle("c:DECISION", searching = true)
        assertFalse(collapsed.isExpanded("c:DECISION", searching = true))
        assertFalse(collapsed.resetSearchCollapse().isExpanded("c:DECISION", searching = false))

        val expanded = collapsed.toggle("c:DECISION", searching = true)
        assertTrue(expanded.isExpanded("c:DECISION", searching = true))
        assertTrue(expanded.resetSearchCollapse().isExpanded("c:DECISION", searching = false))
    }
}
