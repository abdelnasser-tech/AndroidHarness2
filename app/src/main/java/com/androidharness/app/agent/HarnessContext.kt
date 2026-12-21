package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Stable harness context committed into history exactly once per version.
 *
 * The volatile tail used to carry the environment snapshot, deferred tool
 * index, model identity, search configuration and saved memory on every
 * round, so those tokens re-billed uncached after the whole history each
 * time. Those parts only change when the underlying state changes, so
 * they are committed as a hidden SYSTEM message at the current end of
 * history and a new version is appended only when the bytes change.
 * Later versions supersede earlier ones. True per-round deltas (todo,
 * image inventory, hook one-shots, loop guard notes) stay in the
 * ephemeral tail and are never persisted.
 *
 * The committed row is persisted through the same event path as other
 * committed messages, at the same position it occupies in the working
 * history, so the next turn rebuilds byte-identical history from the DB.
 */
object HarnessContext {
    const val PREFIX = "[Harness context v1 section="
    const val NOTICE_PREFIX = "[Notice] "

    fun hash(text: String): String = FrozenSystemCache.sha256(text.trim())

    /**
     * Full message text for one stable-context section version.
     * Sections version independently: a memory change must not
     * re-commit the environment and deferred tool index, and a package
     * install must not re-commit memory.
     */
    fun render(section: String, stableText: String): String {
        val body = stableText.trim()
        return "$PREFIX$section sha256=${hash(body)}]\n" +
            "Stable harness context ($section). Where this conflicts with an earlier $section harness context message, this newer one wins.\n" +
            "<harness-context>\n$body\n</harness-context>"
    }

    fun isCommitted(message: ChatMessage, section: String? = null): Boolean =
        message.role == Role.SYSTEM && message.text.startsWith(PREFIX) &&
            (section == null || message.text.startsWith("$PREFIX$section "))

    private fun committedHash(message: ChatMessage): String? =
        message.text.substringAfter("sha256=", "").substringBefore(']')
            .takeIf { it.length == 64 }

    /**
     * The message to append for [section], or null when the latest
     * committed version of that section in [history] already carries
     * identical bytes. Blank text commits nothing. After compaction
     * drops the committed row from the model-facing history this
     * returns a fresh copy, which is correct: the model no longer
     * sees the old one.
     */
    fun appendIfChanged(history: List<ChatMessage>, section: String, stableText: String): ChatMessage? {
        if (stableText.isBlank()) return null
        val latest = history.lastOrNull { isCommitted(it, section) }?.let(::committedHash)
        if (latest == hash(stableText)) return null
        return ChatMessage(role = Role.SYSTEM, text = render(section, stableText))
    }
}
