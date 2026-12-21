package com.androidharness.app.ui.chat.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keep-thinking-collapsed off is autoExpand true: thinking opens by itself,
 * live or committed, and neither the streaming answer nor the finish folds
 * it back. The autoOpened once guard is what lets a manual collapse win.
 */
class ThinkingExpansionTest {
    @Test fun autoExpandOpensWithoutAnyLiveCondition() {
        // shouldAutoOpen takes no live flag at all: committed rows open too.
        assertTrue(ThinkingExpansion.shouldAutoOpen(autoExpand = true, expandable = true, autoOpened = false))
    }

    @Test fun collapsedSettingAndEmptyRowsStayClosed() {
        assertFalse(ThinkingExpansion.shouldAutoOpen(autoExpand = false, expandable = true, autoOpened = false))
        assertFalse(ThinkingExpansion.shouldAutoOpen(autoExpand = true, expandable = false, autoOpened = false))
    }

    @Test fun autoOpenFiresOnceSoManualCollapseWins() {
        assertFalse(ThinkingExpansion.shouldAutoOpen(autoExpand = true, expandable = true, autoOpened = true))
    }

    @Test fun finishDoesNotFoldWhileAutoExpandIsOn() {
        assertFalse(ThinkingExpansion.shouldFoldOnFinish(live = false, autoExpand = true, autoOpened = true))
    }

    @Test fun finishFoldsAutoOpenedRowOnlyAfterSettingFlipsBack() {
        assertTrue(ThinkingExpansion.shouldFoldOnFinish(live = false, autoExpand = false, autoOpened = true))
        // Still live, or opened by hand rather than automatically: never folds.
        assertFalse(ThinkingExpansion.shouldFoldOnFinish(live = true, autoExpand = false, autoOpened = true))
        assertFalse(ThinkingExpansion.shouldFoldOnFinish(live = false, autoExpand = false, autoOpened = false))
    }

    @Test fun answerStreamingDoesNotFoldWhileAutoExpandIsOn() {
        assertFalse(ThinkingExpansion.shouldFoldForAnswer(
            writing = true, live = true, autoExpand = true, autoOpened = true, foldedForAnswer = false))
    }

    @Test fun answerFoldIsOnceOnlyAndNeedsAnAutoOpenedLiveRow() {
        assertTrue(ThinkingExpansion.shouldFoldForAnswer(
            writing = true, live = true, autoExpand = false, autoOpened = true, foldedForAnswer = false))
        assertFalse(ThinkingExpansion.shouldFoldForAnswer(
            writing = true, live = true, autoExpand = false, autoOpened = true, foldedForAnswer = true))
        assertFalse(ThinkingExpansion.shouldFoldForAnswer(
            writing = false, live = true, autoExpand = false, autoOpened = true, foldedForAnswer = false))
        assertFalse(ThinkingExpansion.shouldFoldForAnswer(
            writing = true, live = false, autoExpand = false, autoOpened = true, foldedForAnswer = false))
        assertFalse(ThinkingExpansion.shouldFoldForAnswer(
            writing = true, live = true, autoExpand = false, autoOpened = false, foldedForAnswer = false))
    }
}
