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
                    .append(item.content).append('\n')
            }
            if (carriedOver) {
                append("Only these blocked or deferred items carried over from the previous request; ")
                append("completed and open history was archived. Start a fresh list for the new request ")
                append("with todo_write, restating a carried item only if it is still relevant; ")
                append("a carried item you omit is dropped. Do not re-add completed history.\n")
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
 * End-of-turn closure gate: a turn that ends with pending or in_progress
 * items gets one nudge to finish them or park them explicitly, instead of
 * silently dropping them. Blocked and deferred items never trigger it.
 * The same single nudge also fires when the final message is only task
 * list status and the user asked for work or a report, not status: the
 * user needs the outcome, not the list. The nudge rides the ephemeral
 * tail of the next request (append-only), so earlier history bytes and
 * the cached prefix stay untouched.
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
     * that also states an outcome, finding, change, or verification is
     * substantive and returns false, however it mentions the list.
     */
    fun isStatusOnlyFinal(text: String): Boolean {
        val body = text.trim()
        if (body.isEmpty() || body.length > 1_200) return false
        val lower = body.lowercase()
        val listLanguage = listOf(
            "task list", "the list is", "list closed", "list is closed", "status only",
            "no state changed", "nothing changed since", "items remain", "item remains",
        ).any { it in lower } || Regex("""\b\d+/\d+\b""").containsMatchIn(lower) &&
            listOf("blocked", "deferred", "completed", "open").any { it in lower }
        if (!listLanguage) return false
        // Any sentence carrying real outcome content makes it substantive.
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

    /** True when the user actually asked for status, so a status final is the answer. */
    fun userAskedStatus(request: String): Boolean {
        val lower = request.lowercase()
        return listOf(
            "status", "task list", "todo", "to-do", "progress report", "where are we",
            "what is left", "what's left", "remaining items", "open items",
        ).any { it in lower }
    }

    /**
     * One nudge per turn at most, whichever reason fires first: open items
     * needing closure, or a status-only final that owes the user the
     * substantive outcome. A substantive final with open items still gets
     * the closure nudge, worded so it cannot replace that final.
     */
    fun shouldNudgeFinal(
        items: List<TodoItem>,
        nudgesUsed: Int,
        userStopped: Boolean,
        answerOnly: Boolean,
        todoToolAvailable: Boolean,
        finalText: String,
        userRequest: String,
    ): Boolean {
        if (userStopped || nudgesUsed >= MAX_NUDGES) return false
        if (isStatusOnlyFinal(finalText) && !userAskedStatus(userRequest)) return true
        return shouldNudge(items, nudgesUsed, userStopped, answerOnly, todoToolAvailable)
    }

    fun nudgeText(
        items: List<TodoItem>,
        nudgesUsed: Int,
        finalText: String = "",
        userRequest: String = "",
    ): String = buildString {
        if (isStatusOnlyFinal(finalText) && !userAskedStatus(userRequest)) {
            append("[Final answer] Your last message reported only task list status. The user asked for the ")
            append("work or the report, not the list. Give the substantive final answer now: lead with the ")
            append("task outcome, then findings, what changed, what you verified, and the next action the ")
            append("user needs to take, from evidence already gathered. Task list status gets at most one ")
            append("short trailing line, and only when a blocked or deferred item needs the user. Never ")
            append("answer with status only, counts, or no state changed. Reconcile the task list ")
            append("silently with todo_write first if it is wrong; do not narrate that update.")
            return@buildString
        }
        append("[Task list closure] Reconcile the task list silently; do not narrate the update. ")
        append("The task list still has open items (").append(TodoPrompt.summary(items)).append("):\n")
        openItems(items).forEach { append("- [").append(it.status.name.lowercase()).append("] ").append(it.content).append('\n') }
        append("Either do the remaining work now, or close the list with todo_write: mark verified work completed, ")
        append("work waiting on the user or an external blocker blocked, and work postponed on purpose deferred. ")
        append("Your previous message is already shown to the user. If it already gave the substantive outcome, ")
        append("findings, changes, and verification, it stands: do not repeat it and do not replace it with task ")
        append("list status; add only a missing blocker or next user action, in one short line. If it did not give ")
        append("that outcome, give the substantive final answer now, leading with the outcome and putting task ")
        append("list status in at most one short trailing line. Never end with status only unless the user asked ")
        append("for status.")
    }
}
