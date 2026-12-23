package com.androidharness.app.ui.chat.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keep-thinking-collapsed off is autoExpand true: thinking opens by itself,
 * live or committed, and neither the streaming answer nor the finish folds
 * it back. Once the reader taps a block, that manual open or close wins in
 * both directions until the same header is tapped again.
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

    @Test fun manualCloseSurvivesRecyclingStreamingWritingFinishAndSettingFlips() {
        val store = ThinkingExpansionStore()
        val key = "chat:session:turn:one"
        assertTrue(store.reconcile(key, autoExpand = true, expandable = true, live = true, writing = false).expanded)
        assertFalse(store.toggle(key, autoExpand = true, expandable = true).expanded)

        // Each reconcile simulates the row being disposed by scrolling, then
        // composed again while tokens stream, the answer writes, the turn
        // finishes, and the setting flips. None may reopen it.
        assertFalse(store.reconcile(key, autoExpand = true, expandable = true, live = true, writing = false).expanded)
        assertFalse(store.reconcile(key, autoExpand = true, expandable = true, live = true, writing = true).expanded)
        assertFalse(store.reconcile(key, autoExpand = true, expandable = true, live = false, writing = false).expanded)
        assertFalse(store.reconcile(key, autoExpand = false, expandable = true, live = false, writing = false).expanded)
        assertFalse(store.reconcile(key, autoExpand = true, expandable = true, live = false, writing = false).expanded)

        // A new distinct block still follows the open-by-default setting.
        assertTrue(store.reconcile("chat:session:turn:two", autoExpand = true, expandable = true, live = true, writing = false).expanded)
        // Only an explicit tap reopens the manually closed block.
        assertTrue(store.toggle(key, autoExpand = true, expandable = true).expanded)
    }

    @Test fun manualOpenSurvivesRecyclingStreamingWritingFinishAndSettingFlips() {
        val store = ThinkingExpansionStore()
        val key = "chat:session:message:one:thinking"
        assertFalse(store.reconcile(key, autoExpand = false, expandable = true, live = true, writing = false).expanded)
        assertTrue(store.toggle(key, autoExpand = false, expandable = true).expanded)

        assertTrue(store.reconcile(key, autoExpand = false, expandable = true, live = true, writing = false).expanded)
        assertTrue(store.reconcile(key, autoExpand = false, expandable = true, live = true, writing = true).expanded)
        assertTrue(store.reconcile(key, autoExpand = false, expandable = true, live = false, writing = false).expanded)
        assertTrue(store.reconcile(key, autoExpand = true, expandable = true, live = false, writing = false).expanded)
        assertTrue(store.reconcile(key, autoExpand = false, expandable = true, live = false, writing = false).expanded)

        // A new distinct block still follows the closed-by-default setting.
        assertFalse(store.reconcile("chat:session:message:two:thinking", autoExpand = false, expandable = true, live = true, writing = false).expanded)
        // Only an explicit tap closes the manually opened block.
        assertFalse(store.toggle(key, autoExpand = false, expandable = true).expanded)
    }

    @Test fun manualStateIsKeyedByStableIdentityNotListPosition() {
        val store = ThinkingExpansionStore()
        store.reconcile("thought-a", autoExpand = true, expandable = true, live = false, writing = false)
        store.toggle("thought-a", autoExpand = true, expandable = true)
        // Reordering or recycling changes positions, not identities.
        assertFalse(store.peek("thought-a")!!.expanded)
        assertTrue(store.reconcile("thought-b", autoExpand = true, expandable = true, live = false, writing = false).expanded)
        assertFalse(store.peek("thought-a")!!.expanded)
    }

    @Test fun defaultAppliesWhenBlockBecomesExpandable() {
        val store = ThinkingExpansionStore()
        assertFalse(store.reconcile("live", autoExpand = true, expandable = false, live = true, writing = false).expanded)
        assertTrue(store.reconcile("live", autoExpand = true, expandable = true, live = true, writing = false).expanded)
    }
}
