package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoPromptTest {

    @Test
    fun `empty list produces nothing`() {
        assertEquals("", TodoPrompt.format(emptyList()))
    }

    @Test
    fun `live todos are injected with status`() {
        val text = TodoPrompt.format(
            listOf(
                TodoItem("Fix ignore walk", TodoItem.Status.IN_PROGRESS),
                TodoItem("Install APK", TodoItem.Status.PENDING),
            ),
        )
        assertTrue(text.contains("Current task list"))
        assertTrue(text.contains("[in_progress] Fix ignore walk"))
        assertTrue(text.contains("[pending] Install APK"))
    }

    @Test fun `blocked and deferred render distinctly with counts`() {
        val items = listOf(
            TodoItem("A", TodoItem.Status.COMPLETED),
            TodoItem("B", TodoItem.Status.COMPLETED),
            TodoItem("C", TodoItem.Status.COMPLETED),
            TodoItem("D", TodoItem.Status.COMPLETED),
            TodoItem("E", TodoItem.Status.COMPLETED),
            TodoItem("F", TodoItem.Status.COMPLETED),
            TodoItem("G", TodoItem.Status.COMPLETED),
            TodoItem("Needs the user", TodoItem.Status.BLOCKED),
        )
        assertEquals("7/8 completed, 1 blocked", TodoPrompt.summary(items))
        val text = TodoPrompt.format(items)
        assertTrue(text.contains("(7/8 completed, 1 blocked;"))
        assertTrue(text.contains("[blocked] Needs the user"))
        val deferred = TodoPrompt.format(listOf(TodoItem("Later", TodoItem.Status.DEFERRED)))
        assertTrue(deferred.contains("0/1 completed, 1 deferred"))
        assertTrue(deferred.contains("[deferred] Later"))
    }

    @Test fun `carried over list says so`() {
        val items = listOf(TodoItem("Parked", TodoItem.Status.BLOCKED))
        val carried = TodoPrompt.format(items, carriedOver = true)
        assertTrue(carried.contains("Only these blocked or deferred items carried over"))
        assertTrue(carried.contains("Start a fresh list for the new request"))
        assertTrue(carried.contains("Do not re-add completed history"))
        assertTrue(carried.contains("at most 12 items"))
        assertFalse(TodoPrompt.format(items).contains("carried over"))
    }

    @Test fun `unfinished work gets a progress reminder after three tool rounds`() {
        val items = listOf(TodoItem("Check changes", TodoItem.Status.IN_PROGRESS), TodoItem("Test"))
        assertTrue(!TodoPrompt.format(items, 2).contains("Progress check:"))
        val overdue = TodoPrompt.format(items, 3)
        assertTrue(overdue.contains("Progress check:"))
        assertTrue(overdue.contains("Only mark work completed when tool results support it"))
        assertTrue(!TodoPrompt.format(items, 0).contains("Progress check:"))
        assertEquals(TodoItem.Status.IN_PROGRESS, items.first().status)
    }

    @Test fun `empty finished and parked lists do not get stale progress reminders`() {
        assertEquals("", TodoPrompt.format(emptyList(), 10))
        assertTrue(!TodoPrompt.format(listOf(TodoItem("Verified", TodoItem.Status.COMPLETED)), 10).contains("Progress check:"))
        val parked = listOf(
            TodoItem("Verified", TodoItem.Status.COMPLETED),
            TodoItem("Waiting", TodoItem.Status.BLOCKED),
            TodoItem("Later", TodoItem.Status.DEFERRED),
        )
        assertFalse(TodoPrompt.format(parked, 10).contains("Progress check:"))
    }
}

class TodoClosureTest {

    private val open = listOf(
        TodoItem("Done", TodoItem.Status.COMPLETED),
        TodoItem("Ship it", TodoItem.Status.IN_PROGRESS),
        TodoItem("Waiting", TodoItem.Status.BLOCKED),
    )

    @Test fun `open items nudge at most once`() {
        assertEquals(1, TodoClosure.MAX_NUDGES)
        assertTrue(TodoClosure.shouldNudge(open, 0, userStopped = false, answerOnly = false, todoToolAvailable = true))
        assertFalse(TodoClosure.shouldNudge(open, 1, userStopped = false, answerOnly = false, todoToolAvailable = true))
        assertFalse(TodoClosure.shouldNudge(open, TodoClosure.MAX_NUDGES, userStopped = false, answerOnly = false, todoToolAvailable = true))
    }

    @Test fun `parked and completed items never nudge`() {
        val parked = listOf(
            TodoItem("Done", TodoItem.Status.COMPLETED),
            TodoItem("Waiting", TodoItem.Status.BLOCKED),
            TodoItem("Later", TodoItem.Status.DEFERRED),
        )
        assertFalse(TodoClosure.shouldNudge(parked, 0, userStopped = false, answerOnly = false, todoToolAvailable = true))
        assertFalse(TodoClosure.shouldNudge(emptyList(), 0, userStopped = false, answerOnly = false, todoToolAvailable = true))
    }

    @Test fun `user stop answer only and missing tool skip the nudge`() {
        assertFalse(TodoClosure.shouldNudge(open, 0, userStopped = true, answerOnly = false, todoToolAvailable = true))
        assertFalse(TodoClosure.shouldNudge(open, 0, userStopped = false, answerOnly = true, todoToolAvailable = true))
        assertFalse(TodoClosure.shouldNudge(open, 0, userStopped = false, answerOnly = false, todoToolAvailable = false))
    }

    @Test fun `nudge names open items and the parking options`() {
        val first = TodoClosure.nudgeText(open, 0)
        assertTrue(first.contains("[in_progress] Ship it"))
        assertFalse(first.contains("[blocked] Waiting"))
        assertTrue(first.contains("blocked"))
        assertTrue(first.contains("deferred"))
        assertTrue(first.contains("Reconcile the task list silently"))
        assertTrue(first.contains("do not replace it with task"))
        assertTrue(first.contains("at most one short trailing line"))
        assertTrue(first.contains("Never end with status only"))
        assertFalse(first.contains("only a short final update"))
    }

    private val deviceFinal = "Status only: the list is closed at 19/20, with manual deep-toggle " +
        "verification blocked pending your check around Option e and the Etiology list anchor. " +
        "No state changed since the fix report above."

    @Test fun `status only final is detected and substantive final is not`() {
        assertTrue(TodoClosure.isStatusOnlyFinal(deviceFinal))
        assertTrue(TodoClosure.isStatusOnlyFinal("Task list updated (14/14 completed)."))
        assertFalse(TodoClosure.isStatusOnlyFinal(
            "Fixed the last line shift by anchoring the mode row; verified in the preview. " +
                "One manual check remains blocked pending your toggle test."))
        assertFalse(TodoClosure.isStatusOnlyFinal("The heading residual was inverted; corrected the sign."))
        assertFalse(TodoClosure.isStatusOnlyFinal(""))
    }

    @Test fun `status only final nudges once unless user asked status`() {
        val parked = listOf(TodoItem("Done", TodoItem.Status.COMPLETED),
            TodoItem("Manual check", TodoItem.Status.BLOCKED))
        assertTrue(TodoClosure.shouldNudgeFinal(parked, 0, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "Look at the last line, fix this"))
        assertFalse(TodoClosure.shouldNudgeFinal(parked, 1, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "fix this"))
        assertFalse(TodoClosure.shouldNudgeFinal(parked, 0, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "status?"))
        assertFalse(TodoClosure.shouldNudgeFinal(parked, 0, userStopped = true, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "fix this"))
    }

    @Test fun `status only nudge demands substantive final leading with outcome`() {
        val text = TodoClosure.nudgeText(emptyList(), 0, deviceFinal, "fix this")
        assertTrue(text.contains("lead with the"))
        assertTrue(text.contains("task outcome"))
        assertTrue(text.contains("at most one"))
        assertTrue(text.contains("Never"))
        assertTrue(text.contains("status only"))
    }
}
