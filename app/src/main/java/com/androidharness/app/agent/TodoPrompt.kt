package com.androidharness.app.agent

/** Renders the live todo list for the system prompt tail. */
object TodoPrompt {

    /** One-line count, such as "7/8 completed, 1 blocked" or "2/5 completed, 3 open". */
    fun summary(items: List<TodoItem>): String {
        val done = items.count { it.status == TodoItem.Status.COMPLETED }
        val blocked = items.count { it.status == TodoItem.Status.BLOCKED }
        val deferred = items.count { it.status == TodoItem.Status.DEFERRED }
        val open = items.count { it.status.open }
        return buildString {
            append(done).append('/').append(items.size).append(" completed")
            if (blocked > 0) append(", ").append(blocked).append(" blocked")
            if (deferred > 0) append(", ").append(deferred).append(" deferred")
            if (open > 0) append(", ").append(open).append(" open")
        }
    }

    fun format(items: List<TodoItem>, roundsWithoutUpdate: Int = 0, carriedOver: Boolean = false): String {
        if (items.isEmpty()) return ""
        return buildString {
            append("Current task list (").append(summary(items))
            append("; update via todo_write only when a status actually changes; never repeat an unchanged list. ")
            append("This list covers the current request only, at most ")
            append(TodoStore.MAX_ACTIVE_ITEMS).append(" items; completed history is archived at the next request, do not re-add it):\n")
            for (item in items) {
                append("- [").append(item.status.name.lowercase()).append("] ")
                    .append(item.content)
                if (item.status == TodoItem.Status.BLOCKED) {
                    append(" (reason: ").append(item.reason)
                        .append("; owner: ").append(item.owner)
                        .append("; next: ").append(item.nextAction).append(')')
                }
                append('\n')
            }
            if (carriedOver) {
                append("Only these blocked or deferred items carried over from the previous request; ")
                append("completed and open history was archived. Start a fresh list for the new request ")
                append("with todo_write, restating a carried item only if it is still relevant; ")
                append("a carried item you omit is dropped. Do not re-add completed history.\n")
            }
            if (items.any { it.status == TodoItem.Status.BLOCKED }) {
                append("Blocked items: recheck the stated gate/blocker against latest tool evidence; ")
                append("if it passed or changed, update status/reason in same round, never leave stale blocked. ")
                append("Blocked requires reason, owner, and next_action fields; incomplete blocked downgrades to deferred at turn end.\n")
            }
            if (roundsWithoutUpdate >= 3 && items.any { it.status.open }) {
                // No round count in the text: a number that increments every
                // round rewrites the system prompt tail and breaks the
                // cached prefix for the whole history after it.
                append("Progress check: the task list has not been updated for several tool rounds. ")
                append("If a milestone or current task actually changed, update todo_write in the same round as the next substantive tool; otherwise do substantive work or answer. Never make todo_write the only call in a round unless it is the final completion update. ")
                append("Only mark work completed when tool results support it; keep unfinished or failed work open, or mark it blocked or deferred when it genuinely cannot proceed now.\n")
            }
        }
    }
}

/**
 * End-of-turn closure gate. A status-only final that is the turn's only
 * answer gets one send-back for the substantive outcome. A substantive
 * final with open items left gets one silent stop-time hygiene round:
 * the report already delivered, so the send-back asks only for a
 * todo_write reconciliation (verified work completed, genuinely
 * unfinished work blocked or deferred, never falsely completed) and
 * no second final. Without it the pill kept showing 2/4 active after
 * a delivered final. The nudge rides the ephemeral tail only. When a substantive report was
 * already shown this turn and only blocked or deferred items remain, a
 * later status-only extra is suppressed outright instead of nudged, so
 * list closure never produces another final. The send-back rides the
 * ephemeral tail of the next request (append-only), so earlier history
 * bytes and the cached prefix stay untouched.
 */
object TodoClosure {
    const val MAX_NUDGES = 1

    fun openItems(items: List<TodoItem>): List<TodoItem> = items.filter { it.status.open }

    fun shouldNudge(
        items: List<TodoItem>,
        nudgesUsed: Int,
        userStopped: Boolean,
        answerOnly: Boolean,
        todoToolAvailable: Boolean,
    ): Boolean = todoToolAvailable && !userStopped && !answerOnly &&
        nudgesUsed < MAX_NUDGES && openItems(items).isNotEmpty()

    /**
     * True when [text] reports only task list state: counts, closed or
     * open items, blocked or deferred parking, no state changed. A final
     * that opens by declaring itself status only is status only however
     * many outcome words the parked item names contain: the device text
     * "Status only: the list is closed at 30/31, with manual toggle
     * verification (Brake para-to-para gap and Option e) blocked pending
     * your check. No state changed since the paragap/v4.2 report above."
     * names verification and a report, and is still only list state.
     * Otherwise, a final that also states an outcome, finding, change,
     * or verification in a sentence of its own is substantive.
     */
    fun isStatusOnlyFinal(text: String): Boolean {
        val body = text.trim()
        if (body.isEmpty()) return false
        val lower = body.lowercase()
        if (lower.startsWith("status only")) return true
        if (body.length > 1_200) return false
        val listLanguage = listOf(
            "task list", "the list is", "list closed", "list is closed",
            "no state changed", "nothing changed since", "items remain", "item remains",
        ).any { it in lower } || Regex("""\b\d+/\d+\b""").containsMatchIn(lower) &&
            listOf("blocked", "deferred", "completed", "open").any { it in lower }
        if (!listLanguage) return false
        // Any sentence carrying real outcome content makes it substantive,
        // unless that sentence is itself about the list or a parked item.
        val outcome = listOf(
            "fixed", "changed ", "updated ", "added ", "removed ", "verified", "tested",
            "tests pass", "build", "found ", "cause", "because", "file", "commit",
            "installed", "delivered", "result", "works", "broken", "error", "warning",
        )
        val sentences = lower.split(Regex("""(?<=[.!?])\s+|\n+""")).filter { it.isNotBlank() }
        return sentences.isNotEmpty() && sentences.none { sentence ->
            outcome.any { it in sentence } &&
                listOf("task list", "the list", "blocked", "deferred", "status only",
                    "no state changed", "nothing changed", "not changed").none { it in sentence }
        }
    }

    /**
     * True when [text] can stand as the turn's substantive report, so a
     * later status-only extra adds nothing. Only final candidates count:
     * narration beside substantive tool calls is not a report, which the
     * caller enforces by passing [finalCandidate].
     */
    fun isSubstantiveReport(text: String, finalCandidate: Boolean): Boolean {
        if (!finalCandidate || isStatusOnlyFinal(text)) return false
        val body = text.trim()
        if (body.length < 40) return false
        if (body.length >= 240) return true
        val lower = body.lowercase()
        return listOf(
            "fixed", "verified", "found ", "cause", "changed", "updated", "added", "removed",
            "tested", "build", "commit", "delivered", "works", "broken", "error", "result",
            "prefer", "choose", "option",
        ).any { it in lower }
    }

    /** True when the user actually asked for status, so a status final is the answer. */
    fun userAskedStatus(request: String): Boolean {
        val lower = request.lowercase()
        return listOf(
            "status", "task list", "todo", "to-do", "progress report", "where are we",
            "what is left", "what's left", "remaining items", "open items",
        ).any { it in lower }
    }

    /**
     * True when this status-only text is an extra after a substantive
     * report already shown this turn, with nothing left but blocked,
     * deferred, or completed items. It is discarded, not nudged: the
     * user already has the outcome, and a send-back would only buy a
     * repeated report at full request cost.
     */
    /**
     * Short repeat after a harness-manufactured post-final continuation
     * (verify-on-stop or todo hygiene). The substantive final already
     * stands; a brief confirmation adds nothing and buries it as the
     * last visible message (Dec 30, 2026: full final, verification
     * round, two-line status repeat). Corrections, failures, and
     * blockers still show. User-asked status still shows.
     */
    fun shouldSuppressPostFinalRepeat(
        finalText: String,
        userRequest: String,
        priorSubstantiveReport: Boolean,
        postFinalContinuation: Boolean,
    ): Boolean {
        if (!priorSubstantiveReport || !postFinalContinuation) return false
        if (userAskedStatus(userRequest)) return false
        val body = finalText.trim()
        if (body.isEmpty() || body.length >= 600) return false
        val lower = body.lowercase()
        val correction = listOf(
            "correction", "actually", "was wrong", "is wrong", "failed", "failure",
            "error", "blocked", "unverified", "not verified", "did not", "does not",
            "still broken", "contradict", "revert", "undo",
            // Correction phrasing without not/wrong/failed (4.1-171).
            "mismatch", "still unlocked", "still locked", "discrepancy",
            "doesn't match", "do not match", "inconsistent",
        ).any { it in lower }
        return !correction
    }

    fun shouldSuppressStatusOnlyExtra(
        items: List<TodoItem>,
        finalText: String,
        userRequest: String,
        priorSubstantiveReport: Boolean,
    ): Boolean = priorSubstantiveReport && openItems(items).isEmpty() &&
        isStatusOnlyFinal(finalText) && !userAskedStatus(userRequest)

    /**
     * One send-back per turn at most: a status-only final with no prior
     * report, an empty or fragmentary ending with open items, or a
     * substantive final that left open items behind (silent hygiene
     * reconciliation only, the delivered report stands). A status-only
     * extra after a substantive report with only parked items left is
     * suppressed by [shouldSuppressStatusOnlyExtra] rather than nudged.
     */
    fun shouldNudgeFinal(
        items: List<TodoItem>,
        nudgesUsed: Int,
        userStopped: Boolean,
        answerOnly: Boolean,
        todoToolAvailable: Boolean,
        finalText: String,
        userRequest: String,
        priorSubstantiveReport: Boolean = false,
    ): Boolean {
        if (userStopped || nudgesUsed >= MAX_NUDGES) return false
        if (isStatusOnlyFinal(finalText)) {
            if (userAskedStatus(userRequest)) return false
            return !shouldSuppressStatusOnlyExtra(items, finalText, userRequest, priorSubstantiveReport)
        }
        // Substantive final delivered but the list still shows open
        // work: one silent reconciliation round syncs the pill. The
        // nudge text forbids a second final, and any status-only extra
        // after it is suppressed, so this cannot recreate the extra
        // status message. Parked-only lists need nothing.
        if (finalText.isNotBlank()) {
            return !userAskedStatus(userRequest) &&
                shouldNudge(items, nudgesUsed, userStopped, answerOnly, todoToolAvailable)
        }
        return shouldNudge(items, nudgesUsed, userStopped, answerOnly, todoToolAvailable)
    }

    fun nudgeText(
        items: List<TodoItem>,
        nudgesUsed: Int,
        finalText: String = "",
        userRequest: String = "",
        priorSubstantiveReport: Boolean = false,
    ): String = buildString {
        if (isStatusOnlyFinal(finalText) && !userAskedStatus(userRequest)) {
            append("[Final answer] Your last message reported only task list status. The user asked for the ")
            append("work or the report, not the list. Give the substantive final answer now: the first ")
            append("sentence leads with the task outcome, then findings, what changed, what you verified, ")
            append("and the next action the user needs to take, from evidence already gathered. Do not ")
            append("open with status only, list counts, a closed list, a blocked item, or no state ")
            append("changed. Task list status gets at most one short trailing line, and only when a ")
            append("blocked or deferred item needs the user. ")
            if (priorSubstantiveReport) {
                append("A substantive report was already shown this turn; do not repeat it, add only the ")
                append("missing outcome, blocker, or next user action, still leading with that substance. ")
            }
            append("Reconcile the task list silently with todo_write first if it is wrong; do not ")
            append("narrate that update, and closing the list is never the answer.")
            return@buildString
        }
        if (finalText.isNotBlank() && !isStatusOnlyFinal(finalText)) {
            append("[Task list hygiene] Your final answer above is already delivered; do not repeat, ")
            append("extend, or replace it, and do not send another final message. The task list still ")
            append("has open items (").append(TodoPrompt.summary(items)).append("):\n")
            openItems(items).forEach { append("- [").append(it.status.name.lowercase()).append("] ").append(it.content).append('\n') }
            append("Reconcile it silently with one todo_write now: mark completed only work the ")
            append("delivered final and tool results actually prove done; mark genuinely unfinished ")
            append("work blocked when it waits on the user or an external blocker, or deferred when ")
            append("postponed on purpose. Never mark unfinished work completed to close the list. ")
            append("After the todo_write, end with no text at all.")
            return@buildString
        }
        append("[Task list closure] Reconcile the task list silently; do not narrate the update. ")
        append("The task list still has open items (").append(TodoPrompt.summary(items)).append("):\n")
        openItems(items).forEach { append("- [").append(it.status.name.lowercase()).append("] ").append(it.content).append('\n') }
        append("Either do the remaining work now, or close the list with todo_write: mark verified work completed, ")
        append("work waiting on the user or an external blocker blocked, and work postponed on purpose deferred. ")
        append("Then give the substantive final answer, leading with the outcome in the first sentence, ")
        append("then findings, changes, verification, and the next user action. Task list status is at ")
        append("most one short trailing line. Never end with status only, counts, or no state changed ")
        append("unless the user asked for status, and never make closing the list the answer.")
    }
}
