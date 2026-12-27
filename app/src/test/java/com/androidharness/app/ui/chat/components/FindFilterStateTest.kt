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
        assertTrue(FindChipRowLayout.CHIPS_WRAP_FLOW_ROW)
        assertTrue(FindChipRowLayout.RESULTS_TOGGLE_IN_FLOW)
        assertTrue(FindChipRowLayout.TOOLS_CHECK_SLOT_RESERVED)
        assertEquals(1, FindChipRowLayout.RESULTS_TOGGLE_MAX_LINES)
    }

    @Test fun snippetHiddenForVisibleBubblesShownForTools() {
        assertFalse(findSnippetVisible("USER", includeTools = false))
        assertFalse(findSnippetVisible("ASSISTANT", includeTools = false))
        assertTrue(findSnippetVisible("TOOL", includeTools = false))
        assertTrue(findSnippetVisible("ASSISTANT", includeTools = true))
    }

    @Test fun snippetCentersOnProseMatch() {
        val prose = "x".repeat(300) + " Gallery lag was the GPU cap " + "y".repeat(300)
        val snippet = findSnippet(prose, "Gallery")
        assertTrue(snippet.contains("Gallery lag"))
        assertTrue(snippet.indexOf("Gallery") in 60..120)
    }
}
