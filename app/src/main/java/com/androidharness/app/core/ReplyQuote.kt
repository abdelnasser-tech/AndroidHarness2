package com.androidharness.app.core

/**
 * A quoted message attached to the next send from the composer.
 *
 * Cache safety: the quote rides inside the NEW user message, which
 * appends after the frozen system/tools/history prefix. Selecting,
 * quoting, or clearing a reply never edits an earlier message, the
 * frozen system snapshot, or the tool list, so the cached prefix
 * bytes are identical with or without a reply attached; only the
 * appended tail grows. The quoted text is capped so quoting a huge
 * message cannot re-bill it whole.
 */
data class ReplyQuote(
    val roleLabel: String,
    val text: String,
    val messageId: String? = null,
) {
    /** One-line chip label for the composer. */
    val chipLabel: String
        get() = text.replace(Regex("\\s+"), " ").trim().take(80)

    companion object {
        const val MAX_QUOTE_CHARS = 2_000

        fun roleLabel(role: Role): String = when (role) {
            Role.USER -> "your message"
            Role.ASSISTANT -> "assistant message"
            Role.TOOL -> "tool result"
            Role.SYSTEM -> "system message"
        }

        /** Null when the message has no quotable text. */
        fun from(message: ChatMessage, visibleText: String): ReplyQuote? {
            val trimmed = visibleText.trim()
            if (trimmed.isEmpty()) return null
            val capped = if (trimmed.length > MAX_QUOTE_CHARS) {
                trimmed.take(MAX_QUOTE_CHARS) + "…"
            } else trimmed
            return ReplyQuote(roleLabel(message.role), capped, message.id)
        }

        /**
         * The text actually sent: quote block first, then the user's
         * own words. A quote-only send still says what to do with it.
         */
        fun compose(userText: String, quote: ReplyQuote?): String {
            if (quote == null) return userText
            val block = buildString {
                append("[Replying to ").append(quote.roleLabel).append("]\n")
                quote.text.lineSequence().forEach { line ->
                    append("> ").append(line).append('\n')
                }
                append("[/Reply]")
            }
            val own = userText.trim()
            return if (own.isEmpty()) {
                "$block\n\nReply to the quoted message."
            } else {
                "$block\n\n$own"
            }
        }
    }
}
