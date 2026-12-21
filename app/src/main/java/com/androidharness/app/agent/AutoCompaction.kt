package com.androidharness.app.agent

import java.math.BigDecimal

/** Zero inherits the original 80% policy; positive values are input-context tokens. */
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

    /** Exact decimal conversion avoids rounding, overflow and locale-dependent suffixes. */
    fun parse(value: String): Int? {
        if (value.trim().equals("auto", ignoreCase = true)) return 0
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

    /**
     * Why compaction is starting below the configured value, or null when it is
     * not. The window can be smaller than the setting suggests: a self-hosted
     * server splits its context between parallel slots, and a model list or an
     * earlier rejection can name a smaller window.
     */
    fun loweredNotice(configured: Int, threshold: Int, contextLimit: Int): String? {
        if (configured <= 0 || threshold >= configured) return null
        val f = java.text.NumberFormat.getIntegerInstance(java.util.Locale.ROOT)
        return "Auto compact is set to ${f.format(configured)} tokens, but this model can take " +
            "${f.format(contextLimit)} tokens per request here, so Code compacts at ${f.format(threshold)} " +
            "to leave room for the reply. For a self-hosted server, start it with a larger context " +
            "or fewer parallel slots to compact later."
    }

    fun threshold(configured: Int, contextLimit: Int, outputTokens: Int): Int =
        if (configured <= 0) (contextLimit * 0.8).toInt().coerceAtLeast(1)
        else minOf(configured, ChatContextPolicy.compactAt(contextLimit, outputTokens)).coerceAtLeast(1)

    /** Operit-style summary trigger. Force recovery always compacts, disabled summary never does. */
    data class Decision(val threshold: Int, val needsCompaction: Boolean, val notice: String?)

    fun decide(summary: SummarySettings, configured: Int, estimateTokens: Int, contextLimit: Int,
        outputTokens: Int, messageCount: Int, force: Boolean, scale: (Int) -> Int): Decision {
        val threshold = scale(threshold(configured, contextLimit, outputTokens))
        return Decision(threshold, shouldCompact(summary, estimateTokens, contextLimit, threshold, messageCount, force),
            if (force) null else loweredNotice(configured, threshold, contextLimit))
    }

    fun shouldCompact(
        summary: SummarySettings,
        estimateTokens: Int,
        contextLimit: Int,
        existingThreshold: Int,
        messageCount: Int,
        force: Boolean = false,
    ): Boolean {
        if (force) return true
        val settings = summary.validated()
        if (!settings.enabled) return false
        val ratioThreshold = (contextLimit * settings.tokenThreshold).toInt().coerceAtLeast(1)
        val tokenThreshold = minOf(existingThreshold.coerceAtLeast(1), ratioThreshold)
        if (estimateTokens >= tokenThreshold) return true
        return settings.byMessageCount && messageCount >= settings.messageCountThreshold
    }
}
