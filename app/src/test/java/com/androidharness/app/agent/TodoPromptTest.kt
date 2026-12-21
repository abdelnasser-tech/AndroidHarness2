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
        assertTrue(TodoPrompt.format(items, carriedOver = true).contains("carried over from the previous run"))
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

    @Test fun `open items nudge at most twice`() {
        assertTrue(TodoClosure.shouldNudge(open, 0, userStopped = false, answerOnly = false, todoToolAvailable = true))
        assertTrue(TodoClosure.shouldNudge(open, 1, userStopped = false, answerOnly = false, todoToolAvailable = true))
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
        assertTrue(first.contains("do not repeat it"))
        assertFalse(first.contains("last closure reminder"))
        assertTrue(TodoClosure.nudgeText(open, 1).contains("last closure reminder"))
    }
}
