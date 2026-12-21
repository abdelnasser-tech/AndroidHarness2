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
            append("; update via todo_write only when a status actually changes; never repeat an unchanged list):\n")
            for (item in items) {
                append("- [").append(item.status.name.lowercase()).append("] ")
                    .append(item.content).append('\n')
            }
            if (carriedOver) {
                append("This list was carried over from the previous run in this session. ")
                append("Continue it, or replace it with todo_write if the new request is unrelated. ")
                append("Blocked and deferred items stay parked until their blocker clears or the user revives them.\n")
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
 * items gets nudged to finish them or park them explicitly, instead of
 * silently dropping them. Blocked and deferred items never trigger it.
 * The nudge rides the ephemeral tail of the next request (append-only),
 * so earlier history bytes and the cached prefix stay untouched.
 */
object TodoClosure {
    const val MAX_NUDGES = 2

    fun openItems(items: List<TodoItem>): List<TodoItem> = items.filter { it.status.open }

    fun shouldNudge(
        items: List<TodoItem>,
        nudgesUsed: Int,
        userStopped: Boolean,
        answerOnly: Boolean,
        todoToolAvailable: Boolean,
    ): Boolean = todoToolAvailable && !userStopped && !answerOnly &&
        nudgesUsed < MAX_NUDGES && openItems(items).isNotEmpty()

    /** [nudgesUsed] is how many nudges this turn already spent, so the last one reads as final. */
    fun nudgeText(items: List<TodoItem>, nudgesUsed: Int): String = buildString {
        append("[Task list closure] Your previous message is already shown to the user; do not repeat it. ")
        append("The task list still has open items (").append(TodoPrompt.summary(items)).append("):\n")
        openItems(items).forEach { append("- [").append(it.status.name.lowercase()).append("] ").append(it.content).append('\n') }
        if (nudgesUsed + 1 >= MAX_NUDGES) append("This is the last closure reminder this turn. ")
        append("Either do the remaining work now, or close the list with todo_write: mark verified work completed, ")
        append("work waiting on the user or an external blocker blocked, and work postponed on purpose deferred. ")
        append("Then give only a short final update on what changed.")
    }
}
