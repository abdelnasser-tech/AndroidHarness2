package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class QuestionAutoContinueTest {
    @Test fun withoutAHintTheFirstOptionIsRecommended() {
        val result = QuestionAutoContinue.resolve(listOf("Room", "SQLDelight"), emptyList(), multiSelect = false)
        assertEquals(listOf("Room", "SQLDelight"), result.labels)
        assertEquals(listOf(0), result.recommended)
    }

    @Test fun theModelCanNameTheRecommendationByTextOrByNumber() {
        val options = listOf("Keep both", "Use the new file", "Use the old file")
        assertEquals(listOf(1), QuestionAutoContinue.resolve(options, listOf("use the NEW file"), false).recommended)
        assertEquals(listOf(2), QuestionAutoContinue.resolve(options, listOf("3"), false).recommended)
        assertEquals(listOf(0), QuestionAutoContinue.resolve(options, listOf("something else", "9"), false).recommended)
    }

    @Test fun aRecommendedMarkerInTheLabelCountsAndIsRemovedFromTheText() {
        val result = QuestionAutoContinue.resolve(listOf("Skip", "Retry (Recommended)", "Abort [recommended]"), emptyList(), multiSelect = false)
        assertEquals(listOf("Skip", "Retry", "Abort"), result.labels)
        assertEquals(listOf(1), result.recommended)
    }

    @Test fun aSingleChoiceKeepsOneRecommendationAndAMultipleChoiceKeepsAll() {
        val options = listOf("Tests", "Docs", "Lint")
        assertEquals(listOf(0), QuestionAutoContinue.resolve(options, listOf("Tests", "Lint"), false).recommended)
        assertEquals(listOf(0, 2), QuestionAutoContinue.resolve(options, listOf("Lint", "Tests"), true).recommended)
    }

    @Test fun aQuestionWithoutOptionsRecommendsNothing() {
        val result = QuestionAutoContinue.resolve(emptyList(), listOf("1"), multiSelect = false)
        assertTrue(result.labels.isEmpty() && result.recommended.isEmpty())
        assertNull(QuestionAutoContinue.answer(QuestionRequest("c", "What name?", emptyList())))
    }

    @Test fun theAnswerJoinsTheRecommendedOptions() {
        assertEquals("Docs", QuestionAutoContinue.answer(QuestionRequest("c", "Next?", listOf("Tests", "Docs"), recommended = listOf(1))))
        assertEquals("Tests; Lint", QuestionAutoContinue.answer(
            QuestionRequest("c", "Next?", listOf("Tests", "Docs", "Lint"), multiSelect = true, recommended = listOf(0, 2))))
    }

    @Test fun theModelIsToldNoPersonMadeTheChoice() {
        val text = QuestionAutoContinue.toolResult("Docs")
        assertTrue(text.contains("Docs"))
        assertTrue(text.contains("not the user's own choice"))
        assertFalse(text.startsWith("The user answered"))
    }

    @Test fun everyAskUserResultIsFramedAsAContinuationNotANewRequest() {
        // Device loop (4.1-78): the bare answer result re-armed the
        // end-of-turn checklist card three times. Both the person's
        // answer and the auto-continue result carry the marker, with
        // the answer text first and intact.
        val answered = QuestionAutoContinue.answeredToolResult("Search optimization - acknowledged")
        assertTrue(answered.startsWith("The user answered: Search optimization - acknowledged\n"))
        assertTrue(answered.endsWith(QuestionAutoContinue.CONTINUATION_MARKER))
        assertTrue(QuestionAutoContinue.CONTINUATION_MARKER.contains("continuation of the current turn"))
        assertTrue(QuestionAutoContinue.CONTINUATION_MARKER.contains("not a new request"))
        assertTrue(QuestionAutoContinue.toolResult("Docs")
            .endsWith(QuestionAutoContinue.CONTINUATION_MARKER))
    }

    @Test fun theCountdownReadsAsMinutesAndSeconds() {
        assertEquals("5:00", QuestionAutoContinue.remaining(300_000, 0))
        assertEquals("1:01", QuestionAutoContinue.remaining(61_000, 0))
        assertEquals("0:01", QuestionAutoContinue.remaining(999, 0))
        assertEquals("0:00", QuestionAutoContinue.remaining(1_000, 5_000))
    }

    @Test fun theDefaultWaitIsFiveMinutes() {
        assertEquals(5 * 60 * 1000L, QuestionAutoContinue.DELAY_MS)
    }

    @Test fun anUnansweredQuestionExpiresAfterTheDelay() = runBlocking {
        val open = MutableStateFlow(true)
        var expired = false
        val askedAt = System.currentTimeMillis()
        withTimeout(5_000) {
            QuestionAutoContinue.watch(askedAt, MutableStateFlow(true), open,
                onDeadline = {}, onExpired = { expired = true; open.value = false }, delayMs = 60)
        }
        assertTrue(expired)
        assertTrue(System.currentTimeMillis() - askedAt >= 55)
    }

    @Test fun theDeadlineStartsWhenTheQuestionWasAsked() = runBlocking {
        val deadlines = Collections.synchronizedList(mutableListOf<Long?>())
        val open = MutableStateFlow(true)
        val askedAt = System.currentTimeMillis() - 100
        val job = launch {
            QuestionAutoContinue.watch(askedAt, MutableStateFlow(true), open,
                onDeadline = { deadlines += it }, onExpired = { open.value = false }, delayMs = 160)
        }
        withTimeout(5_000) { job.join() }
        assertEquals(listOf<Long?>(askedAt + 160), deadlines.toList())
    }

    @Test fun anAnsweredQuestionNeverExpires() = runBlocking {
        val open = MutableStateFlow(true)
        var expired = false
        // Synchronize on the countdown actually starting instead of racing a
        // fixed sleep against it: on a loaded CI box a >120ms stall between
        // launch and close let the 150ms countdown expire first.
        val counting = CompletableDeferred<Unit>()
        val job = launch {
            QuestionAutoContinue.watch(System.currentTimeMillis(), MutableStateFlow(true), open,
                onDeadline = { counting.complete(Unit) }, onExpired = { expired = true }, delayMs = 5_000)
        }
        withTimeout(5_000) { counting.await() }
        open.value = false
        withTimeout(5_000) { job.join() }
        assertFalse(expired)
    }

    @Test fun turnedOffMeansNoCountdownAtAll() = runBlocking {
        val deadlines = Collections.synchronizedList(mutableListOf<Long?>())
        var expired = false
        val job = launch {
            QuestionAutoContinue.watch(System.currentTimeMillis(), MutableStateFlow(false), MutableStateFlow(true),
                onDeadline = { deadlines += it }, onExpired = { expired = true }, delayMs = 50)
        }
        // Wait until the off state has actually been published, then give a
        // would-be 50ms countdown several chances to fire.
        withTimeout(5_000) { while (deadlines.isEmpty()) delay(5) }
        delay(200)
        job.cancel()
        assertFalse(expired)
        assertEquals(listOf<Long?>(null), deadlines.toList())
    }

    @Test fun turningItOffCancelsTheCountdownAndTurningItOnStartsAFreshOne() = runBlocking {
        val deadlines = Collections.synchronizedList(mutableListOf<Long?>())
        val enabled = MutableStateFlow(true)
        val open = MutableStateFlow(true)
        var expiredAt = 0L
        val job = launch {
            QuestionAutoContinue.watch(System.currentTimeMillis(), enabled, open,
                onDeadline = { deadlines += it }, onExpired = { expiredAt = System.currentTimeMillis(); open.value = false }, delayMs = 400)
        }
        // Synchronize on each published deadline instead of fixed sleeps: a CI
        // stall between launch and toggle could let the first countdown fire.
        withTimeout(5_000) { while (deadlines.size < 1) delay(5) }
        enabled.value = false
        withTimeout(5_000) { while (deadlines.size < 2) delay(5) }
        delay(600)
        assertEquals("the old countdown must not fire while the setting is off", 0L, expiredAt)
        val reenabled = System.currentTimeMillis()
        enabled.value = true
        withTimeout(5_000) { job.join() }
        assertTrue("a fresh wait starts when it is turned back on", expiredAt - reenabled >= 390)
        assertEquals(3, deadlines.size)
        assertNull(deadlines[1])
        assertTrue(deadlines[2]!! >= reenabled + 400)
    }

    private fun request(
        question: String,
        options: List<String>,
        recommended: List<Int> = listOf(0),
        multiSelect: Boolean = false,
        descriptions: List<String?> = emptyList(),
    ) = QuestionRequest("c", question, options, multiSelect, recommended, descriptions)

    @Test fun reversibleLowRiskQuestionsMayAutoContinue() {
        // Device shape: apply webblock rules, snapshots saved, reversible.
        val webblock = request(
            "Apply the webblock rules? Snapshots are saved and this can be reverted.",
            listOf("Apply", "Not now"),
        )
        assertEquals(QuestionAutoContinue.Risk.LOW, QuestionAutoContinue.risk(webblock))
        assertTrue(QuestionAutoContinue.autoContinueAllowed(webblock))
        assertTrue(QuestionAutoContinue.autoContinueAllowed(
            request("Which database library?", listOf("Room", "SQLDelight"))))
        assertTrue(QuestionAutoContinue.autoContinueAllowed(
            request("Which checks should run?", listOf("Tests", "Docs", "Lint"),
                recommended = listOf(0, 2), multiSelect = true)))
    }

    @Test fun silenceNeverApprovesDestructiveOrIrreversibleActions() {
        val cases = listOf(
            request("Delete all backups?", listOf("Yes, delete everything", "No")),
            // Noun answer: no verb in the recommendation, still approval.
            request("Which database should I drop?", listOf("staging", "production")),
            // Risky recommended label under a benign-sounding question.
            request("Which cleanup?", listOf("Delete all backups", "Skip")),
            request("Run it with sudo?", listOf("Yes", "No")),
            request("Buy the plan?", listOf("Buy now", "Later")),
            request("Grant accessibility permission?", listOf("Allow", "Deny")),
            request("Share the API key with the plugin?", listOf("Share it", "No")),
            request("The request got a 403 user_blocked. Resubmit it unchanged?", listOf("Resubmit", "Stop")),
            request("Bypass the filter to retry?", listOf("Yes", "No")),
            request("Publish the post?", listOf("Publish", "Keep draft")),
            request("Force push to main?", listOf("Yes", "No")),
            request("This cannot be undone. Continue?", listOf("Continue", "Cancel")),
            // A safe-sounding start does not launder a destructive tail.
            request("Which files stay?", listOf("Keep the new file, delete the old", "Keep both")),
        )
        for (case in cases) {
            assertEquals(case.question, QuestionAutoContinue.Risk.HIGH, QuestionAutoContinue.risk(case))
            assertFalse(case.question, QuestionAutoContinue.autoContinueAllowed(case))
            assertTrue(case.question, QuestionAutoContinue.highRiskCategory(case) != null)
        }
    }

    @Test fun highRiskCategoriesNameTheReason() {
        assertEquals("destructive", QuestionAutoContinue.highRiskCategory(
            request("Delete all backups?", listOf("Yes", "No"))))
        assertEquals("policy-blocked resubmission", QuestionAutoContinue.highRiskCategory(
            request("It returned 403 user_blocked; resubmit unchanged?", listOf("Yes", "No"))))
        assertEquals("purchase or payment", QuestionAutoContinue.highRiskCategory(
            request("Checkout now?", listOf("Yes", "No"))))
        assertNull(QuestionAutoContinue.highRiskCategory(
            request("Use Room or SQLDelight?", listOf("Room", "SQLDelight"))))
    }

    @Test fun aRecommendedSafeDeclineMayAutoContinue() {
        // Continuing with the decline is the safe outcome, even when the
        // question itself is high-risk.
        for (label in listOf("Keep both", "Don't delete", "Cancel", "No", "Leave as is", "Not now")) {
            val case = request("Delete all backups?", listOf(label, "Yes, delete everything"))
            assertTrue(label, QuestionAutoContinue.autoContinueAllowed(case))
        }
    }

    @Test fun oneHighRiskRecommendationBlocksAMultiSelect() {
        val case = request(
            "Which cleanup steps?",
            listOf("Run tests", "Delete old snapshots", "Update docs"),
            recommended = listOf(0, 1), multiSelect = true,
        )
        assertFalse(QuestionAutoContinue.autoContinueAllowed(case))
    }

    @Test fun aRiskyDescriptionBlocksEvenWithABlandLabel() {
        val case = request(
            "Which option?",
            listOf("Option A", "Option B"),
            descriptions = listOf("Deletes every saved snapshot first", "Keeps everything"),
        )
        assertFalse(QuestionAutoContinue.autoContinueAllowed(case))
    }

    @Test fun noOptionsOrNoRecommendationNeverAutoContinues() {
        assertFalse(QuestionAutoContinue.autoContinueAllowed(
            request("What name?", emptyList(), recommended = emptyList())))
        assertFalse(QuestionAutoContinue.autoContinueAllowed(
            request("Which one?", listOf("A", "B"), recommended = emptyList())))
    }

    @Test fun promptLineStatesTheRiskClassifierRuleNotAnUnconditionalPromise() {
        val line = QuestionAutoContinue.PROMPT_LINE
        assertTrue(line.contains("only if safe/reversible"))
        assertTrue(line.contains("may continue with the recommended option"))
        assertTrue(line.contains("5 minutes"))
        // The pre-r14 unconditional claim must not survive in any form.
        assertFalse(line.contains("the app continues with"))
        // Every never-category the line names is one the classifier
        // actually blocks, and a safe/reversible question may continue.
        val blocked = listOf(
            "destructive" to request("Delete all backups?", listOf("Yes", "No")),
            "privileged" to request("Run it with sudo?", listOf("Yes", "No")),
            "permission/credential" to
                request("Grant accessibility permission?", listOf("Allow", "Deny")),
            "purchase" to request("Buy the plan?", listOf("Buy now", "Later")),
            "policy-blocked" to request(
                "The request got a 403 user_blocked. Resubmit it unchanged?",
                listOf("Resubmit", "Stop")),
            "publish/external" to request("Publish the post?", listOf("Publish", "Keep draft")),
        )
        for ((word, case) in blocked) {
            assertTrue(word, line.contains(word))
            assertFalse(case.question, QuestionAutoContinue.autoContinueAllowed(case))
        }
        // Credential sharing is the other half of permission/credential.
        assertFalse(QuestionAutoContinue.autoContinueAllowed(
            request("Share the API key with the plugin?", listOf("Share it", "No"))))
        assertTrue(QuestionAutoContinue.autoContinueAllowed(
            request("Which database library?", listOf("Room", "SQLDelight"))))
    }

    @Test fun existingChatsAdoptTheNewLineAppendOnlyAndSettingOffIsByteNeutral() {
        // The line rides the identity stable section: a chat committed
        // under the old wording adopts the new one as exactly one
        // superseding append at the end of history, then never again,
        // so no earlier cached byte is rewritten.
        val oldLine = "Questions auto-continue: if nobody answers ask_user within " +
            "5 minutes the app continues with the recommended option."
        val oldIdentity = "model line\n\n" + oldLine + "\n"
        val newIdentity = "model line\n\n" + QuestionAutoContinue.PROMPT_LINE + "\n"
        val history = mutableListOf(ChatMessage(Role.USER, "hi"))
        history += HarnessContext.appendIfChanged(history, "identity", oldIdentity)!!
        history += ChatMessage(Role.ASSISTANT, "hello")
        val adopted = HarnessContext.appendIfChanged(history, "identity", newIdentity)
        assertNotNull(adopted)
        assertTrue(adopted!!.text.contains(QuestionAutoContinue.PROMPT_LINE))
        assertTrue(adopted.text.contains("newer one wins"))
        history += adopted
        assertNull(HarnessContext.appendIfChanged(history, "identity", newIdentity))
        // Setting off: the line is absent before and after, so the
        // identity bytes are unchanged and adoption appends nothing.
        val offHistory = mutableListOf<ChatMessage>()
        offHistory += HarnessContext.appendIfChanged(offHistory, "identity", "model line\n")!!
        assertNull(HarnessContext.appendIfChanged(offHistory, "identity", "model line\n"))
    }
}
