package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.UsageEventEntity
import com.androidharness.app.ui.chat.cachePricesFor
import com.androidharness.app.ui.chat.cacheSavings
import com.androidharness.app.ui.chat.totalInputCost
import com.androidharness.app.ui.chat.validCacheUsage

/**
 * Phase 1 cost/cache dashboard aggregation (COST_DASHBOARD_SPEC.md section 6):
 * pure math over existing usage_events rows, no migration. Reuses the per-row
 * cost functions from CacheUsage.kt; never reimplements pricing.
 *
 * Rules that keep the money honest:
 * - Hit rate is weighted: sum(cached) / sum(input) over valid rows only.
 *   Per-request percentages are never averaged.
 * - Rows failing [validCacheUsage] are "unknown": excluded from the hit-rate
 *   denominator, counted and surfaced separately, never treated as 0% or 100%.
 * - Cost is estimated input cost excluding output (no output price is saved).
 *   Rows whose cost cannot be priced (unknown model, unknown cache-write
 *   price) contribute to [unknownCostRows]; [knownInputCost] is then a known
 *   subtotal, not a fake exact total.
 */
internal data class CostDashboardSummary(
    val requests: Int = 0,
    val validRequests: Int = 0,
    val unknownRequests: Int = 0,
    /** Input tokens over valid rows only; the hit-rate denominator. */
    val validInput: Long = 0,
    val cached: Long = 0,
    val cacheWrite: Long = 0,
    val output: Long = 0,
    /** Input tokens on unknown rows, for the partial-data badge. */
    val unknownInput: Long = 0,
    /** Known subtotal of estimated input cost, excluding output. */
    val knownInputCost: Double = 0.0,
    val unknownCostRows: Int = 0,
    /** Known subtotal of cache savings versus full input price. */
    val knownSavings: Double = 0.0,
    val unknownSavingsRows: Int = 0,
    /** Valid rows with no known price at all (unknown model). */
    val unknownPriceRows: Int = 0,
    val unknownPriceInput: Long = 0,
    // Paired cost/savings subtotal backing noCacheMultiple; not shown directly.
    val pairedCost: Double = 0.0,
    val pairedSavings: Double = 0.0,
    val keepaliveRequests: Int = 0,
    val keepaliveInput: Long = 0,
    val keepaliveCached: Long = 0,
    val keepaliveKnownInputCost: Double = 0.0,
    /**
     * Compaction spend/hit split out of the totals above, like
     * keepalive: counted in the period totals and shown
     * separately, so fold economics never hide inside the main
     * headline. Valid rows only, same rules as the totals.
     */
    val compactionRequests: Int = 0,
    val compactionInput: Long = 0,
    val compactionCached: Long = 0,
    val compactionKnownInputCost: Double = 0.0,
    val compactionUnknownCostRows: Int = 0,
) {
    val keepaliveHitRatePercent: Double? get() =
        if (keepaliveInput > 0) keepaliveCached * 100.0 / keepaliveInput else null
    val compactionHitRatePercent: Double? get() =
        if (compactionInput > 0) compactionCached * 100.0 / compactionInput else null
    val uncached: Long get() = (validInput - cached - cacheWrite).coerceAtLeast(0)

    /** Weighted hit rate in percent, or null when no valid input exists. */
    val hitRatePercent: Double? get() =
        if (validInput > 0) cached * 100.0 / validInput else null

    /** Unknown rows carry over 10% of all recorded input: hit rate is partial. */
    val partial: Boolean get() {
        val total = validInput + unknownInput
        return total > 0 && unknownInput * 10 > total
    }

    val costComplete: Boolean get() = unknownCostRows == 0 && validRequests > 0

    /**
     * "Would have cost Nx without cache", computed only over rows where both
     * cost and savings are known so the ratio never mixes subsets.
     */
    val noCacheMultiple: Double?
        get() = if (pairedCost > 0.0) (pairedCost + pairedSavings) / pairedCost else null
}

internal fun costDashboardSummary(rows: List<UsageEventEntity>): CostDashboardSummary {
    var validRequests = 0
    var validInput = 0L
    var cached = 0L
    var cacheWrite = 0L
    var output = 0L
    var unknownInput = 0L
    var knownInputCost = 0.0
    var unknownCostRows = 0
    var knownSavings = 0.0
    var unknownSavingsRows = 0
    var unknownPriceRows = 0
    var unknownPriceInput = 0L
    var pairedCost = 0.0
    var pairedSavings = 0.0
    var keepaliveRequests = 0
    var keepaliveInput = 0L
    var keepaliveCached = 0L
    var keepaliveKnownInputCost = 0.0
    var compactionRequests = 0
    var compactionInput = 0L
    var compactionCached = 0L
    var compactionKnownInputCost = 0.0
    var compactionUnknownCostRows = 0

    for (row in rows) {
        if (!validCacheUsage(row)) {
            unknownInput += row.inputTokens.coerceAtLeast(0)
            // An unreported/invalid row's cost and savings are unknown
            // too (the turn footer counts it unpriced). Skipping it
            // here left costComplete true and the "+ unknown" label
            // off a subtotal that excluded real spend.
            unknownCostRows++
            unknownSavingsRows++
            continue
        }
        validRequests++
        validInput += row.inputTokens
        cached += row.cachedTokens
        cacheWrite += row.cacheWriteTokens
        output += row.outputTokens.coerceAtLeast(0)

        val price = cachePricesFor(row)
        if (price == null) {
            unknownPriceRows++
            unknownPriceInput += row.inputTokens
        }
        val cost = totalInputCost(row, price)
        if (cost == null) unknownCostRows++ else knownInputCost += cost
        val savings = cacheSavings(row, price)
        if (savings == null) unknownSavingsRows++ else knownSavings += savings
        if (cost != null && savings != null) {
            pairedCost += cost
            pairedSavings += savings
        }
        if (row.cacheClass == "keepalive") {
            keepaliveRequests++
            keepaliveInput += row.inputTokens
            keepaliveCached += row.cachedTokens
            if (cost != null) keepaliveKnownInputCost += cost
        }
        if (row.cacheClass == "compaction") {
            compactionRequests++
            compactionInput += row.inputTokens
            compactionCached += row.cachedTokens
            if (cost == null) compactionUnknownCostRows++
            else compactionKnownInputCost += cost
        }
    }

    return CostDashboardSummary(
        requests = rows.size,
        validRequests = validRequests,
        unknownRequests = rows.size - validRequests,
        validInput = validInput,
        cached = cached,
        cacheWrite = cacheWrite,
        output = output,
        unknownInput = unknownInput,
        knownInputCost = knownInputCost,
        unknownCostRows = unknownCostRows,
        knownSavings = knownSavings,
        unknownSavingsRows = unknownSavingsRows,
        unknownPriceRows = unknownPriceRows,
        unknownPriceInput = unknownPriceInput,
        pairedCost = pairedCost,
        pairedSavings = pairedSavings,
        keepaliveRequests = keepaliveRequests,
        keepaliveInput = keepaliveInput,
        keepaliveCached = keepaliveCached,
        keepaliveKnownInputCost = keepaliveKnownInputCost,
        compactionRequests = compactionRequests,
        compactionInput = compactionInput,
        compactionCached = compactionCached,
        compactionKnownInputCost = compactionKnownInputCost,
        compactionUnknownCostRows = compactionUnknownCostRows,
    )
}
