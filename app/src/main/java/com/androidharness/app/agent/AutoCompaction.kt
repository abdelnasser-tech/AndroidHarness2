package com.androidharness.app.agent

import java.math.BigDecimal

/**
 * Conversation summary triggers. The token trigger is a ratio of the
 * available context only. The old absolute token setting was removed in
 * 4.1-25 as redundant; stored absolute values migrate to a ratio.
 */
data class SummarySettings(
    val enabled: Boolean = true,
    val tokenThreshold: Float = 0.75f,
    val byMessageCount: Boolean = false,
    val messageCountThreshold: Int = 25,
) {
    fun validated() = copy(
        tokenThreshold = tokenThreshold.takeIf { it.isFinite() }?.coerceIn(0.1f, 0.95f) ?: 0.75f,
        messageCountThreshold = messageCountThreshold.coerceIn(1, 100),
    )
}

internal object AutoCompaction {
    private val amount = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(k|m|thousand|million)?(?:\s*tokens?)?""", RegexOption.IGNORE_CASE)

    /** Legacy absolute token amount, kept only to convert old values to a ratio. */
    fun parse(value: String): Int? {
        val match = amount.matchEntire(value.trim()) ?: return null
        val multiplier = when (match.groupValues[2].lowercase()) {
            "k", "thousand" -> 1_000
            "m", "million" -> 1_000_000
            else -> 1
        }
        return runCatching {
            BigDecimal(match.groupValues[1]).multiply(BigDecimal(multiplier)).intValueExact()
                .takeIf { it >= 1_024 }
        }.getOrNull()
    }

    /** Convert a stored legacy absolute value to a ratio of [contextLimit]. */
    fun ratioFromTokens(tokens: Int, contextLimit: Int): Float? =
        if (tokens <= 0 || contextLimit <= 0) null
        else (tokens.toFloat() / contextLimit.toFloat()).coerceIn(0.1f, 0.95f)

    /**
     * Effective ratio when a saved ratio and a legacy absolute value both
     * exist: the smaller of the two, so migration never raises a trigger
     * the user had set lower in either form. Null when neither is usable.
     */
    fun effectiveRatio(savedRatio: Float?, legacyTokens: Int?, contextLimit: Int): Float? =
        listOfNotNull(
            savedRatio?.takeIf { it.isFinite() }?.coerceIn(0.1f, 0.95f),
            legacyTokens?.let { ratioFromTokens(it, contextLimit) },
        ).minOrNull()

    /**
     * Per-chat /autocompact argument as a ratio. Accepts a fraction (0.75),
     * a percent (75 or 75%), or a legacy token amount (350K) converted
     * against [contextLimit]. Null means invalid; inherit words are handled
     * by the caller.
     */
    fun parseRatio(value: String, contextLimit: Int): Float? {
        val v = value.trim()
        if (v.endsWith("%")) {
            val pct = v.dropLast(1).trim().toFloatOrNull() ?: return null
            return (pct / 100f).takeIf { it.isFinite() && it in 0.1f..0.95f }
        }
        val plain = v.toFloatOrNull()
        if (plain != null && plain.isFinite()) {
            return when {
                plain in 0.1f..0.95f -> plain
                plain in 10f..95f -> plain / 100f
                else -> null
            }
        }
        val tokens = parse(v) ?: return null
        return ratioFromTokens(tokens, contextLimit)
    }

    /** Ratio threshold, capped so the reply still has headroom. */
    fun threshold(ratio: Float, contextLimit: Int, outputTokens: Int): Int {
        val safeRatio = ratio.takeIf { it.isFinite() }?.coerceIn(0.1f, 0.95f) ?: 0.75f
        val ratioTokens = (contextLimit * safeRatio).toInt()
        return minOf(ratioTokens, ChatContextPolicy.compactAt(contextLimit, outputTokens)).coerceAtLeast(1)
    }

    data class Decision(val threshold: Int, val needsCompaction: Boolean)

    fun decide(summary: SummarySettings, estimateTokens: Int, contextLimit: Int,
        outputTokens: Int, messageCount: Int, force: Boolean, scale: (Int) -> Int): Decision {
        val settings = summary.validated()
        val threshold = scale(threshold(settings.tokenThreshold, contextLimit, outputTokens))
        return Decision(threshold, shouldCompact(settings, estimateTokens, threshold, messageCount, force))
    }

    fun shouldCompact(
        summary: SummarySettings,
        estimateTokens: Int,
        tokenThreshold: Int,
        messageCount: Int,
        force: Boolean = false,
    ): Boolean {
        val settings = summary.validated()
        // Disabled summary settings win even over overflow force-compaction:
        // the user turned automatic summaries off. Manual /compact does not
        // go through here and stays available.
        if (!settings.enabled) return false
        if (force) return true
        if (estimateTokens >= tokenThreshold.coerceAtLeast(1)) return true
        return settings.byMessageCount && messageCount >= settings.messageCountThreshold
    }
}
