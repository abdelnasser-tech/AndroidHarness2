package com.androidharness.app.ui.chat

/**
 * A provider failure can be a multi-kilobyte JSON body, and a compact card cannot grow with it.
 * This keeps a one-line, human-readable lead for the card and leaves the exact text behind Details.
 */
internal object PausedReason {
    /** Lines the paused card may show before the full text moves behind Details. */
    const val SUMMARY_LINES = 3
    /** Characters the one-line lead may keep. */
    const val SUMMARY_CHARS = 180

    private val jsonMessage = Regex("\"(?:message|detail|error)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val httpLead = Regex("^HTTP\\s+([1-9]\\d{2})\\s*:\\s*")
    private val whitespace = Regex("\\s+")

    /** Null when there is nothing to show; never throws on malformed input. */
    fun summary(reason: String?): String? {
        val text = reason?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (com.androidharness.app.agent.StreamRetrier.isStallFailure(text)) {
            com.androidharness.app.agent.StreamRetrier.describeStall(text).takeIf { it != text }?.let { return it }
        }
        val status = httpLead.find(text)?.groupValues?.get(1)
        val body = text.replaceFirst(httpLead, "")
        val lead = jsonMessage.find(body)?.groupValues?.get(1)?.let(::unescape)
            ?: body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: body
        val collapsed = lead.replace(whitespace, " ").trim()
        val short = if (collapsed.length > SUMMARY_CHARS) collapsed.take(SUMMARY_CHARS).trimEnd() + "…" else collapsed
        return if (status != null) "HTTP $status · $short" else short
    }

    /**
     * True when the pause is a provider content-policy block. Resume
     * would resend the identical filtered history (repeated violations
     * restrict the API key), so the card offers compaction instead.
     */
    fun isPolicyBlock(reason: String?): Boolean =
        com.androidharness.app.llm.PolicyBlock.isPolicyText(reason)

    /** True when the block escalated to a restricted API key (HTTP 403 `user_blocked`). */
    fun isUserBlocked(reason: String?): Boolean {
        val text = reason.orEmpty().lowercase()
        return "user_blocked" in text || "api key has been restricted" in text
    }

    /**
     * True when manually resending this history to the target
     * provider/model would repeat a policy block. Switching model or
     * provider is a named recovery, so a provably different target is
     * allowed — except after `user_blocked`, where the key itself is
     * restricted and only a different provider helps. A null target
     * (continue/retry as-is) or an unprovable switch fails closed:
     * repeated violations can restrict the API key.
     */
    fun policyResendBlocked(
        reason: String?,
        targetProviderId: String?,
        targetModelId: String?,
        blockedProviderId: String?,
        blockedModelId: String?,
    ): Boolean {
        if (!isPolicyBlock(reason)) return false
        if (targetProviderId.isNullOrBlank()) return true
        if (isUserBlocked(reason)) {
            return blockedProviderId.isNullOrBlank() || targetProviderId == blockedProviderId
        }
        if (blockedProviderId.isNullOrBlank()) return false
        if (targetProviderId != blockedProviderId) return false
        // Same provider: a different model is the switch recovery;
        // an unknown model on either side cannot prove the switch.
        return targetModelId.isNullOrBlank() || blockedModelId.isNullOrBlank() ||
            targetModelId == blockedModelId
    }

    /**
     * True when appending a brand-new typed or edited message would
     * resend this policy-blocked history to the target. A new message
     * does not clean the history it rides on: the provider filters the
     * whole prompt again, and repeated violations can restrict the API
     * key. The same recovery as a plain resend applies — compact first,
     * or provably switch model/provider — so this is the resend gate
     * under the append name. Editing truncates after the edited
     * message, but which part of the remaining history tripped the
     * filter is unknowable, so edits fail closed too.
     */
    fun appendBlocked(
        reason: String?,
        targetProviderId: String?,
        targetModelId: String?,
        blockedProviderId: String?,
        blockedModelId: String?,
    ): Boolean = policyResendBlocked(
        reason, targetProviderId, targetModelId, blockedProviderId, blockedModelId)

    /**
     * True when a /btw side question would resend this policy-blocked
     * history to the target. An aside is not saved to the chat, but the
     * wire request still carries the whole live (warm) or saved (cold)
     * history, so the provider filters it again and repeated
     * violations can restrict the API key. Same recovery as append:
     * compact first, or provably switch model/provider (a switched
     * target must use a cold context, never the warm blocked request).
     */
    fun asideBlocked(
        reason: String?,
        targetProviderId: String?,
        targetModelId: String?,
        blockedProviderId: String?,
        blockedModelId: String?,
    ): Boolean = policyResendBlocked(
        reason, targetProviderId, targetModelId, blockedProviderId, blockedModelId)

    /** How a Compact tap reaches compaction in each mode. */
    enum class CompactRoute { CHAT, SLASH }

    /**
     * Chat mode has no `/compact` slash command: sending the literal
     * text there appends it as a plain message to the history (after a
     * policy block, resending the filtered prompt). Chat taps must go
     * through `compactChat()`; code mode keeps the slash command.
     */
    fun compactRoute(isChat: Boolean): CompactRoute =
        if (isChat) CompactRoute.CHAT else CompactRoute.SLASH

    /** True when the card shows less than the full reason, so Details is offered. */
    fun hasMore(reason: String?): Boolean {
        val text = reason?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (jsonMessage.containsMatchIn(text)) return true
        if (text.lines().count { it.isNotBlank() } > 1) return true
        return text.length > SUMMARY_CHARS
    }

    private fun unescape(value: String): String = value
        .replace("\\n", " ").replace("\\r", " ").replace("\\t", " ")
        .replace("\\\"", "\"").replace("\\\\", "\\")
}
