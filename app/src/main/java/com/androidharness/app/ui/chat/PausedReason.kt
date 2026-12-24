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
        return "user_blocked" in text || "api key has been restricted" in text ||
            "restricted this api key" in text
    }

    /**
     * The provider whose key is restricted, or null when [reason] is not
     * a `user_blocked` block. The recorded blocked provider wins; the
     * active provider is only the fallback for records that never
     * stored one, so the answer stays the restricted provider even
     * after the user has switched away from it. Picker and compaction
     * surfaces exclude exactly this provider.
     */
    fun restrictedProviderId(
        reason: String?,
        blockedProviderId: String?,
        activeProviderId: String?,
    ): String? = if (!isUserBlocked(reason)) null
        else blockedProviderId?.takeIf { it.isNotBlank() }
            ?: activeProviderId?.takeIf { it.isNotBlank() }

    /**
     * True when manual compaction must not run because the summary
     * request would go to the restricted provider. Compaction sends
     * the whole history like a resend, so after `user_blocked` every
     * entry point (typed `/compact`, cache-panel adopt, context ring,
     * cost-guard compact, recovery compact) is gated on the provider
     * that would actually summarize — a MEMORY override on another
     * provider stays open, because that is the switch recovery. A
     * plain policy block never gates compaction: compacting is its
     * named recovery. An unknown restricted or summarizing provider
     * fails closed, since the summary cannot be proven to go
     * elsewhere.
     */
    fun compactionBlocked(
        reason: String?,
        compactionProviderId: String?,
        restrictedProviderId: String?,
    ): Boolean {
        if (!isUserBlocked(reason)) return false
        if (restrictedProviderId.isNullOrBlank()) return true
        return compactionProviderId.isNullOrBlank() ||
            compactionProviderId == restrictedProviderId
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

    /** One recovery step a policy-block surface may offer. */
    enum class RecoveryAction { RESUME, COMPACT, DROP_LAST_TOOL_RESULT, SWITCH_MODEL, SWITCH_PROVIDER }

    /** What a recovery surface should offer, decided in one place. */
    data class RecoveryPlan(
        val policyBlocked: Boolean,
        val userBlocked: Boolean,
        val actions: Set<RecoveryAction>,
    )

    /**
     * The recovery choices for [reason] given where a resend would go.
     * A provable switch already made reopens Resume. While still
     * blocked, a plain policy block offers the history-changing steps
     * (compact, drop) plus switching; a restricted key
     * (`user_blocked`) offers only switching provider, because
     * compacting or drop-and-resume would contact the restricted
     * provider again and can worsen the restriction. Surfaces must
     * not re-derive this: card, chat recovery and the append gate
     * previously disagreed, offering Compact after `user_blocked`
     * and hiding Resume even after a successful switch.
     */
    fun recoveryPlan(
        reason: String?,
        targetProviderId: String?,
        targetModelId: String?,
        blockedProviderId: String?,
        blockedModelId: String?,
        compactAvailable: Boolean = true,
        dropAvailable: Boolean = false,
    ): RecoveryPlan {
        if (!isPolicyBlock(reason)) {
            return RecoveryPlan(false, false, setOf(RecoveryAction.RESUME))
        }
        val userBlocked = isUserBlocked(reason)
        if (!policyResendBlocked(reason, targetProviderId, targetModelId,
                blockedProviderId, blockedModelId)) {
            return RecoveryPlan(true, userBlocked, setOf(RecoveryAction.RESUME))
        }
        if (userBlocked) {
            return RecoveryPlan(true, true, setOf(RecoveryAction.SWITCH_PROVIDER))
        }
        val actions = mutableSetOf(RecoveryAction.SWITCH_MODEL)
        if (compactAvailable) actions += RecoveryAction.COMPACT
        if (dropAvailable) actions += RecoveryAction.DROP_LAST_TOOL_RESULT
        return RecoveryPlan(true, false, actions)
    }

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
