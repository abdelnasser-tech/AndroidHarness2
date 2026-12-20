package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.local.LocalModelCatalog

/**
 * Cost comparison for one fallback hop. A hop always resends the whole
 * context cold on the destination, so an expensive destination silently
 * multiplies the bill for the rest of the turn. Prices are uncached input
 * list rates per 1M tokens, exact endpoint and model only; unknown stays
 * unknown, never guessed.
 */
data class FallbackCostAssessment(
    val from: ProviderConfig,
    val to: ProviderConfig,
    val estimatedInputTokens: Long,
    val fromInputPrice: Double?,
    val toInputPrice: Double?,
) {
    val multiplier: Double? =
        if (fromInputPrice != null && toInputPrice != null && fromInputPrice > 0)
            toInputPrice / fromInputPrice else null

    /** Extra uncached-input cost of this hop alone, USD, when both prices are known. */
    val extraCostUsd: Double? =
        if (fromInputPrice != null && toInputPrice != null)
            (toInputPrice - fromInputPrice) * estimatedInputTokens / 1_000_000.0 else null

    /**
     * Expensive means at least [MULTIPLIER_THRESHOLD]x the input price and at
     * least [EXTRA_COST_THRESHOLD_USD] extra on this hop, so tiny chats do not
     * warn. A free local primary hopping to any paid model with real extra
     * cost also counts.
     */
    val expensive: Boolean get() {
        val extra = extraCostUsd ?: return false
        if (extra < EXTRA_COST_THRESHOLD_USD) return false
        val from = fromInputPrice ?: return false
        val to = toInputPrice ?: return false
        return if (from <= 0.0) to > 0.0 else to / from >= MULTIPLIER_THRESHOLD
    }

    /** Destination price unknown while the primary price is known: cannot verify the hop is cheap. */
    val unknownDestinationPrice: Boolean get() = fromInputPrice != null && toInputPrice == null

    val needsGuard: Boolean get() = expensive || unknownDestinationPrice

    fun warningText(): String = when {
        expensive && multiplier != null ->
            "Cost warning: fallback input price is about ${formatMultiplier(multiplier)}x " +
                "(${formatPrice(fromInputPrice)} to ${formatPrice(toInputPrice)} per 1M tokens) and the " +
                "context resends cold, about ${formatUsd(extraCostUsd)} extra for this hop alone."
        expensive ->
            "Cost warning: fallback moves from a free local model to ${formatPrice(toInputPrice)} " +
                "per 1M input tokens and the context resends cold, about ${formatUsd(extraCostUsd)} extra for this hop alone."
        unknownDestinationPrice ->
            "Cost warning: no known list price for ${to.name} ${to.model}, so this fallback hop " +
                "cannot be verified cheap. The context resends cold on the destination."
        else -> ""
    }

    companion object {
        const val MULTIPLIER_THRESHOLD = 2.0
        const val EXTRA_COST_THRESHOLD_USD = 0.005

        internal fun formatMultiplier(value: Double): String =
            if (value >= 10) "%.0f".format(value) else "%.1f".format(value)

        internal fun formatPrice(value: Double?): String =
            if (value == null) "unknown" else "$" + "%.3f".format(value).trimEnd('0').trimEnd('.')

        internal fun formatUsd(value: Double?): String =
            if (value == null) "an unknown amount" else "$" + "%.3f".format(value)
    }
}

internal object FallbackCostGuard {
    /** Exact prices only: Meta table on the exact Meta origin, catalog exact endpoint otherwise, local is free. */
    fun inputPrice(config: ProviderConfig, estimatedInputTokens: Long): Double? = when {
        LocalModelCatalog.isLocal(config.id) -> 0.0
        MetaCacheOrigin.isMeta(config.baseUrl) ->
            ModelsDev.metaCachePrices(config.model, estimatedInputTokens)?.input
        else -> ModelsDev.exactCachePrices(config.baseUrl, config.model)?.input
            ?: if (ModelsDev.isExplicitFreeModel(config.model)) 0.0 else null
    }

    fun assess(
        from: ProviderConfig,
        to: ProviderConfig,
        estimatedInputTokens: Long,
        priceFor: (ProviderConfig, Long) -> Double? = ::inputPrice,
    ): FallbackCostAssessment = FallbackCostAssessment(
        from = from,
        to = to,
        estimatedInputTokens = estimatedInputTokens,
        fromInputPrice = priceFor(from, estimatedInputTokens),
        toInputPrice = priceFor(to, estimatedInputTokens),
    )

    /**
     * Rough chars/3 estimate over everything resent on a hop. Dense code
     * tokenizes nearer 3 chars/token than 4, and this only feeds a
     * warning threshold, so erring high is the safe direction: it never
     * under-warns on an expensive hop.
     */
    fun estimateInputTokens(systemPrompt: String, messages: List<ChatMessage>, tools: List<ToolSchema>): Long {
        var chars = systemPrompt.length.toLong()
        for (message in messages) {
            chars += message.text.length + message.thinking.length
            for (call in message.toolCalls) chars += call.name.length + call.argumentsJson.length
        }
        for (tool in tools) chars += tool.wireChars
        return (chars + 2) / 3
    }
}
