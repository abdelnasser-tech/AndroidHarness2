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
}
