package com.androidharness.app.ui.chat

import com.androidharness.app.data.db.UsageEventEntity
import com.androidharness.app.llm.ModelPrices

/**
 * Pre-send turn cost guard: when the next request is projected to go
 * out cold (no warm prefix evidence) and the cold input bill alone
 * clears [THRESHOLD_USD], automatically choose the cheaper expected
 * path, send or compact-then-send, with no user prompt. Compaction
 * is not assumed cheaper: it re-sends the history to summarize it,
 * pays summary output, and then pays a cold post-fold prefix, so
 * all three are priced against sending now plus expected future
 * warm carry over [HORIZON_TURNS].
 *
 * Cold is projected, never proven: Meta publishes no cache TTL, and
 * retention demonstrably died across a 341-minute uncovered gap, so
 * [LONG_IDLE_MINUTES] of silence since the last main/keepalive row
 * *for this model and provider* is treated as cold-likely. Warm
 * evidence is per identity, not just the newest row: dual-planning
 * alternates plan/act models every turn and a switch back to a
 * recently used model reuses its prefix, so only the newest row
 * would false-warn both. A provider switch under the same model
 * name is still a different cache. No prior main row means this
 * session's prefix was never sent, so it is cold by definition —
 * but a brand-new chat's first send is unavoidably cold and mostly
 * system/tools prefix that compacting cannot shrink, so that case
 * only warns when the compactable history itself is large (an
 * imported or forked chat), never on every first message to an
 * expensive model.
 *
 * The decision is once per cold episode: [Warning.ackKey] names the
 * episode (session, last row, model, reason) and the caller records
 * it before acting, so the automatic resend never loops back into
 * the guard. There is no dialog and no cancel path.
 */
object TurnCostGuard {
    const val THRESHOLD_USD = 0.02
    const val LONG_IDLE_MINUTES = 180L

    /**
     * History mass below which a first send never warns: at $3/M the
     * money threshold alone trips at 6,667 tokens, under any real
     * system+tools prefix, so without this gate every new chat on a
     * pricier model would open with a compact-first dialog that
     * compacting an empty history cannot satisfy.
     */
    const val MIN_FIRST_SEND_HISTORY_TOKENS = 50_000

    enum class Reason { NO_PRIOR_REQUEST, LONG_IDLE, MODEL_CHANGED, PROVIDER_CHANGED }

    enum class Action { SEND, COMPACT }

    /** Turns priced, current included, when comparing send vs compact. */
    const val HORIZON_TURNS = 8

    /** Minimum expected saving before a destructive fold is chosen. */
    const val MIN_COMPACT_SAVING_USD = 0.01
    const val MIN_COMPACT_SAVING_FRACTION = 0.10

    data class Warning(
        val projectedTokens: Long,
        val coldCostUsd: Double,
        val warmCostUsd: Double,
        val reason: Reason,
        /** Minutes since the last warming row; null when none exists. */
        val idleMinutes: Long?,
        val ackKey: String,
        val action: Action = Action.SEND,
        val coldProbability: Double = 1.0,
        val expectedSendUsd: Double = coldCostUsd,
        val expectedCompactUsd: Double = Double.POSITIVE_INFINITY,
        val postCompactTokens: Long = projectedTokens,
    )

    fun evaluate(
        sessionId: String?,
        rows: List<UsageEventEntity>,
        estimateTokens: Int?,
        model: String?,
        providerKey: String?,
        nowMillis: Long,
        ackedKeys: Set<String>,
        providerName: String? = null,
        historyTokens: Int? = null,
        providerId: String? = null,
        fixedTokens: Int? = null,
    ): Warning? {
        if (model.isNullOrBlank()) return null
        // Rows are loaded per session asynchronously; right after a
        // chat switch (or in a brand-new unsaved chat) the caller can
        // still hold the previous session's rows. Another session's
        // warmth says nothing about this prefix, so drop them.
        val own = if (sessionId == null) emptyList()
            else rows.filter { it.sessionId == sessionId }
        val warming = own.filter { isMainCacheRow(it) || it.cacheClass == "keepalive" }
        val lastMain = own.filter(::isMainCacheRow).maxByOrNull { it.createdAt }
        val lastWarming = warming.maxByOrNull { it.createdAt }
        // Warm evidence must match the identity about to send: same
        // model, and same provider when both sides identify one.
        // Stored provider id (v33) wins when both sides have it, so a
        // rename no longer false-warns and two same-named providers
        // no longer share warmth; legacy rows fall back to the name
        // match (a different endpoint under one model name is a
        // guaranteed cold cache that must not stay silent).
        val sameIdentity = warming.filter {
            it.model == model && when {
                !providerId.isNullOrBlank() && !it.providerId.isNullOrBlank() ->
                    it.providerId == providerId
                else -> providerName.isNullOrBlank() || it.providerName.isBlank() ||
                    it.providerName == providerName
            }
        }.maxByOrNull { it.createdAt }
        fun idleOf(row: UsageEventEntity?): Long? = row?.let {
            ((nowMillis - it.createdAt) / 60_000L).coerceAtLeast(0L)
        }
        val reason: Reason
        val idleMinutes: Long?
        when {
            lastMain == null -> {
                if (historyTokens != null &&
                    historyTokens < MIN_FIRST_SEND_HISTORY_TOKENS) return null
                reason = Reason.NO_PRIOR_REQUEST
                idleMinutes = null
            }
            sameIdentity == null -> {
                reason = if (warming.any { it.model == model })
                    Reason.PROVIDER_CHANGED else Reason.MODEL_CHANGED
                idleMinutes = idleOf(lastWarming)
            }
            else -> {
                idleMinutes = idleOf(sameIdentity)
                if (idleMinutes == null || idleMinutes < LONG_IDLE_MINUTES) return null
                reason = Reason.LONG_IDLE
            }
        }
        // Project from the larger of the live estimate and the last
        // billed main request; either alone can understate the prefix
        // (estimate lags tool growth, last row predates appends).
        val projected = maxOf(
            estimateTokens?.toLong() ?: 0L,
            lastMain?.inputTokens ?: 0L,
        )
        if (projected <= 0L) return null
        val cold = ModelPrices.estimate(model, projected, 0, providerKey = providerKey,
            perRequestInputTokens = projected)
            ?: return null
        if (cold <= THRESHOLD_USD) return null
        val warm = ModelPrices.estimate(
            model, projected, 0,
            cachedTokens = projected * 95 / 100,
            providerKey = providerKey,
            perRequestInputTokens = projected,
        ) ?: cold
        val ackKey = listOf(
            sessionId.orEmpty(),
            ((sameIdentity ?: lastWarming)?.rowId ?: 0L).toString(),
            model,
            providerName.orEmpty(),
            reason.name,
        ).joinToString("|")
        if (ackKey in ackedKeys) return null
        val decision = decide(
            model = model,
            providerKey = providerKey,
            projectedTokens = projected,
            historyTokens = historyTokens?.toLong(),
            fixedTokens = fixedTokens?.toLong(),
            coldCostUsd = cold,
            warmCostUsd = warm,
            reason = reason,
            idleMinutes = idleMinutes,
        )
        return Warning(
            projected, cold, warm, reason, idleMinutes, ackKey,
            action = decision.action,
            coldProbability = decision.coldProbability,
            expectedSendUsd = decision.expectedSendUsd,
            expectedCompactUsd = decision.expectedCompactUsd,
            postCompactTokens = decision.postCompactTokens,
        )
    }

    data class Decision(
        val action: Action,
        val coldProbability: Double,
        val expectedSendUsd: Double,
        val expectedCompactUsd: Double,
        val postCompactTokens: Long,
    )

    /**
     * Expected-cost choice. Sending prices the current request at
     * the cold probability plus warm carry for the remaining
     * horizon. Compacting prices (1) the summary request itself,
     * which replays the same projected prefix at the same cold
     * probability, (2) summary output, (3) the first post-fold
     * request cold at the shrunken size, and (4) warm carry of the
     * shrunken prefix for the remaining horizon. A fold is chosen
     * only when it wins by a material margin, so estimation noise
     * never destroys context for fractions of a cent. Unknown or
     * unpriceable compaction inputs fall back to SEND.
     */
    fun decide(
        model: String,
        providerKey: String?,
        projectedTokens: Long,
        historyTokens: Long?,
        fixedTokens: Long?,
        coldCostUsd: Double,
        warmCostUsd: Double,
        reason: Reason,
        idleMinutes: Long?,
    ): Decision {
        val pCold = coldProbability(reason, idleMinutes)
        val futureTurns = (HORIZON_TURNS - 1).coerceAtLeast(0)
        // Future carry at 99% cached: real warm hits run 99%+,
        // pricing carry at 95% inflates compaction savings.
        val carryWarm = ModelPrices.estimate(
            model, projectedTokens, 0L,
            cachedTokens = (projectedTokens * 0.99).toLong(),
            providerKey = providerKey,
            perRequestInputTokens = projectedTokens,
        ) ?: warmCostUsd
        val expectedSend = pCold * coldCostUsd + (1.0 - pCold) * warmCostUsd +
            futureTurns * carryWarm
        val history = (historyTokens ?: projectedTokens).coerceIn(0L, projectedTokens)
        val fixed = (fixedTokens ?: (projectedTokens - history))
            .coerceIn(0L, projectedTokens)
        // Summary size grows slowly with history and is capped well
        // under the compactor's hard output cap; retained verbatim
        // tail mirrors AutoCompaction's 64k cap.
        val summaryTokens = (history / 75L).coerceIn(1_000L, 6_000L)
        val retainedTokens = minOf(64_000L, history / 4L)
        val postTokens = minOf(
            projectedTokens,
            fixed + summaryTokens + retainedTokens,
        ).coerceAtLeast(1L)
        fun price(tokens: Long, cachedShare: Double, outputTokens: Long = 0L): Double? =
            ModelPrices.estimate(
                model, tokens, outputTokens,
                cachedTokens = (tokens * cachedShare).toLong(),
                providerKey = providerKey,
                perRequestInputTokens = tokens,
            )
        val summaryInputCold = price(projectedTokens, 0.0)
        val summaryInputWarm = price(projectedTokens, 0.99)
        val summaryOutput = price(0L, 0.0, summaryTokens)
        val postCold = price(postTokens, 0.0)
        val postWarm = price(postTokens, 0.99)
        if (summaryInputCold == null || summaryInputWarm == null ||
            summaryOutput == null || postCold == null || postWarm == null ||
            postTokens >= projectedTokens ||
            postTokens > projectedTokens * 7 / 10 ||
            history < MIN_FIRST_SEND_HISTORY_TOKENS) {
            return Decision(Action.SEND, pCold, expectedSend,
                Double.POSITIVE_INFINITY, postTokens)
        }
        val expectedCompact =
            pCold * summaryInputCold + (1.0 - pCold) * summaryInputWarm +
            summaryOutput + postCold + futureTurns * postWarm
        val saving = expectedSend - expectedCompact
        val material = saving >= maxOf(
            MIN_COMPACT_SAVING_USD,
            expectedSend * MIN_COMPACT_SAVING_FRACTION,
        )
        return Decision(
            if (material) Action.COMPACT else Action.SEND,
            pCold, expectedSend, expectedCompact, postTokens,
        )
    }

    /**
     * Probability the prefix is actually cold. Identity changes and
     * first sends are cold by construction. Long idle is a rising
     * hazard, never certainty: retention is a hint, device evidence
     * has both a 227m hit and a 341m miss, so pricing idle as
     * surely cold would overpay for folds.
     */
    fun coldProbability(reason: Reason, idleMinutes: Long?): Double = when (reason) {
        Reason.NO_PRIOR_REQUEST, Reason.MODEL_CHANGED, Reason.PROVIDER_CHANGED -> 1.0
        Reason.LONG_IDLE -> {
            val idle = (idleMinutes ?: LONG_IDLE_MINUTES).coerceAtLeast(0L)
            when {
                idle < LONG_IDLE_MINUTES -> 0.25
                idle < 360L -> 0.55 + (idle - LONG_IDLE_MINUTES) / 180.0 * 0.20
                idle < 720L -> 0.75 + (idle - 360L) / 360.0 * 0.15
                idle < 1_440L -> 0.90 + (idle - 720L) / 720.0 * 0.07
                else -> 0.97
            }
        }
    }

    /**
     * USD one fully cold request at [usedTokens] re-bills uncached,
     * for the huge-context warning: "400K tokens" alone does not say
     * whether a cold miss costs $0.03 (Ember) or $1.20 (Sonnet).
     * Null for a blank model, no tokens, a zero price
     * (explicit-free/local), or a model with no known list price, so
     * the warning falls back to its token-only wording instead of
     * quoting an invented rate.
     */
    fun coldMissCostUsd(model: String?, usedTokens: Long, providerKey: String?): Double? {
        if (model.isNullOrBlank() || usedTokens <= 0L) return null
        return ModelPrices.estimate(model, usedTokens, 0, providerKey = providerKey,
            perRequestInputTokens = usedTokens)
            ?.takeIf { it > 0.0 }
    }
}
