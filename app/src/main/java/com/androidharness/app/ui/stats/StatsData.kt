package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.ModelUsagePojo
import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.StatsUsagePojo
import java.time.Instant
import java.time.ZoneId

internal data class StatsWindow(val since: Long, val until: Long)

internal enum class StatsRange(val label: String, private val days: Long?) {
    DAY("Today", 1),
    WEEK("1 week", 7),
    MONTH("1 month", 30),
    LIFETIME("Lifetime", null);

    fun window(now: Long, zone: ZoneId = ZoneId.systemDefault()): StatsWindow {
        val count = days ?: return StatsWindow(0, Long.MAX_VALUE)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return StatsWindow(today.minusDays(count - 1).atStartOfDay(zone).toInstant().toEpochMilli(),
            today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    }
}

internal data class StatsBundle(
    val input: Long = 0,
    val output: Long = 0,
    /** Cache reads over valid reported rows only; unreported rows are unknown. */
    val cached: Long = 0,
    val cacheWrite: Long = 0,
    val requests: Long = 0,
    val sessionCount: Int = 0,
    /** Best session cache hit rate from reported usage in the selected window. */
    val peakHitRate: Double? = null,
    /** Input over valid reported rows only; the global hit-rate denominator. */
    val reportedInput: Long = 0,
) {
    /** Fresh input among reported rows; unreported input is neither fresh nor cached. */
    val freshInput: Long get() = (reportedInput - cached - cacheWrite).coerceAtLeast(0)

    /** Global hit rate over reported rows only, null when none reported. */
    val hitRate: Double? get() = if (reportedInput > 0) cached.toDouble() / reportedInput else null
}

internal data class StatsSnapshot(
    val bundle: StatsBundle = StatsBundle(),
    val byModel: List<ModelUsagePojo> = emptyList(),
    /**
     * Lifetime session-total tokens no dated usage row accounts for.
     * They carry no stored model/provider, so they stay out of
     * [byModel] and out of every cost subtotal as an explicitly
     * unknown legacy share, never attributed to the current model.
     * Zero outside Lifetime, where totals are the dated rows.
     */
    val legacyUnattributedTokens: Long = 0,
)

/** The hero, breakdown and cache metrics share one dated request snapshot. */
internal fun statsSnapshot(rows: List<StatsUsagePojo>, lifetimeSessions: List<SessionEntity>? = null): StatsSnapshot {
    // Older versions saved only session totals. Keep them in Lifetime without
    // inventing dates for those requests or attributing them to a recent chat touch.
    val totals = lifetimeSessions?.map { s ->
        StatsUsagePojo(s.id, "", "", s.totalInputTokens, s.totalOutputTokens,
            s.totalCachedTokens, s.totalCacheWriteTokens, s.requestCount)
    } ?: rows
    val sessionTotals = totals.groupBy { it.sessionId }
    // Token/request totals count every row; cache aggregates count valid
    // reported rows only, matching the session hit-rate rule (4.1-85):
    // unreported input in the denominator understated the global and
    // peak hit rates exactly as it did the per-session rate.
    val bundle = StatsBundle(totals.sumOf { it.inputTokens }, totals.sumOf { it.outputTokens },
        totals.sumOf { it.reportedCachedTokens }, totals.sumOf { it.reportedCacheWriteTokens },
        totals.sumOf { it.requests },
        sessionTotals.size, sessionTotals.values.mapNotNull { session ->
            val input = session.sumOf { it.reportedInputTokens }
            if (input > 0) session.sumOf { it.reportedCachedTokens }.toDouble() / input else null
        }.maxOrNull(), totals.sumOf { it.reportedInputTokens })
    // Group by stable attribution too: merging a legacy unknown row
    // into an attributed group (or two same-named providers into one)
    // would price tokens under a provider that may not have served
    // them. Same name + same attribution still merges as before.
    val models = rows.groupBy {
        listOf(it.providerName, it.providerId, it.providerKey, it.model)
    }.map { (identity, modelRows) ->
        ModelUsagePojo(identity[0]!!, identity[3]!!, modelRows.sumOf { it.inputTokens },
            modelRows.sumOf { it.outputTokens }, modelRows.sumOf { it.cachedTokens },
            modelRows.sumOf { it.cacheWriteTokens }, modelRows.sumOf { it.requests },
            peakInputTokens = modelRows.sumOf { it.peakInputTokens },
            peakOutputTokens = modelRows.sumOf { it.peakOutputTokens },
            peakCachedTokens = modelRows.sumOf { it.peakCachedTokens },
            peakCacheWriteTokens = modelRows.sumOf { it.peakCacheWriteTokens },
            reportedInputTokens = modelRows.sumOf { it.reportedInputTokens },
            reportedCachedTokens = modelRows.sumOf { it.reportedCachedTokens },
            reportedCacheWriteTokens = modelRows.sumOf { it.reportedCacheWriteTokens },
            longContextInputTokens = modelRows.sumOf { it.longContextInputTokens },
            longContextOutputTokens = modelRows.sumOf { it.longContextOutputTokens },
            longContextCachedTokens = modelRows.sumOf { it.longContextCachedTokens },
            longContextCacheWriteTokens = modelRows.sumOf { it.longContextCacheWriteTokens },
            providerId = identity[1], providerKey = identity[2])
    }.sortedByDescending { it.totalTokens }
    // Per-session remainder, clamped per session so one session whose
    // dated rows exceed its totals (imported/repaired data) cannot
    // cancel another session's genuinely unattributed legacy tokens.
    val legacyUnattributed = if (lifetimeSessions == null) 0L else {
        val datedBySession = rows.groupBy { it.sessionId }
        lifetimeSessions.sumOf { session ->
            val dated = datedBySession[session.id].orEmpty()
            com.androidharness.app.llm.ModelPrices.unattributedRemainderTokens(
                session.totalInputTokens, session.totalOutputTokens,
                dated.sumOf { it.inputTokens }, dated.sumOf { it.outputTokens })
        }
    }
    return StatsSnapshot(bundle, models, legacyUnattributed)
}
