package com.androidharness.app.llm

/** Rough list prices ($ per 1M tokens) for common model families, backed by models.dev. */
object ModelPrices {
    data class Cost(
        val input: Double, // $/1M prompt tokens
        val output: Double, // $/1M completion tokens
        /** Cache-read multiplier vs input price (0.1x to 0.5x). */
        val cacheRead: Double = 0.25,
        /** Cache-write multiplier vs input price (1.0x to 1.25x). */
        val cacheWrite: Double = 1.0,
        /** False when no cache-write rate is published (Meta): writes are unpriceable, not free. */
        val cacheWriteKnown: Boolean = true,
        /** False when no cache-read rate is published: cached tokens are unpriceable, not 0.25x. */
        val cacheReadKnown: Boolean = true,
    )

    private val table = listOf(
        // prefix to the *input* (input $/M, output $/M, cache-read $/M multiplier, cache-write $/M multiplier)
        "claude-opus-4" to Cost(15.0, 75.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-opus" to Cost(15.0, 75.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-sonnet-4.5" to Cost(3.0, 15.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-sonnet-4" to Cost(3.0, 15.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-sonnet" to Cost(3.0, 15.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-3-7-sonnet" to Cost(3.0, 15.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-3-5-sonnet" to Cost(3.0, 15.0, cacheRead = 0.1, cacheWrite = 1.25),
        "claude-haiku" to Cost(0.80, 4.0, cacheRead = 0.1, cacheWrite = 1.25),
        "gpt-4o-mini" to Cost(0.15, 0.60, cacheRead = 0.5, cacheWrite = 1.0),
        "gpt-4o" to Cost(2.50, 10.0, cacheRead = 0.5, cacheWrite = 1.0),
        "gpt-4.1-mini" to Cost(0.40, 1.60, cacheRead = 0.5, cacheWrite = 1.0),
        "gpt-4.1" to Cost(2.0, 8.0, cacheRead = 0.5, cacheWrite = 1.0),
        "gpt-5-mini" to Cost(0.25, 2.0, cacheRead = 0.25, cacheWrite = 1.0),
        "gpt-5" to Cost(1.25, 10.0, cacheRead = 0.25, cacheWrite = 1.0),
        "o1-mini" to Cost(1.10, 4.40, cacheRead = 0.5, cacheWrite = 1.0),
        "o1" to Cost(15.0, 60.0, cacheRead = 0.5, cacheWrite = 1.0),
        "o3-mini" to Cost(1.10, 4.40, cacheRead = 0.5, cacheWrite = 1.0),
        "o3" to Cost(10.0, 40.0, cacheRead = 0.5, cacheWrite = 1.0),
        "o4-mini" to Cost(1.10, 4.40, cacheRead = 0.5, cacheWrite = 1.0),
        "gemini-2.5-flash" to Cost(0.30, 2.50, cacheRead = 0.25, cacheWrite = 1.0),
        "gemini-2.5-pro" to Cost(1.25, 10.0, cacheRead = 0.25, cacheWrite = 1.0),
        "gemini-2.0-flash" to Cost(0.10, 0.40, cacheRead = 0.25, cacheWrite = 1.0),
        "gemini-1.5-pro" to Cost(1.25, 5.0, cacheRead = 0.25, cacheWrite = 1.0),
        "gemini-1.5-flash" to Cost(0.075, 0.30, cacheRead = 0.25, cacheWrite = 1.0),
        "deepseek-chat" to Cost(0.28, 0.42, cacheRead = 0.25, cacheWrite = 1.0),
        "deepseek-v3" to Cost(0.28, 0.42, cacheRead = 0.25, cacheWrite = 1.0),
        "deepseek-r1" to Cost(0.55, 2.19, cacheRead = 0.25, cacheWrite = 1.0),
        // DeepSeek V4.1 list rates are the peak rates; off-peak is half.
        "deepseek-v4.1" to Cost(0.30, 1.20, cacheRead = 0.02, cacheWrite = 1.0),
        "llama-3.3-70b" to Cost(0.59, 0.79, cacheRead = 0.25, cacheWrite = 1.0),
        "llama-3.1-8b" to Cost(0.05, 0.08, cacheRead = 0.25, cacheWrite = 1.0),
        "llama-3.1-70b" to Cost(0.59, 0.79, cacheRead = 0.25, cacheWrite = 1.0),
        "llama-3.1-405b" to Cost(2.50, 5.0, cacheRead = 0.25, cacheWrite = 1.0),
        "qwen3" to Cost(0.30, 1.20, cacheRead = 0.25, cacheWrite = 1.0),
        "qwen-2.5-coder" to Cost(0.30, 1.20, cacheRead = 0.25, cacheWrite = 1.0),
        "mistral-large" to Cost(2.0, 6.0, cacheRead = 0.25, cacheWrite = 1.0),
        "mistral-small" to Cost(0.20, 0.60, cacheRead = 0.25, cacheWrite = 1.0),
        "codestral" to Cost(0.30, 0.90, cacheRead = 0.25, cacheWrite = 1.0),
        "grok-2" to Cost(2.0, 10.0, cacheRead = 0.25, cacheWrite = 1.0),
        "grok-beta" to Cost(5.0, 15.0, cacheRead = 0.25, cacheWrite = 1.0),
    )

    /**
     * Known list price only, or null. Unknown models used to fall through
     * to a keyword heuristic ($0.50/$2.00, "flash" $0.15, "opus" $5.00…)
     * and every surface then presented that invention as an estimate:
     * session cost, stats hero, turn-cost guard, and the task budget all
     * priced models nobody had a rate for, while the cache footer (which
     * prices from explicit rates only) correctly said unknown. Meta's own
     * models were not in this table at all, so muse-ember-1.1 priced at
     * the $0.50 heuristic instead of its $0.07 list rate (~7x over)
     * whenever the models.dev catalog had no entry for it.
     *
     * [perRequestInputTokens] is the size of ONE request, for tiered
     * rates (Ember 1.0 long-context). Aggregated session/stats totals
     * must not pass their sum: a session total over the tier threshold
     * does not mean any single request crossed it.
     */
    fun costFor(model: String, providerKey: String? = null, perRequestInputTokens: Long = 0): Cost? {
        if (com.androidharness.app.local.LocalModelCatalog.isLocal(model)) return Cost(0.0, 0.0, 0.0, 0.0)
        // 1. Explicit free variants never fall through to a paid table
        // (deepseek-v4.1-flash:free contains the deepseek-v4.1 prefix).
        // findCost returns the exact-provider price or zero.
        if (ModelsDev.isExplicitFreeModel(model)) {
            val free = ModelsDev.findCost(providerKey, model)
            return if (free == null) Cost(0.0, 0.0, 0.0, 0.0) else free.toCost()
        }
        // 2. Meta Model API list prices, exact ids only, mirroring the
        // cache footer's pricing so every surface agrees on Ember/Spark.
        ModelsDev.metaCachePrices(model, perRequestInputTokens)?.let { meta ->
            return Cost(
                input = meta.input,
                output = meta.output ?: 0.0,
                cacheRead = if (meta.input > 0 && meta.read != null) meta.read / meta.input else 0.0,
                cacheWrite = 0.0,
                cacheWriteKnown = meta.write != null,
                cacheReadKnown = meta.read != null,
            )
        }
        // 3. Live / cached ModelsDev catalog.
        ModelsDev.findCost(providerKey, model)?.let { return it.toCost() }
        // 4. Offline static table. Segment-boundary match only: the old
        // contains-either-way rule priced a bare "claude" at Opus rates
        // and any id merely containing a family name at that family's
        // price. Vendor prefixes ("anthropic-claude-sonnet-4") and date
        // suffixes ("claude-sonnet-4-20250514") still match.
        val normalized = model.lowercase().replace(":", "-").replace("/", "-")
        return table.firstOrNull { (prefix, _) ->
            val pNorm = prefix.lowercase().replace(":", "-").replace("/", "-")
            normalized == pNorm || normalized.startsWith("$pNorm-") ||
                normalized.endsWith("-$pNorm") || normalized.contains("-$pNorm-")
        }?.second
        // 5. No known price. Null, never a keyword guess.
    }

    /**
     * Catalog cost as multipliers. An unpublished cache rate stays
     * unknown (estimate returns null if such tokens occurred) instead
     * of the old invented 0.25x read / 1.0x write. Two provable-zero
     * cases stay known: a $0/$0 listing, and an explicit $0 cache rate.
     * An explicit positive cache rate on a $0-input listing cannot be
     * expressed as a multiplier of zero, so it is unknown rather than
     * silently free.
     */
    private fun ModelsDev.ModelCost.toCost(): Cost {
        fun known(rate: Double?) = when {
            rate == null -> input == 0.0 && output == 0.0
            input > 0 -> true
            else -> rate == 0.0
        }
        fun ratio(rate: Double?) = if (input > 0 && rate != null) rate / input else 0.0
        return Cost(
            input = input,
            output = output,
            cacheRead = ratio(cacheRead),
            cacheWrite = ratio(cacheWrite),
            cacheWriteKnown = known(cacheWrite),
            cacheReadKnown = known(cacheRead),
        )
    }

    /**
     * Estimated cost in USD from a known list price, or null when the
     * model has none (or cached/write tokens occurred at an unpublished
     * cache rate). [perRequestInputTokens] sizes one request for tiered
     * rates; leave null for aggregated totals.
     *
     * [unreportedInputTokens] is input whose cache split the provider
     * never reported (or reported impossibly). Pricing it as uncached
     * invented a miss: the turn footer and cost dashboard already call
     * such a row's cost unknown, while session/stats aggregates fed
     * total input with reported-only cached counts and silently billed
     * the unreported share at full price. Unknown split, unknown cost
     * -- unless every rate that could apply is provably zero.
     */
    fun estimate(
        model: String,
        totalInputTokens: Long,
        outputTokens: Long,
        cachedTokens: Long = 0,
        cacheWriteTokens: Long = 0,
        providerKey: String? = null,
        perRequestInputTokens: Long? = null,
        unreportedInputTokens: Long = 0,
    ): Double? {
        val cost = costFor(model, providerKey, perRequestInputTokens ?: 0) ?: return null
        if (unreportedInputTokens > 0 &&
            !(cost.input == 0.0 && cost.cacheReadKnown && cost.cacheWriteKnown)) return null
        // Clamp the split to the prompt that was actually billed, like
        // the cache footer's per-row math: legacy/bogus totals with
        // cached > input must not charge for tokens never sent.
        val input = totalInputTokens.coerceAtLeast(0)
        val cached = cachedTokens.coerceIn(0, input)
        val writes = cacheWriteTokens.coerceIn(0, input - cached)
        if (cached > 0 && !cost.cacheReadKnown) return null
        if (writes > 0 && !cost.cacheWriteKnown) return null
        val uncached = input - cached - writes
        return (uncached / 1_000_000.0 * cost.input) +
            (cached / 1_000_000.0 * cost.input * cost.cacheRead) +
            (writes / 1_000_000.0 * cost.input * cost.cacheWrite) +
            (outputTokens.coerceAtLeast(0) / 1_000_000.0 * cost.output)
    }

    /**
     * Cost for a legacy aggregate with no per-request usage rows
     * (session totals only): the long-context tier split is unknown,
     * so a tiered model (Ember 1.0) prices only where the totals
     * prove the tier. Total input at or under the threshold proves
     * no single request crossed it (standard tier); exactly one
     * request over the threshold proves that request billed at the
     * tier rate in full. Anything else -- several requests, or an
     * unknown request count, totalling over the threshold -- could
     * be one long-context request or many standard ones, and the
     * old fallback silently chose standard, underpricing the tier
     * share roughly 3x. That case is null (unknown, disclosed by
     * callers as an unpriced model), never an invented blend.
     * Flat-rate models, unknown models, unreported cache splits,
     * and unpublished cache rates behave exactly as [estimate].
     *
     * [model] and [providerKey] must be the attribution stored with
     * the totals, never the currently selected model/provider: a
     * session total records no model, so pricing it at whatever is
     * selected now bills a switched model at the new model's rate.
     * Callers without stored attribution use
     * [estimateLegacySessionTotals] with a null model instead.
     */
    fun estimateLegacyAggregate(
        model: String,
        totalInputTokens: Long,
        outputTokens: Long,
        cachedTokens: Long = 0,
        cacheWriteTokens: Long = 0,
        requests: Long = 0,
        providerKey: String? = null,
        unreportedInputTokens: Long = 0,
    ): Double? {
        val input = totalInputTokens.coerceAtLeast(0)
        val tiered = costFor(model, providerKey, ModelsDev.LONG_CONTEXT_TIER_TOKENS + 1) !=
            costFor(model, providerKey, 0)
        if (!tiered || input <= ModelsDev.LONG_CONTEXT_TIER_TOKENS) {
            return estimate(model, totalInputTokens, outputTokens, cachedTokens,
                cacheWriteTokens, providerKey, unreportedInputTokens = unreportedInputTokens)
        }
        if (requests != 1L) return null
        return estimate(model, totalInputTokens, outputTokens, cachedTokens,
            cacheWriteTokens, providerKey,
            perRequestInputTokens = input,
            unreportedInputTokens = unreportedInputTokens)
    }

    /**
     * Cost for legacy session totals (no per-request usage rows)
     * whose serving model/provider may not be recorded anywhere.
     * Session totals store token counts only, and the current model
     * selection is mutable, so it proves nothing about who served
     * those tokens: with no stored attribution the cost is null
     * (unknown, disclosed by callers), even when the currently
     * selected model is free, flat-rate, or tier-provable. The one
     * provable case without attribution is no tokens at all, which
     * costs exactly zero under every model. With stored attribution
     * this delegates to [estimateLegacyAggregate], so tier honesty
     * and exact list prices (Meta table included) are unchanged.
     */
    internal fun estimateLegacySessionTotals(
        attributedModel: String?,
        attributedProviderKey: String?,
        totalInputTokens: Long,
        outputTokens: Long,
        cachedTokens: Long = 0,
        cacheWriteTokens: Long = 0,
        requests: Long = 0,
        unreportedInputTokens: Long = 0,
    ): Double? {
        if (totalInputTokens <= 0 && outputTokens <= 0 &&
            cachedTokens <= 0 && cacheWriteTokens <= 0) return 0.0
        val model = attributedModel?.takeIf { it.isNotBlank() } ?: return null
        return estimateLegacyAggregate(
            model, totalInputTokens, outputTokens, cachedTokens,
            cacheWriteTokens, requests = requests,
            providerKey = attributedProviderKey,
            unreportedInputTokens = unreportedInputTokens)
    }

    /**
     * Session-total tokens no usage row accounts for: the legacy
     * remainder when dated rows exist alongside older totals (or a
     * fork copied full totals but only part of the rows). Those
     * tokens have no stored model/provider, so surfaces count them
     * as an unpriced legacy share instead of letting the dated-row
     * subtotal read as the whole session cost, and never price the
     * remainder at the currently selected model. Clamped per side:
     * rows exceeding the totals (imported or repaired data) invent
     * no negative legacy share.
     */
    internal fun unattributedRemainderTokens(
        totalInputTokens: Long,
        totalOutputTokens: Long,
        attributedInputTokens: Long,
        attributedOutputTokens: Long,
    ): Long =
        (totalInputTokens - attributedInputTokens).coerceAtLeast(0) +
            (totalOutputTokens - attributedOutputTokens).coerceAtLeast(0)

    /** DeepSeek bills peak hours at double the off-peak rate. The window is UTC. */
    internal fun deepSeekOffPeak(atMillis: Long): Boolean {
        val utc = java.time.Instant.ofEpochMilli(atMillis).atZone(java.time.ZoneOffset.UTC)
        val weekday = utc.dayOfWeek.value in 1..5
        return !weekday || (utc.hour !in 1..3 && utc.hour !in 6..9)
    }

    private fun isDeepSeek(model: String) = model.contains("deepseek", ignoreCase = true)

    /** Live cost for a request that just happened. */
    fun estimateAt(
        model: String,
        totalInputTokens: Long,
        outputTokens: Long,
        cachedTokens: Long = 0,
        cacheWriteTokens: Long = 0,
        providerKey: String? = null,
        atMillis: Long,
        cacheReported: Boolean = true,
    ): Double? {
        // One request just happened: its input sizes any tiered rate.
        // An unreported cache split is unknown, not a proven miss.
        val base = estimate(model, totalInputTokens, outputTokens, cachedTokens, cacheWriteTokens, providerKey,
            perRequestInputTokens = totalInputTokens,
            unreportedInputTokens = if (cacheReported) 0 else totalInputTokens.coerceAtLeast(0))
            ?: return null
        return if (isDeepSeek(model) && deepSeekOffPeak(atMillis)) base * 0.5 else base
    }

    /**
     * Cost for tokens aggregated over time. [peakInputTokens] and friends are
     * the subsets that fell inside the peak window; the rest are billed at half.
     * [longContextInputTokens] and friends are the subsets from single
     * requests over the long-context tier threshold
     * ([ModelsDev.LONG_CONTEXT_TIER_TOKENS]); for a tiered model (Ember
     * 1.0) that subset bills at the tier rate and the remainder at the
     * standard rate. Without the split the whole aggregate priced at
     * the standard tier, silently underpricing every long-context
     * request in session/stats totals. A model with no tier (tier and
     * standard rates equal) ignores the subset, as does DeepSeek's
     * peak split for non-DeepSeek models.
     */
    fun estimateSplit(
        model: String,
        totalInputTokens: Long,
        outputTokens: Long,
        cachedTokens: Long = 0,
        cacheWriteTokens: Long = 0,
        peakInputTokens: Long = 0,
        peakOutputTokens: Long = 0,
        peakCachedTokens: Long = 0,
        peakCacheWriteTokens: Long = 0,
        providerKey: String? = null,
        unreportedInputTokens: Long = 0,
        longContextInputTokens: Long = 0,
        longContextOutputTokens: Long = 0,
        longContextCachedTokens: Long = 0,
        longContextCacheWriteTokens: Long = 0,
    ): Double? {
        val base = estimate(model, totalInputTokens, outputTokens, cachedTokens, cacheWriteTokens, providerKey,
            unreportedInputTokens = unreportedInputTokens)
            ?: return null
        // Long-context tier split. Only when the tier rate actually
        // differs: flat models keep the base estimate (and DeepSeek
        // keeps its peak handling below; no model is both today).
        // Unreported input already returned null above for any
        // nonzero rate, so the subsets price with a known split; an
        // unpriceable subset (e.g. cache writes at an unpublished
        // rate) makes the whole aggregate unknown, never partial.
        val longInput = longContextInputTokens.coerceIn(0, totalInputTokens.coerceAtLeast(0))
        if (longInput > 0 &&
            costFor(model, providerKey, ModelsDev.LONG_CONTEXT_TIER_TOKENS + 1) !=
            costFor(model, providerKey, 0)) {
            val longOutput = longContextOutputTokens.coerceIn(0, outputTokens.coerceAtLeast(0))
            val longCached = longContextCachedTokens.coerceIn(0, cachedTokens.coerceAtLeast(0))
            val longWrites = longContextCacheWriteTokens.coerceIn(0, cacheWriteTokens.coerceAtLeast(0))
            val standard = estimate(model, totalInputTokens - longInput, outputTokens - longOutput,
                cachedTokens - longCached, cacheWriteTokens - longWrites, providerKey) ?: return null
            val tiered = estimate(model, longInput, longOutput, longCached, longWrites, providerKey,
                perRequestInputTokens = ModelsDev.LONG_CONTEXT_TIER_TOKENS + 1) ?: return null
            return standard + tiered
        }
        if (!isDeepSeek(model)) return base
        val offInput = (totalInputTokens - peakInputTokens).coerceAtLeast(0)
        val offOutput = (outputTokens - peakOutputTokens).coerceAtLeast(0)
        val offCached = (cachedTokens - peakCachedTokens).coerceAtLeast(0)
        val offCacheWrite = (cacheWriteTokens - peakCacheWriteTokens).coerceAtLeast(0)
        if (offInput == 0L && offOutput == 0L && offCached == 0L && offCacheWrite == 0L) return base
        val offPeakCost = estimate(model, offInput, offOutput, offCached, offCacheWrite, providerKey) ?: return base
        return base - offPeakCost * 0.5
    }
}
