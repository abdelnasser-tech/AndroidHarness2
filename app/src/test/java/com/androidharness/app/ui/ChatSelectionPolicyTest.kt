package com.androidharness.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSelectionPolicyTest {
    @Test fun longPressToggleAddsThenRemovesWithoutTouchingOthers() {
        assertEquals(setOf("a", "b"), ChatSelectionPolicy.toggle(setOf("a"), "b"))
        assertEquals(setOf("a"), ChatSelectionPolicy.toggle(setOf("a", "b"), "b"))
    }

    @Test fun selectAllAddsVisibleChatsAndSecondTapClearsEverything() {
        val selected = ChatSelectionPolicy.selectAllOrClear(setOf("hidden"), setOf("a", "b"))
        assertEquals(setOf("hidden", "a", "b"), selected)
        assertEquals(emptySet<String>(), ChatSelectionPolicy.selectAllOrClear(selected, setOf("a", "b")))
        assertEquals(setOf("a"), ChatSelectionPolicy.selectAllOrClear(setOf("a"), emptySet()))
    }

    @Test fun bulkPinAndArchiveOnlyTurnOffWhenEveryChatIsAlreadyFlagged() {
        assertTrue(ChatSelectionPolicy.bulkFlagTarget(setOf("a", "b"), setOf("a")))
        assertFalse(ChatSelectionPolicy.bulkFlagTarget(setOf("a", "b"), setOf("a", "b", "c")))
        assertFalse(ChatSelectionPolicy.bulkFlagTarget(emptySet(), emptySet()))
    }

    @Test fun workspaceMoveRejectsPlainChatsProjectChatsAndEmptySelection() {
        assertTrue(ChatSelectionPolicy.canMoveToWorkspace(chatOnly = false, listOf(null, null)))
        assertFalse(ChatSelectionPolicy.canMoveToWorkspace(chatOnly = true, listOf(null)))
        assertFalse(ChatSelectionPolicy.canMoveToWorkspace(chatOnly = false, listOf(null, "project")))
        assertFalse(ChatSelectionPolicy.canMoveToWorkspace(chatOnly = false, emptyList()))
    }
}
