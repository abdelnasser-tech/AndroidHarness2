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
 * is treated as cold-likely. A recent main or keepalive row on the
 * same model is warm evidence and never warns. A model switch means
 * the warm prefix belongs to another model. No prior main row means
 * this session's prefix was never sent, so it is cold by definition.
 *
 * The warning is once per cold episode: [Warning.ackKey] names the
 * episode (session, last row, model, reason) and the caller records
 * it when the user sends anyway or compacts, so neither choice
 * re-warns on the resend. Cancelling records nothing; the next send
 * attempt warns again.
 */
internal object TurnCostGuard {
    const val THRESHOLD_USD = 0.02
    const val LONG_IDLE_MINUTES = 180L

    enum class Reason { NO_PRIOR_REQUEST, LONG_IDLE, MODEL_CHANGED }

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
    ): Warning? {
        if (model.isNullOrBlank()) return null
        val warming = rows.filter { isMainCacheRow(it) || it.cacheClass == "keepalive" }
        val lastMain = rows.filter(::isMainCacheRow).maxByOrNull { it.createdAt }
        val lastWarming = warming.maxByOrNull { it.createdAt }
        val idleMinutes = lastWarming?.let {
            ((nowMillis - it.createdAt) / 60_000L).coerceAtLeast(0L)
        }
        val reason = when {
            lastMain == null -> Reason.NO_PRIOR_REQUEST
            lastWarming != null && lastWarming.model != model -> Reason.MODEL_CHANGED
            idleMinutes != null && idleMinutes >= LONG_IDLE_MINUTES -> Reason.LONG_IDLE
            else -> return null
        }
        // Project from the larger of the live estimate and the last
        // billed main request; either alone can understate the prefix
        // (estimate lags tool growth, last row predates appends).
        val projected = maxOf(
            estimateTokens?.toLong() ?: 0L,
            lastMain?.inputTokens ?: 0L,
        )
        if (projected <= 0L) return null
        val cold = ModelPrices.estimate(model, projected, 0, providerKey = providerKey)
            ?: return null
        if (cold <= THRESHOLD_USD) return null
        val warm = ModelPrices.estimate(
            model, projected, 0,
            cachedTokens = projected * 95 / 100,
            providerKey = providerKey,
        ) ?: cold
        val ackKey = listOf(
            sessionId.orEmpty(),
            (lastWarming?.rowId ?: 0L).toString(),
            model,
            reason.name,
        ).joinToString("|")
        if (ackKey in ackedKeys) return null
        return Warning(projected, cold, warm, reason, idleMinutes, ackKey)
    }
}
