package com.androidharness.app.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam-prep pins for the two highest-risk run() clusters that stay in
 * AgentEngine by design: the `finalGuardsAndCommit` local function
 * (separate bytecode from the run coroutine at the JVM 64 KB method
 * limit; ~55 captured round/run vars, several mutated) and the
 * terminal decision after it (continue/break control flow with
 * side-effecting branches). Neither moves until a state holder/result
 * type exists and event-sequence tests pin the behavior; these
 * source pins lock the guard order and gate conditions so any future
 * extraction — or accidental reorder — fails in CI instead of
 * changing carding, reprompt, commit bytes, or turn termination on
 * device. Order matters: bounded-choice carding runs before the
 * latest-input and self-awareness reprompts (a synthetic ask_user
 * call makes `calls` non-empty, which fences both reprompts), the
 * action-ladder/self-awareness check only sees todo_write-only
 * rounds, and steering wins over the Stop hook and todo closure.
 */
class FinalGuardsOrderTest {

    private fun engine(): String =
        File("src/main/java/com/androidharness/app/agent/AgentEngine.kt").readText()

    private fun region(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        val to = source.indexOf(end, from.coerceAtLeast(0))
        assertTrue("start marker missing: $start", from >= 0)
        assertTrue("end marker missing: $end", to > from)
        return source.substring(from, to)
    }

    private fun assertInOrder(region: String, markers: List<String>) {
        var previous = -1
        for (marker in markers) {
            val at = region.indexOf(marker, previous + 1)
            assertTrue("marker missing or out of order: $marker", at > previous)
            previous = at
        }
    }

    @Test
    fun finalGuardsStayLocalSeparateBytecode() {
        val source = engine()
        // Exactly one definition and one call site; the local-function
        // shape is the bytecode seam, not an accident to inline away.
        assertEquals(1, source.split("suspend fun finalGuardsAndCommit()").size - 1)
        assertEquals(1, source.split("if (finalGuardsAndCommit()) continue").size - 1)
        val guards = region(
            source,
            "// Local suspend function: separate bytecode from the run",
            "if (finalGuardsAndCommit()) continue",
        )
        assertTrue(guards.contains(
            "// Returns true when the round must continue to a reprompt."))
        // The five round vars the terminal decision reads are declared
        // outside the local function and assigned inside it.
        for (decl in listOf(
            "var nudge = Nudge.NONE",
            "var todoItems: List<TodoItem> = emptyList()",
            "var userRequest = \"\"",
            "var hadPriorSubstantiveReport = false",
            "var suppressStatusExtra = false",
        )) {
            val at = source.indexOf(decl)
            assertTrue("decl missing: $decl", at >= 0)
            assertTrue("decl must precede the local function: $decl",
                at < source.indexOf("suspend fun finalGuardsAndCommit()"))
        }
    }

    @Test
    fun finalGuardOrderAndGates() {
        val guards = region(
            engine(),
            "suspend fun finalGuardsAndCommit(): Boolean {",
            "if (finalGuardsAndCommit()) continue",
        )
        assertInOrder(guards, listOf(
            // Nudge classification first; todo/user-request snapshots and
            // status-extra suppression read the pre-guard round state.
            "nudge = nudgeFor(failure != null, text, thinking, calls.isEmpty()",
            "todoItems = todoStore?.takeIf { it.owner.value == sessionId }",
            "userRequest = working.lastOrNull { it.role == Role.USER }",
            "hadPriorSubstantiveReport = priorSubstantiveReport",
            "val closureFlags = todoClosureFlags(failure == null && nudge == Nudge.NONE,",
            "suppressStatusExtra = closureFlags and 1 != 0",
            "if (closureFlags and 2 != 0) priorSubstantiveReport = true",
            // Bounded-choice carding before either reprompt guard.
            "applyBoundedChoice(failure == null && nudge == Nudge.NONE, calls, roundRegistry,",
            // Latest-input then self-awareness reprompt, in finalRepromptTail.
            "val guard = finalRepromptTail(failure == null && nudge == Nudge.NONE, calls,",
            "if (guard.second == 1) latestInputGuardUsed = true",
            "pendingNudgeTail = guard.first",
            // Nudge dispatch last: answer, research/image draft tail, commit.
            "when (nudge) {",
            "Nudge.ANSWER -> {",
            "pendingNudgeTail = \"\\n\\n\" + ANSWER_NUDGE",
            "Nudge.RESEARCH, Nudge.IMAGE -> {",
            "\"\\n\\nYour previous draft (not sent to the user):\\n\"",
            "Nudge.NONE -> if (suppressStatusExtra && calls.isEmpty()) {",
            "val assistant = assistantMessage(conversation.isChat,",
            "text = com.androidharness.app.data.clampForStorage(it.text)",
            "thinking = com.androidharness.app.data.clampForStorage(it.thinking)",
            "working += assistant",
            "publishSide()",
            "emit(AgentEvent.AssistantCommitted(assistant))",
            "return false",
        ))
        // Gate conditions verbatim: carding and both reprompts require a
        // clean, un-nudged round; the reprompts fence on call shape.
        // Helper bodies keep the same gates and order: carding first,
        // latest-input (no calls) before self-awareness (todo_write only).
        val helpers = region(engine(), "private suspend fun applyBoundedChoice(",
            "private fun nudgeFor(")
        assertInOrder(helpers, listOf(
            "BoundedChoiceGuard.eligibleBesideCalls(calls.map { call ->",
            "val parsedChoice = BoundedChoiceGuard.parse(text)",
            "BoundedChoiceGuard.syntheticCall(",
            "\"ask-user-\$turnId-\$iterations\"",
            "StringBuilder(parsedChoice.preamble)",
            "blockedTools - \"ask_user\"",
            "LatestInputGuard.finalReprompt(userRequest, text, latestInputGuardUsed,",
            "SelfAwarenessGuard.finalReprompt(text, guardState,",
            "roundRegistry.names() + \"tool_search\"",
        ))
        assertTrue(helpers.contains("if (calls.isEmpty()) {"))
        assertTrue(helpers.contains("if (calls.all { it.name == \"todo_write\" }) {"))
        assertEquals(1, guards.split("pendingNudgeTail = guard.first").size - 1)
        assertEquals(1, guards.split("return true").size - 1)
    }

    @Test
    fun terminalDecisionOrderAndGates() {
        val terminal = region(
            engine(),
            "if (finalGuardsAndCommit()) continue",
            "// Local suspend function: separate bytecode from the run\n" +
                "            // coroutine, which sits at the JVM 64 KB method limit.\n" +
                "            suspend fun executeRound(): Boolean {",
        )
        assertInOrder(terminal, listOf(
            // Failure ends the turn before any continue path.
            "failure != null -> {",
            "emit(AgentEvent.Error(failure!!, recoverable = recoverableFailure))",
            "nudge != Nudge.NONE -> return 1",
            // Steering (the user spoke) wins over hook and todo closure.
            "calls.isEmpty() && takeSteering() -> return 1",
            // Stop hook: no-calls, hooks on, no stop already requested.
            "calls.isEmpty() && hooksActive && runContext.stopRequested.get() == null && run {",
            "hook(com.androidharness.app.config.HookEvents.STOP,",
            "val reason = stop.keepGoing ?: return@run false",
            "stopHookActive = true",
            "pendingNudgeTail = \"\\n\\nStop hook feedback:\\n\$reason\"",
            // Todo closure send-back, fenced on the suppressed-extra flag.
            "calls.isEmpty() && !conversation.isChat && !suppressStatusExtra && run {",
            "TodoClosure.shouldNudgeFinal(todoItems, todoClosureNudges,",
            "userStopped = runContext.stopRequested.get() != null,",
            "todoToolAvailable = roundRegistry.get(\"todo_write\") != null,",
            "pendingNudgeTail = \"\\n\\n\" + TodoClosure.nudgeText(todoItems, todoClosureNudges,",
            "todoClosureNudges++",
            // Finished is the last no-calls branch; calls fall through to
            // executeRound below the when.
            "calls.isEmpty() -> {",
            "emit(AgentEvent.Finished(emptyAnswerReason(text.toString(), thinking.toString(), lastFinishReason, reasoningTokens)))",
        ))
        // Decision codes: 0 finished, 1 continue, 2 error, 3 execute.
        assertTrue(terminal.contains("when (endOfTurnDecision()) { 0, 2 -> break; 1 -> continue }"))
        assertTrue(terminal.contains("return 3"))
    }
}
