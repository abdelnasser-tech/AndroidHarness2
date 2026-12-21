package com.androidharness.app.agent

/** Renders the live todo list for the system prompt. */
object TodoPrompt {
    fun format(items: List<TodoItem>, roundsWithoutUpdate: Int = 0): String {
        if (items.isEmpty()) return ""
        return buildString {
            append("Current task list (update via todo_write only when a status actually changes; never repeat an unchanged list):\n")
            for (item in items) {
                append("- [").append(item.status.name.lowercase()).append("] ")
                    .append(item.content).append('\n')
            }
            if (roundsWithoutUpdate >= 3 && items.any { it.status != TodoItem.Status.COMPLETED }) {
                // No round count in the text: a number that increments every
                // round rewrites the system prompt tail and breaks the
                // cached prefix for the whole history after it.
                append("Progress check: the task list has not been updated for several tool rounds. ")
                append("If a milestone or current task actually changed, update todo_write in the same round as the next substantive tool; otherwise do substantive work or answer. Never make todo_write the only call in a round unless it is the final completion update. ")
                append("Only mark work completed when tool results support it; keep unfinished or failed work open.\n")
            }
        }
    }
}
