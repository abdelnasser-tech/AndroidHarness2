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

    /**
     * Cache prices for the economics-aware trigger, USD per 1M tokens.
     * [longContextPremium] is true when the same model bills more per
     * token at large input than at small input (muse-ember-1.0 above
     * 200k), which is exactly when deferring a fold stops being cheap.
     */
    data class CacheEconomics(
        val inputPerMillion: Double,
        val cacheReadPerMillion: Double,
        val longContextPremium: Boolean,
    )

    /**
     * Economics for a Meta-origin model from the in-code price table,
     * or null off the exact Meta origin / for unpriced models. The
     * premium flag compares the price at the full window against the
     * price at 200k input, so a tiered model can never read as flat.
     */
    fun cacheEconomics(baseUrl: String, model: String, contextLimit: Int): CacheEconomics? {
        if (!com.androidharness.app.llm.PromptCachePolicy.isMeta(baseUrl) &&
            !com.androidharness.app.llm.PromptCachePolicy.isMetaMessages(baseUrl)) return null
        val atLimit = com.androidharness.app.llm.ModelsDev
            .metaCachePrices(model, contextLimit.toLong()) ?: return null
        val at200k = com.androidharness.app.llm.ModelsDev
            .metaCachePrices(model, 200_000L) ?: return null
        val read = atLimit.read ?: return null
        return CacheEconomics(atLimit.input, read, atLimit != at200k)
    }

    /**
     * Fold trigger with cache economics. On a large window with no
     * long-context premium and a cache read at most 3.5 percent of the
     * uncached price (muse-ember-1.1: $0.002 vs $0.07 per 1M, 35x),
     * carrying the warm prefix is nearly free — about $0.0019 per
     * request at 943k tokens — while one fold pays summary output
     * plus a cold rebuild of the post-fold request (about $0.013 at
     * Ember rates). The default 0.75 ratio folds at 786k of a
     * 1,048,576 window and re-folds every ~636k tokens of growth;
     * deferring to 0.90 folds at 943k and re-folds every ~794k,
     * about 20 percent fewer folds (15.7 -> 12.6 per 10M growth
     * tokens) for about $0.0002 per request of extra cached carry.
     * A user ratio below the 0.75 default is an explicit earlier-fold
     * choice and is never raised; premium-priced and smaller-window
     * models keep the ratio trigger exactly. Headroom is preserved:
     * the deferred trigger never passes the hard ceiling and always
     * leaves at least the output budget (or 64k) below the window.
     */
    fun economicsThreshold(
        summary: SummarySettings,
        contextLimit: Int,
        outputTokens: Int,
        economics: CacheEconomics?,
    ): Int {
        val settings = summary.validated()
        val base = threshold(settings.tokenThreshold, contextLimit, outputTokens)
        if (economics == null || contextLimit < ECONOMICS_MIN_CONTEXT_TOKENS ||
            settings.tokenThreshold < 0.75f || economics.longContextPremium ||
            economics.inputPerMillion <= 0.0 ||
            economics.cacheReadPerMillion / economics.inputPerMillion >
                ECONOMICS_MAX_CACHE_READ_RATIO) return base
        val deferred = minOf(
            (contextLimit * ECONOMICS_DEFERRED_RATIO).toInt(),
            contextLimit - maxOf(outputTokens.coerceAtLeast(0), ECONOMICS_MIN_HEADROOM_TOKENS),
            ChatContextPolicy.compactAt(contextLimit, outputTokens),
        )
        return maxOf(base, deferred).coerceAtLeast(1)
    }

    /**
     * Absolute size where a chat is "huge" regardless of window
     * fraction: 586k of a 1M window reads 56 percent calm, yet one
     * cold miss (restart, upgrade, routing change, long idle)
     * re-bills all 586k uncached — about $0.041 at Ember 1.1 input
     * rates, more than a fold's cold rebuild capped near
     * [POST_COMPACTION_TARGET_CAP_TOKENS]. Fraction-only warnings
     * hide that; warn on absolute tokens too. The fold trigger
     * itself stays economics-deferred while warm (cached carry is
     * ~35x cheaper); this only surfaces the cold-risk tradeoff so
     * compacting before a restart/idle gap is an informed choice.
     */
    const val HUGE_CONTEXT_WARN_TOKENS = 400_000

    fun isHugeContext(usedTokens: Int): Boolean =
        usedTokens >= HUGE_CONTEXT_WARN_TOKENS

    /** USD one fully cold request at [usedTokens] re-bills uncached. */
    fun coldMissCostUsd(usedTokens: Int, economics: CacheEconomics?): Double? =
        economics?.takeIf { it.inputPerMillion > 0.0 }
            ?.let { usedTokens.coerceAtLeast(0) * it.inputPerMillion / 1_000_000.0 }

    /** Economics deferral only on windows where fold frequency dominates. */
    const val ECONOMICS_MIN_CONTEXT_TOKENS = 512_000

    /** Deferred fold point on a flat-priced, cheap-cache window. */
    const val ECONOMICS_DEFERRED_RATIO = 0.90

    /** Cache read must be at most this share of uncached input price. */
    const val ECONOMICS_MAX_CACHE_READ_RATIO = 0.035

    /** Minimum tokens left below the window at the deferred trigger. */
    const val ECONOMICS_MIN_HEADROOM_TOKENS = 65_536

    /**
     * [retainBasisTokens] sizes the retained tail. It is the smaller of
     * the ratio threshold and the estimate that actually fired: a count
     * trigger at 411K against a 750K threshold retained toward half of
     * 750K, landing near 380K, barely below where it started, so the
     * retained messages re-armed the count trigger and it folded again
     * four rounds later. Basing retention on the firing estimate lands
     * near half of 411K instead.
     */
    data class Decision(val threshold: Int, val needsCompaction: Boolean,
        val retainBasisTokens: Int = threshold)

    fun decide(summary: SummarySettings, estimateTokens: Int, contextLimit: Int,
        outputTokens: Int, messageCount: Int, force: Boolean, scale: (Int) -> Int,
        economics: CacheEconomics? = null): Decision {
        val settings = summary.validated()
        val threshold = scale(economicsThreshold(settings, contextLimit, outputTokens, economics))
        return Decision(threshold, shouldCompact(settings, estimateTokens, threshold, messageCount, force),
            retainBasisTokens = minOf(threshold, estimateTokens.coerceAtLeast(1)))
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
        // The message-count trigger needs a near-limit token floor.
        // Without one, 25 messages at 411K of a 1M window (ratio 0.75,
        // threshold 750K) folded the chat and reset the cached prefix
        // to save little. Cache is the priority: the count trigger may
        // only fire once token use reaches 90 percent of the ratio
        // threshold (675K in that case), so it can pull compaction
        // slightly earlier than the ratio trigger, never far earlier.
        // The saved toggle is left as the user set it; the floor makes
        // it safe. Manual /compact is explicit and does not come
        // through here, so it stays exempt.
        return settings.byMessageCount && messageCount >= settings.messageCountThreshold &&
            estimateTokens.toLong() * 100 >=
                tokenThreshold.coerceAtLeast(1).toLong() * MESSAGE_COUNT_TOKEN_FLOOR_PERCENT
    }

    /** Message-count compaction only fires at or above this percent of the token threshold. */
    const val MESSAGE_COUNT_TOKEN_FLOOR_PERCENT = 90

    /**
     * Whether auto-compaction is likely to fire this round, estimated
     * before turn-boundary hygiene runs. Hygiene rewrites early history;
     * when compaction is about to fold that history anyway, the batch
     * only destroys the warm prefix the summary could have replayed, so
     * the caller defers hygiene and lets compaction fold the exact prior
     * bytes. Tool schemas are not built yet at that point, so a bounded
     * overhead allowance stands in for them; overestimating only defers
     * one hygiene batch to the next turn boundary.
     */
    fun likelyBeforeHygiene(
        summary: SummarySettings,
        working: List<com.androidharness.app.core.ChatMessage>,
        systemChars: Long,
        contextLimit: Int,
        outputTokens: Int,
        force: Boolean,
        scale: (Int) -> Int,
        charsPerToken: Double?,
        anchor: ContextEstimator.Anchor?,
        anchorKey: String,
        economics: CacheEconomics? = null,
    ): Boolean {
        if (!summary.validated().enabled) return false
        if (force) return true
        val estimate = estimateBeforeHygiene(working, systemChars,
            charsPerToken, anchor, anchorKey)
        val messageCount = working.drop(working.indexOfLast {
            it.role == com.androidharness.app.core.Role.SYSTEM &&
                it.text.startsWith(AgentEngine.COMPACTION_PREFIX)
        } + 1).count {
            !it.ephemeral && it.role != com.androidharness.app.core.Role.SYSTEM
        }
        return decide(summary, estimate, contextLimit, outputTokens,
            messageCount, force, scale, economics).needsCompaction
    }

    /**
     * Rough pre-hygiene estimate: serialized chars plus system, a
     * bounded tool-schema allowance, and 1,024 tokens per present
     * image. Shared by the compaction-likelihood check and context
     * image relief so both judge the same number.
     */
    fun estimateBeforeHygiene(
        working: List<com.androidharness.app.core.ChatMessage>,
        systemChars: Long,
        charsPerToken: Double?,
        anchor: ContextEstimator.Anchor?,
        anchorKey: String,
    ): Int {
        val chars = working.sumOf { ContextEstimator.messageChars(it) } +
            systemChars.coerceAtLeast(0) + HYGIENE_TOOL_CHARS_ALLOWANCE
        val imageTokens = working.sumOf { ContextEstimator.presentImages(it) } * 1_024
        return ContextEstimator.estimate(chars, imageTokens, charsPerToken, anchor, anchorKey) +
            HYGIENE_OVERHEAD_TOKENS_ALLOWANCE
    }

    /** Tool-schema chars allowance before the round tool list exists. */
    const val HYGIENE_TOOL_CHARS_ALLOWANCE = 120_000L

    /** Fixed overhead allowance on top of the serialized estimate. */
    const val HYGIENE_OVERHEAD_TOKENS_ALLOWANCE = 30_000

    /**
     * Hard cap on the verbatim tail, whatever the window. Everything
     * after the inserted summary is a cold prefix on the first
     * post-fold request — the tail bytes existed before, but at a
     * different offset behind different preceding bytes, so the
     * provider cache cannot serve them. Device evidence: a fold at a
     * 750K trigger retained toward half the trigger and kept 297
     * messages / a ~353K-token prefix; the first post-fold request
     * hit 3.76% cache with 340,279 uncached tokens. Half-the-trigger
     * sizing optimizes fold frequency and ignores that cold cost,
     * which scales with the window: those 340,279 uncached tokens cost
     * about $0.0238 at Ember rates, while the 296,721 removed tokens
     * save only their cache-read price (about $0.00059) per later hit
     * request, so input price alone needs roughly 39 later hit
     * requests to repay the cold rebuild, before summary cost. 64K
     * tokens of verbatim tail is still an order of magnitude more
     * than the summary itself, and the smaller post-fold total leaves
     * more growth room before the next fold, not less. Smaller
     * windows are unaffected: half the trigger minus overhead is
     * already below the cap there.
     */
    const val MAX_RETAINED_TAIL_TOKENS = 64_000

    /**
     * Absolute cap on the whole post-compaction request (fixed
     * overhead, summary, and tail), binding when overhead is large
     * enough that even a capped tail would leave the folded request
     * oversized. The tail cap above is normally the stricter bound;
     * this is the outer bound, and the caller's post-fold acceptance
     * check derives from it.
     */
    const val POST_COMPACTION_TARGET_CAP_TOKENS = 160_000

    /**
     * Token budget for the verbatim tail kept after a summary: half
     * the trigger capped at [POST_COMPACTION_TARGET_CAP_TOKENS],
     * minus fixed overhead (system prompt and tool schemas, resent
     * every round) and the summary allowance, capped at
     * [MAX_RETAINED_TAIL_TOKENS] because the retained tail is paid
     * cold once per fold. [deepen] halves the tail for a repeat or
     * overflow compaction, where the first cut plainly did not leave
     * enough room.
     */
    fun retainedBudgetTokens(
        threshold: Int,
        fixedOverheadTokens: Int,
        summaryAllowanceTokens: Int,
        deepen: Boolean = false,
    ): Int {
        val postTarget = minOf(threshold.coerceAtLeast(1) / 2, POST_COMPACTION_TARGET_CAP_TOKENS)
        val budget = postTarget - fixedOverheadTokens.coerceAtLeast(0) -
            summaryAllowanceTokens.coerceAtLeast(0)
        val capped = budget.coerceIn(0, MAX_RETAINED_TAIL_TOKENS)
        return if (deepen) capped / 2 else capped
    }

    /**
     * How many trailing messages to keep verbatim: fill [budgetTokens]
     * from the end by estimated size, not by a fixed message count, so a
     * tail of short turns keeps more context and a tail with one huge
     * tool result keeps less. At least the last message always stays,
     * something must remain to summarize, and the tail never starts with
     * a tool result whose call was folded into the summary: the boundary
     * moves back to include that call instead. Pair integrity wins
     * over the budget, so that inclusion (and a single last message
     * larger than the whole budget, kept verbatim rather than
     * truncated) can exceed [budgetTokens]; the caller's post-fold
     * estimate then decides on a deeper cut or an explicit error.
     */
    fun retainedCount(
        messageTokens: List<Int>,
        roles: List<com.androidharness.app.core.Role>,
        budgetTokens: Int,
    ): Int {
        if (messageTokens.isEmpty()) return 0
        var count = 0
        var used = 0L
        for (index in messageTokens.indices.reversed()) {
            val size = messageTokens[index].coerceAtLeast(0).toLong()
            if (count > 0 && used + size > budgetTokens.coerceAtLeast(0)) break
            used += size
            count++
            if (count >= messageTokens.size - 1) break
        }
        count = count.coerceIn(1, messageTokens.size)
        while (count < messageTokens.size &&
            roles.getOrNull(messageTokens.size - count) == com.androidharness.app.core.Role.TOOL) {
            count++
        }
        // Cap can leave tail starting with tool result when older must
        // stay non-empty; move boundary past results instead.
        if (count >= messageTokens.size && messageTokens.size > 1) {
            count = messageTokens.size - 1
            while (count > 0 &&
                roles.getOrNull(messageTokens.size - count) == com.androidharness.app.core.Role.TOOL) {
                count--
            }
        }
        return count
    }

    /** Rounds after a compaction during which another automatic one is held off. */
    const val HYSTERESIS_ROUNDS = 4

    /**
     * True when a fresh automatic compaction should be held off: one just
     * ran within [HYSTERESIS_ROUNDS] rounds, the provider has not rejected
     * the request as too long, and the estimate is still below the hard
     * ceiling where the next request would likely overflow. Folding again
     * that soon pays a second summary and a second cold prefix in the
     * same turn, which is the failure this guards. When the ceiling is
     * reached anyway the caller compacts with a deeper cut.
     */
    fun suppressedByHysteresis(
        roundsSinceCompaction: Int,
        overflowForced: Boolean,
        estimateTokens: Int,
        hardCeilingTokens: Int,
        compactionsThisRun: Int = 0,
    ): Boolean = !overflowForced &&
        estimateTokens < hardCeilingTokens.coerceAtLeast(1) &&
        // One automatic compaction per turn: the round hysteresis alone
        // let a second fold through on round five of the same turn,
        // paying a second summary and a second cold prefix. Only a
        // provider overflow or the hard ceiling overrides this.
        (compactionsThisRun > 0 || roundsSinceCompaction in 0 until HYSTERESIS_ROUNDS)

    /**
     * Whether an edit or regenerate truncation keeps the compaction
     * summary: it does when the truncation point is at or after the
     * compaction boundary, because the summary only covers messages
     * before that boundary and none of them are being removed. Clearing
     * it anyway forced a fresh cold summary of the same history.
     */
    fun keepSummaryOnTruncate(compactionBefore: Long, truncationCreatedAt: Long): Boolean =
        compactionBefore > 0 && truncationCreatedAt >= compactionBefore
}
