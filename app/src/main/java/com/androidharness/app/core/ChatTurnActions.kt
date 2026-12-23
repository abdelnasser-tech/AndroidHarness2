package com.androidharness.app.core

/** Pure turn lookups shared by the chat UI and its JVM tests. */
object ChatTurnActions {
    fun answerVersionKey(prefixId: String?, question: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((prefixId.orEmpty() + "\u0000" + question).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Delete-from-here plan for a user message: index of the message and how
     * many messages (itself included) truncation removes, or null when the
     * message is not a deletable user message in [messages]. Deleting only
     * the user message would orphan its assistant/tool replies and rewrite
     * history mid-prefix, so delete truncates from the message onward —
     * the same boundary Edit/Retry use, minus the resend. The cached
     * prefix before the boundary is untouched.
     */
    fun deleteFromPlan(messages: List<ChatMessage>, messageId: String?): Pair<Int, Int>? {
        if (messageId == null) return null
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0 || messages[index].role != Role.USER) return null
        return index to (messages.size - index)
    }

    /**
     * Delete-from-here plan for an assistant message: same truncation
     * boundary as [deleteFromPlan], from the assistant message onward.
     * The question before it stays, tool calls on the deleted message go
     * with their results after it, and the cached prefix before the
     * boundary is untouched, so the next request appends from there.
     */
    fun assistantDeleteFromPlan(messages: List<ChatMessage>, messageId: String?): Pair<Int, Int>? {
        if (messageId == null) return null
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0 || messages[index].role != Role.ASSISTANT) return null
        return index to (messages.size - index)
    }

    /** The question that produced [turnId], used when regenerating its answer. */
    fun userMessageFor(messages: List<ChatMessage>, turnId: String?): ChatMessage? =
        turnId?.let { id -> messages.lastOrNull { it.role == Role.USER && it.turnId == id } }
}
