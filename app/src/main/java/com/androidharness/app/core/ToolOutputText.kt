package com.androidharness.app.core

/** Bound text layouts while keeping ordinary output lines together and every source character. */
internal object ToolOutputText {
    /**
     * Largest head end at or before [end] that does not split a
     * surrogate pair. Every truncation site (shell cap, spill cap,
     * stale hygiene, storage clamp) must cut here: a lone surrogate
     * is not a stable byte sequence — JSON encoders and providers
     * replace or reject it differently per wire, so the same history
     * can serialize differently on replay and break the cached
     * prefix the truncation was meant to protect.
     */
    fun safeHeadEnd(text: String, end: Int): Int {
        val bounded = end.coerceIn(0, text.length)
        return if (bounded in 1 until text.length &&
            text[bounded - 1].isHighSurrogate() && text[bounded].isLowSurrogate()
        ) bounded - 1 else bounded
    }

    /** Smallest tail start at or after [start] that does not split a surrogate pair. */
    fun safeTailStart(text: String, start: Int): Int {
        val bounded = start.coerceIn(0, text.length)
        return if (bounded in 1 until text.length &&
            text[bounded - 1].isHighSurrogate() && text[bounded].isLowSurrogate()
        ) bounded + 1 else bounded
    }

    fun chunks(text: String): List<String> = buildList {
        var start = 0
        while (start < text.length) {
            val target = (start + 2_048).coerceAtMost(text.length)
            var end = if (target == text.length) target else text.indexOf('\n', target)
                .takeIf { it in target until (target + 2_048).coerceAtMost(text.length) }?.plus(1) ?: target
            end = safeHeadEnd(text, end)
            add(text.substring(start, end))
            start = end
        }
    }
}
