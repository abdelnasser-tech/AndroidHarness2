package com.androidharness.app.ui.chat

import com.androidharness.app.agent.TodoClosure
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Assistant messages whose text must render outside the collapsed Work
 * summary: final candidates carrying a substantive report. Dec 30,
 * 2026 a full final followed by a verification round and a short
 * status repeat left only the repeat visible, the substantive final
 * tucked inside the collapsed card.
 */
internal fun visibleSubstantiveAssistantIds(messages: List<ChatMessage>): Set<String> =
    messages.filter { it.role == Role.ASSISTANT && it.toolCallId == null && it.turnId != null }
        .groupBy { it.turnId!! }
        .values.flatMap { assistants ->
            // The last assistant message renders as the turn final anyway;
            // only earlier substantive reports need rescuing from the card.
            assistants.dropLast(1).filter {
                it.id != null && it.toolCalls.isEmpty() &&
                    TodoClosure.isSubstantiveReport(it.text, finalCandidate = true)
            }
        }.mapNotNull { it.id }.toSet()

/** Keep the final answer outside the activity, preserving earlier narration and reasoning. */
internal fun completedTurnActivities(messages: List<ChatMessage>): Map<String, List<ChatMessage>> {
    val visible = visibleSubstantiveAssistantIds(messages)
    return messages.filter { it.role == Role.ASSISTANT && it.toolCallId == null && it.turnId != null }
        .groupBy { it.turnId!! }
        .mapValues { (_, assistants) ->
            assistants.dropLast(1).map {
                if (it.id in visible) it.copy(text = "") else it
            } + assistants.last().copy(text = "")
        }
        .mapValues { (_, activity) ->
            activity.filter { it.text.isNotBlank() || it.thinking.isNotBlank() || it.toolCalls.isNotEmpty() }
        }
}
