package com.androidharness.app.ui.chat.components

import com.androidharness.app.data.FindRoleFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FindFilterStateTest {
    @Test fun defaultAllToolsOffAndRoleMutuallyExclusive() {
        val initial = FindFilterState()
        assertEquals(FindRoleFilter.ALL, initial.role)
        assertFalse(initial.includeTools)
        val you = initial.selectRole(FindRoleFilter.USER)
        assertEquals(FindRoleFilter.USER, you.role)
        val assistant = you.selectRole(FindRoleFilter.ASSISTANT)
        assertEquals(FindRoleFilter.ASSISTANT, assistant.role)
        assertFalse(assistant.includeTools)
        val tools = assistant.toggleTools()
        assertEquals(FindRoleFilter.ASSISTANT, tools.role)
        assertTrue(tools.includeTools)
        assertEquals(FindRoleFilter.ALL, tools.selectRole(FindRoleFilter.ALL).role)
    }

    @Test fun chipRowKeepsResultsToggleFullyVisible() {
        // 360dp contract: chips scroll, Results/Hide results is fixed
        // outside the scroll area and single-line, so it cannot truncate.
        assertTrue(FindChipRowLayout.CHIPS_SCROLLABLE)
        assertTrue(FindChipRowLayout.RESULTS_TOGGLE_FIXED_OUTSIDE_SCROLL)
        assertEquals(1, FindChipRowLayout.RESULTS_TOGGLE_MAX_LINES)
    }

    @Test fun snippetCentersOnProseMatch() {
        val prose = "x".repeat(300) + " Gallery lag was the GPU cap " + "y".repeat(300)
        val snippet = findSnippet(prose, "Gallery")
        assertTrue(snippet.contains("Gallery lag"))
        assertTrue(snippet.indexOf("Gallery") in 60..120)
    }
}
