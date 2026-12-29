package com.androidharness.app.ui.chat.components

import com.androidharness.app.agent.TodoItem
import com.androidharness.app.agent.TodoItem.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPeekTest {
    private val plan = listOf(TodoItem("Plan", Status.IN_PROGRESS), TodoItem("Build"), TodoItem("Check"))
    private val advanced = listOf(plan[0].copy(status = Status.COMPLETED), plan[1].copy(status = Status.IN_PROGRESS), plan[2])

    @Test fun onlyANewListOpensByItself() {
        assertEquals(TaskPeek.CREATED_MS, TaskPeek.duration(emptyList(), plan))
        assertNull("Updates animate the pill instead of opening the list", TaskPeek.duration(plan, advanced))
        assertNull(TaskPeek.duration(plan, plan))
        assertNull(TaskPeek.duration(plan, emptyList()))
    }

    @Test fun updatesAreChangesToAListAlreadyShowing() {
        assertTrue(TaskPeek.isUpdate(plan, advanced))
        assertFalse(TaskPeek.isUpdate(emptyList(), plan))
        assertFalse(TaskPeek.isUpdate(plan, plan))
        assertFalse(TaskPeek.isUpdate(plan, emptyList()))
    }

    @Test fun theFinishedTaskIsTheLastOneThatJustCompleted() {
        assertEquals("Plan", TaskPeek.finished(plan, advanced))
        val two = advanced.map { it.copy(status = Status.COMPLETED) }
        assertEquals("Build", TaskPeek.finished(advanced.take(2) + plan[2], listOf(two[0], two[1], plan[2])))
        assertNull("Starting a task is not finishing one", TaskPeek.finished(listOf(plan[0].copy(status = Status.PENDING)), listOf(plan[0])))
        assertNull(TaskPeek.finished(emptyList(), advanced))
    }

    @Test fun onlyRowsThatChangedAreMarked() {
        assertEquals(setOf(0, 1, 3), TaskPeek.changed(plan, advanced + TodoItem("Ship")))
        assertEquals(emptySet<Int>(), TaskPeek.changed(emptyList(), plan))
    }
}

class TodoPanelTest {
    @Test fun completedCollapseToCountRow() {
        val items = (1..25).map { TodoItem("Completed $it", Status.COMPLETED) } + listOf(
            TodoItem("Verify mode toggling", Status.IN_PROGRESS), TodoItem("Build"), TodoItem("Verify"))
        val capped = com.androidharness.app.agent.TodoStore.capActive(items)
        val collapsed = TodoPanel.presentation(capped, showCompleted = false)
        assertEquals(3, collapsed.activeRows.size)
        assertEquals(9, collapsed.completedCount)
        assertTrue(collapsed.completedRows.isEmpty())
        val expanded = TodoPanel.presentation(capped, showCompleted = true)
        assertEquals(9, expanded.completedRows.size)
        assertEquals("Completed 25", expanded.completedRows.last().todo.content)
        assertEquals(8, expanded.completedRows.last().index)
    }
}

class TaskUiSizesTest {
    @Test fun statusGlyphsAndTargetsMeetFloors() {
        // Device 2026-12-24: play glyph and ring count read as specks;
        // pill was 40dp tall, collapse button 32dp, completed row ~30dp.
        assertTrue(TaskUiSizes.MIN_ICON.value >= 20f)
        assertTrue(TaskUiSizes.STATUS_SLOT.value >= 24f)
        assertTrue(TaskUiSizes.TOUCH_TARGET.value >= 48f)
        assertTrue(TaskUiSizes.PILL_HEIGHT.value >= 48f)
        assertTrue(TaskUiSizes.RING.value >= 34f)
        // Play triangle fills ~11/24 of its nominal icon, so the nominal
        // size overshoots the slot for the triangle to read at glyph size.
        assertTrue(TaskUiSizes.PLAY_ICON_FRACTION > 1f)
        assertTrue(TaskUiSizes.STATUS_SLOT.value * TaskUiSizes.PLAY_ICON_FRACTION * 11f / 24f >= 12f)
    }

    @Test fun everyStatusGlyphFitsTheSameSlot() {
        // One 24dp slot for all states; no glyph draws outside it, and the
        // empty pending ring / filled check sit inside it so they do not
        // read oversized beside the inset cookie/block glyphs.
        for (status in Status.entries) {
            val size = taskStatusGlyphSize(status).value
            assertTrue(size in 20f..TaskUiSizes.STATUS_SLOT.value)
        }
        assertEquals(TaskUiSizes.PENDING_RING, taskStatusGlyphSize(Status.PENDING))
        assertTrue(taskStatusGlyphSize(Status.PENDING).value < TaskUiSizes.STATUS_SLOT.value)
        assertEquals(TaskUiSizes.STATUS_GLYPH, taskStatusGlyphSize(Status.COMPLETED))
        assertEquals(TaskUiSizes.STATUS_SLOT, taskStatusGlyphSize(Status.IN_PROGRESS))
        assertEquals(TaskUiSizes.STATUS_SLOT, taskStatusGlyphSize(Status.BLOCKED))
        assertEquals(TaskUiSizes.STATUS_SLOT, taskStatusGlyphSize(Status.DEFERRED))
    }

    @Test fun ringCountShrinksOnlyForWideTotals() {
        assertEquals(11, taskRingCountSp(4, 5))
        assertEquals(11, taskRingCountSp(0, 9))
        assertEquals(10, taskRingCountSp(4, 12))
        assertEquals(10, taskRingCountSp(10, 10))
        assertEquals(9, taskRingCountSp(40, 100))
    }

    @Test fun pillLabelCapFitsScreenChrome() {
        // 360dp phone: cap hits the 200dp ceiling, pill total 261dp.
        assertEquals(200f, taskPillTextMaxWidth(
            androidx.compose.ui.unit.Dp(360f)).value, 0.01f)
        // Narrow screen: label shrinks so margins + chrome still fit.
        assertEquals(107f, taskPillTextMaxWidth(
            androidx.compose.ui.unit.Dp(200f)).value, 0.01f)
        // Tiny screen floors at 100dp rather than going negative.
        assertEquals(100f, taskPillTextMaxWidth(
            androidx.compose.ui.unit.Dp(120f)).value, 0.01f)
    }

    @Test fun noSmallGlyphsOrTargetsLeftInTaskUi() {
        val source = java.io.File(
            "src/main/java/com/androidharness/app/ui/chat/components/FloatingTaskPill.kt",
        ).takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/ui/chat/components/FloatingTaskPill.kt",
            ).readText()
        // No literal icon size under the 20dp floor anywhere in the file.
        val small = Regex("""Modifier\.size\((\d+)\.dp\)""").findAll(source)
            .map { it.groupValues[1].toInt() }.filter { it < 20 }.toList()
        assertEquals(emptyList<Int>(), small)
        assertTrue(source.contains("heightIn(min = TaskUiSizes.TOUCH_TARGET)"))
        assertTrue(source.contains("Modifier.size(TaskUiSizes.TOUCH_TARGET)"))
        assertTrue(source.contains("TaskUiSizes.PILL_HEIGHT.roundToPx()"))
        // Truncation: pill label, header, completed count, task rows.
        assertTrue(source.contains("maxLines = 4, overflow = TextOverflow.Ellipsis"))
        assertEquals(3, Regex("maxLines = 1, overflow = TextOverflow\\.Ellipsis")
            .findAll(source).count())
        // Alignment pins: header, task rows, and the completed row share the
        // same start padding and slot/gap, rows scale from the left edge,
        // and the pill ring draws no white track behind the colored arc.
        assertEquals(3, Regex("padding\\(start = TaskUiSizes\\.ROW_START")
            .findAll(source).count())
        assertTrue(source.contains("transformOrigin = TransformOrigin(0f, .5f)"))
        assertEquals(0, Regex("border\\(TaskUiSizes\\.RING_TRACK")
            .findAll(source).count())
        assertFalse(source.contains("trackColor = scheme.surfaceContainerLow"))
        assertFalse(source.contains("RING_TRACK"))
        assertEquals(2, Regex("trackColor = androidx\\.compose\\.ui\\.graphics\\.Color\\.Transparent")
            .findAll(source).count())
        assertTrue(source.contains("Icons.Filled.PlayArrow"))
    }
}

class TaskDisplayStatusTest {
    @Test fun inProgressReadsStoppedWhenNotBusyAndCountsStayTruthful() {
        // Screenshot state: final delivered, pill 2/4, cost math
        // in_progress, fix/spec pending, nothing running.
        val screenshot = listOf(
            TodoItem("Audit", Status.COMPLETED),
            TodoItem("Evidence", Status.COMPLETED),
            TodoItem("Cost math", Status.IN_PROGRESS),
            TodoItem("Fix and spec", Status.PENDING))
        assertEquals(Status.DEFERRED,
            taskDisplayStatus(Status.IN_PROGRESS, busy = false))
        assertEquals(Status.IN_PROGRESS,
            taskDisplayStatus(Status.IN_PROGRESS, busy = true))
        assertEquals(Status.DEFERRED, taskDisplayStatus(Status.BLOCKED, busy = false))
        assertEquals(Status.BLOCKED, taskDisplayStatus(Status.BLOCKED, busy = true))
        for (status in Status.entries) {
            if (status != Status.IN_PROGRESS && status != Status.BLOCKED) {
                assertEquals(status, taskDisplayStatus(status, busy = false))
            }
        }
        // Display only: stored statuses and the 2/4 count never change.
        assertEquals(2, screenshot.count { it.status == Status.COMPLETED })
        assertEquals(4, screenshot.size)
        assertEquals(Status.IN_PROGRESS, screenshot[2].status)
    }
}

class TaskParkedPresentationTest {
    @Test fun parkedWaitingUsesCompletedWorkCountNotRawZeroOfThree() {
        val parked = (1..3).map {
            TodoItem("Gate $it", Status.BLOCKED, "waiting", "user", "approve",
                blockedTurnsCarried = 1, completedWorkCount = 29)
        }
        val calm = taskCountPresentation(parked, busy = false)
        assertTrue(calm.parkedWaiting)
        assertEquals(29, calm.done)
        assertEquals(32, calm.total)
        assertEquals(29, calm.archivedCompleted)
        val busy = taskCountPresentation(parked, busy = true)
        assertFalse(busy.parkedWaiting)
        assertEquals(0, busy.done)
        assertEquals(3, busy.total)
    }

    @Test fun parkedDetailShowsReasonOwnerAndNextAction() {
        val gate = TodoItem("Gate", Status.BLOCKED, "waiting approval", "user", "approve")
        assertEquals("waiting approval · user · Next: approve",
            taskParkedDetail(gate, "Next"))
        assertTrue(taskOwnerIsUser("user"))
        assertFalse(taskOwnerIsUser("external service"))
    }
}
