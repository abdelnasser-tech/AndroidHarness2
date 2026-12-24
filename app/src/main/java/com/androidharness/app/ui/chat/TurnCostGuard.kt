package com.androidharness.app.ui.chat

import com.androidharness.app.data.db.UsageEventEntity
import com.androidharness.app.llm.ModelPrices

/**
 * Pre-send turn cost guard: when the next request is projected to go
 * out cold (no warm prefix evidence) and the cold input bill alone
 * clears [THRESHOLD_USD], warn before sending and offer compact
 * first. On device a 586,182-token cold return billed ~$0.041 of a
 * $0.047 turn with no warning; compacting first would have shrunk
 * the prefix before paying full price for it.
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
 * The warning is once per cold episode: [Warning.ackKey] names the
 * episode (session, last row, model, reason) and the caller records
 * it when the user sends anyway or compacts, so neither choice
 * re-warns on the resend. Cancelling records nothing; the next send
 * attempt warns again.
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

    data class Warning(
        val projectedTokens: Long,
        val coldCostUsd: Double,
        val warmCostUsd: Double,
        val reason: Reason,
        /** Minutes since the last warming row; null when none exists. */
        val idleMinutes: Long?,
        val ackKey: String,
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
        return Warning(projected, cold, warm, reason, idleMinutes, ackKey)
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
