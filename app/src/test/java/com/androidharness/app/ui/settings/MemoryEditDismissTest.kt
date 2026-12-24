package com.androidharness.app.ui.settings

import com.androidharness.app.data.MemoryCategory
import com.androidharness.app.data.MemoryFolderTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryEditDismissTest {
    private val opened = MemoryEditSnapshot(
        text = "Prefers tea",
        folder = MemoryFolderTarget(MemoryCategory.PREFERENCE, null),
        keywords = "tea, coffee",
        triggerOnly = false,
    )

    @Test fun `untouched editor is not dirty and dismisses straight away`() {
        assertFalse(memoryEditIsDirty(opened, opened.copy()))
        assertEquals(
            MemoryEditDismiss.DISMISS,
            memoryEditDismissAction(dirty = false, dismissEnabled = true),
        )
    }

    @Test fun `edited text folder keywords or trigger flag are dirty`() {
        assertTrue(memoryEditIsDirty(opened, opened.copy(text = "Prefers coffee")))
        assertTrue(memoryEditIsDirty(opened, opened.copy(folder = MemoryFolderTarget(MemoryCategory.FACT, null))))
        assertTrue(memoryEditIsDirty(opened, opened.copy(folder = opened.folder.copy(folder = "Trips"))))
        assertTrue(memoryEditIsDirty(opened, opened.copy(keywords = "tea")))
        assertTrue(memoryEditIsDirty(opened, opened.copy(triggerOnly = true)))
    }

    @Test fun `new memory typed then closed counts as dirty`() {
        val blank = MemoryEditSnapshot("", MemoryFolderTarget(MemoryCategory.FACT, null), "", false)

        assertFalse(memoryEditIsDirty(blank, blank.copy()))
        assertTrue(memoryEditIsDirty(blank, blank.copy(text = "New fact")))
    }

    @Test fun `trigger only without triggers does not make the editor born dirty`() {
        val orphaned = opened.copy(keywords = "", triggerOnly = true)

        assertFalse(memoryEditIsDirty(orphaned, orphaned.copy(triggerOnly = false)))
        assertTrue(memoryEditIsDirty(orphaned, orphaned.copy(keywords = "tea")))
    }

    @Test fun `dirty close asks before discarding`() {
        assertEquals(
            MemoryEditDismiss.CONFIRM_DISCARD,
            memoryEditDismissAction(dirty = true, dismissEnabled = true),
        )
    }

    @Test fun `close is ignored while a save is in flight`() {
        assertEquals(
            MemoryEditDismiss.IGNORE,
            memoryEditDismissAction(dirty = true, dismissEnabled = false),
        )
        assertEquals(
            MemoryEditDismiss.IGNORE,
            memoryEditDismissAction(dirty = false, dismissEnabled = false),
        )
    }

    @Test fun `trigger words split on commas semicolons and lines`() {
        assertTrue(memoryHasTriggers("tea"))
        assertTrue(memoryHasTriggers(" , tea"))
        assertTrue(memoryHasTriggers(";coffee"))
        assertTrue(memoryHasTriggers("\ntea"))
        assertFalse(memoryHasTriggers(""))
        assertFalse(memoryHasTriggers(" , ; \n "))
    }
}
