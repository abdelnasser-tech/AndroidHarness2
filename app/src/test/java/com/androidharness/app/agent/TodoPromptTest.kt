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
        assertTrue(first.contains("leading with the outcome in the first sentence"))
        assertTrue(first.contains("at most one short trailing line"))
        assertTrue(first.contains("Never end with status only"))
        assertFalse(first.contains("only a short final update"))
    }

    private val deviceFinal = "Status only: the list is closed at 30/31, with manual toggle " +
        "verification (Brake para-to-para gap and Option e) blocked pending your check. " +
        "No state changed since the paragap/v4.2 report above."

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

    @Test fun `status only opener wins over outcome words in parked item names`() {
        assertTrue(TodoClosure.isStatusOnlyFinal(deviceFinal))
        assertTrue(TodoClosure.isStatusOnlyFinal(
            "Status only: fixed and verified build delivered, list closed at 30/31, " +
                "manual check blocked. No state changed since the report above."))
    }

    @Test fun `status only extra after substantive report is suppressed not nudged`() {
        val parked = listOf(TodoItem("Done", TodoItem.Status.COMPLETED),
            TodoItem("Manual toggle verification", TodoItem.Status.BLOCKED),
            TodoItem("Polish later", TodoItem.Status.DEFERRED))
        assertTrue(TodoClosure.shouldSuppressStatusOnlyExtra(parked, deviceFinal,
            "fix the paragap", priorSubstantiveReport = true))
        assertFalse(TodoClosure.shouldNudgeFinal(parked, 0, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "fix the paragap",
            priorSubstantiveReport = true))
        // No prior report: the status final is the only answer, send it back.
        assertFalse(TodoClosure.shouldSuppressStatusOnlyExtra(parked, deviceFinal,
            "fix the paragap", priorSubstantiveReport = false))
        assertTrue(TodoClosure.shouldNudgeFinal(parked, 0, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "fix the paragap",
            priorSubstantiveReport = false))
        // Open work remains: not suppressed, the send-back can still finish it.
        assertFalse(TodoClosure.shouldSuppressStatusOnlyExtra(open, deviceFinal,
            "fix the paragap", priorSubstantiveReport = true))
        assertTrue(TodoClosure.shouldNudgeFinal(open, 0, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = deviceFinal, userRequest = "fix the paragap",
            priorSubstantiveReport = true))
        // The user asked for status: the status text is the answer, keep it.
        assertFalse(TodoClosure.shouldSuppressStatusOnlyExtra(parked, deviceFinal,
            "status?", priorSubstantiveReport = true))
    }

    @Test fun `substantive final with open items gets one silent hygiene nudge`() {
        // Screenshot state: final delivered, pill still 2/4 with an
        // in-progress and a pending item. One silent reconciliation
        // round syncs the list; no second final, no false completion.
        val screenshot = listOf(
            TodoItem("Audit", TodoItem.Status.COMPLETED),
            TodoItem("Evidence", TodoItem.Status.COMPLETED),
            TodoItem("Cost math", TodoItem.Status.IN_PROGRESS),
            TodoItem("Fix and spec", TodoItem.Status.PENDING))
        val report = "Delivered: continuing at 22m spacing is about breakeven " +
            "against the cold return, and the fix spec is ready to build."
        assertTrue(TodoClosure.shouldNudgeFinal(screenshot, 0, userStopped = false,
            answerOnly = false, todoToolAvailable = true, finalText = report,
            userRequest = "prompt for ah2"))
        // Once only, and never when stopped, answer-only, tool-less,
        // parked-only, or the user asked for status.
        assertFalse(TodoClosure.shouldNudgeFinal(screenshot, 1, userStopped = false,
            answerOnly = false, todoToolAvailable = true, finalText = report,
            userRequest = "prompt for ah2"))
        assertFalse(TodoClosure.shouldNudgeFinal(screenshot, 0, userStopped = true,
            answerOnly = false, todoToolAvailable = true, finalText = report,
            userRequest = "prompt for ah2"))
        assertFalse(TodoClosure.shouldNudgeFinal(screenshot, 0, userStopped = false,
            answerOnly = true, todoToolAvailable = true, finalText = report,
            userRequest = "prompt for ah2"))
        assertFalse(TodoClosure.shouldNudgeFinal(screenshot, 0, userStopped = false,
            answerOnly = false, todoToolAvailable = false, finalText = report,
            userRequest = "prompt for ah2"))
        assertFalse(TodoClosure.shouldNudgeFinal(screenshot, 0, userStopped = false,
            answerOnly = false, todoToolAvailable = true, finalText = report,
            userRequest = "status?"))
        val parkedOnly = listOf(TodoItem("Done", TodoItem.Status.COMPLETED),
            TodoItem("Manual check", TodoItem.Status.BLOCKED))
        assertFalse(TodoClosure.shouldNudgeFinal(parkedOnly, 0, userStopped = false,
            answerOnly = false, todoToolAvailable = true, finalText = report,
            userRequest = "fix it"))
        // Hygiene text: delivered final stands, reconcile silently,
        // never falsely complete, end with no text.
        val hygiene = TodoClosure.nudgeText(screenshot, 0, report, "prompt for ah2")
        assertTrue(hygiene.contains("already delivered"))
        assertTrue(hygiene.contains("do not send another final"))
        assertTrue(hygiene.contains("Never mark unfinished work completed"))
        assertTrue(hygiene.contains("Cost math"))
        assertTrue(hygiene.contains("end with no text"))
        // An empty ending with open items can still be sent back for the answer.
        assertTrue(TodoClosure.shouldNudgeFinal(open, 0, userStopped = false, answerOnly = false,
            todoToolAvailable = true, finalText = "", userRequest = "fix it"))
    }

    @Test fun `only final candidate reports count as prior substantive`() {
        val report = "Native Reading eliminates the gap at the cost of the Reading-only image CSS. " +
            "Do you prefer 10px between paragraphs in both modes, or 0px in both modes?"
        assertTrue(TodoClosure.isSubstantiveReport(report, finalCandidate = true))
        assertFalse(TodoClosure.isSubstantiveReport(report, finalCandidate = false))
        assertFalse(TodoClosure.isSubstantiveReport(
            "Checking the three screenshots and mapping exactly where rendering stops now.",
            finalCandidate = true))
        assertFalse(TodoClosure.isSubstantiveReport(deviceFinal, finalCandidate = true))
    }

    @Test fun `status only nudge demands substantive final leading with outcome`() {
        val text = TodoClosure.nudgeText(emptyList(), 0, deviceFinal, "fix this")
        assertTrue(text.contains("first"))
        assertTrue(text.contains("sentence leads with the task outcome"))
        assertTrue(text.contains("Do not"))
        assertTrue(text.contains("open with status only"))
        assertTrue(text.contains("at most one"))
        assertTrue(text.contains("closing the list is never the answer"))
        val afterReport = TodoClosure.nudgeText(open, 0, deviceFinal, "fix this",
            priorSubstantiveReport = true)
        assertTrue(afterReport.contains("do not repeat it"))
        assertTrue(afterReport.contains("leading with that substance"))
    }

    @Test fun `short repeat after post-final continuation is suppressed correction shows`() {
        val repeat = "Verified at 1:42 PM: DroidDeck remains locked (suspended=true). " +
            "Goal 30, daily 0, lock still active, and Komikku, Joey, AyuGram, and Instagram all remain LOCKED."
        assertTrue(TodoClosure.shouldSuppressPostFinalRepeat(repeat, "update your rules",
            priorSubstantiveReport = true, postFinalContinuation = true))
        assertFalse(TodoClosure.shouldSuppressPostFinalRepeat(
            "Correction: verification failed, DroidDeck is not locked.", "update your rules",
            priorSubstantiveReport = true, postFinalContinuation = true))
        assertFalse(TodoClosure.shouldSuppressPostFinalRepeat(repeat, "update your rules",
            priorSubstantiveReport = true, postFinalContinuation = false))
        assertFalse(TodoClosure.shouldSuppressPostFinalRepeat(repeat, "update your rules",
            priorSubstantiveReport = false, postFinalContinuation = true))
        assertFalse(TodoClosure.shouldSuppressPostFinalRepeat(repeat, "status?",
            priorSubstantiveReport = true, postFinalContinuation = true))
        // Correction phrasing without not/wrong/failed still shows.
        for (correction in listOf(
            "Verified: mismatch found, DroidDeck is still unlocked.",
            "Check shows a discrepancy in the lock state.",
        )) {
            assertFalse(TodoClosure.shouldSuppressPostFinalRepeat(correction,
                "update your rules", priorSubstantiveReport = true,
                postFinalContinuation = true))
        }
    }

}
