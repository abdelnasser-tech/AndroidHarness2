package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.StatsUsagePojo
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class StatsDataTest {
    @Test fun todayBeginsAtLocalMidnightAndExcludesTheNextDay() {
        val zone = ZoneId.of("Asia/Kolkata")
        val window = StatsRange.DAY.window(Instant.parse("2026-10-10T12:00:00Z").toEpochMilli(), zone)
        assertEquals(Instant.parse("2026-10-09T18:30:00Z").toEpochMilli(), window.since)
        assertEquals(Instant.parse("2026-10-10T18:30:00Z").toEpochMilli(), window.until)
    }

    @Test fun calendarWindowsHandleDstAndAdvanceWhenTheDayChanges() {
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2026-03-08T16:00:00Z").toEpochMilli()
        val day = StatsRange.DAY.window(now, zone)
        assertEquals(23 * 60 * 60 * 1000L, day.until - day.since)
        assertEquals(day.until, StatsRange.DAY.window(day.until, zone).since)
        val week = StatsRange.WEEK.window(now, zone)
        assertEquals(Instant.parse("2026-03-02T05:00:00Z").toEpochMilli(), week.since)
        assertEquals(day.until, week.until)
        val fall = StatsRange.DAY.window(Instant.parse("2026-11-01T16:00:00Z").toEpochMilli(), zone)
        assertEquals(25 * 60 * 60 * 1000L, fall.until - fall.since)
        assertEquals(StatsWindow(0, Long.MAX_VALUE), StatsRange.LIFETIME.window(now, zone))
    }

    @Test fun windowTotalsAndModelRowsShareCountsAcrossSessionsAndModels() {
        val rows = listOf(
            StatsUsagePojo("chat-a", "Provider", "main", 1000, 100, 200, 50, 2),
            StatsUsagePojo("chat-a", "Provider", "subagent", 500, 50, 100, 0, 1),
            StatsUsagePojo("chat-b", "Provider", "main", 500, 100, 400, 0, 1),
        )
        val stats = statsSnapshot(rows)
        assertEquals(2000L, stats.bundle.input)
        assertEquals(250L, stats.bundle.output)
        assertEquals(700L, stats.bundle.cached)
        assertEquals(50L, stats.bundle.cacheWrite)
        assertEquals(1250L, stats.bundle.freshInput)
        assertEquals(4L, stats.bundle.requests)
        assertEquals(2, stats.bundle.sessionCount)
        assertEquals(0.8, stats.bundle.peakHitRate!!, 0.0001)
        assertEquals(stats.bundle.input, stats.byModel.sumOf { it.inputTokens })
        assertEquals(stats.bundle.output, stats.byModel.sumOf { it.outputTokens })
        assertEquals(stats.bundle.cached, stats.byModel.sumOf { it.cachedTokens })
        assertEquals(stats.bundle.requests, stats.byModel.sumOf { it.requests })
        assertEquals(3L, stats.byModel.first().requests)
    }

    @Test fun longContextSubsetSumsAcrossSessionsForTierPricing() {
        val rows = listOf(
            StatsUsagePojo("chat-a", "Meta", "muse-ember-1.0", 300000, 10000, 200000, 0, 1,
                longContextInputTokens = 300000, longContextOutputTokens = 10000,
                longContextCachedTokens = 200000),
            StatsUsagePojo("chat-b", "Meta", "muse-ember-1.0", 100000, 5000, 0, 0, 1),
        )
        val row = statsSnapshot(rows).byModel.single()
        assertEquals(400000L, row.inputTokens)
        assertEquals(300000L, row.longContextInputTokens)
        assertEquals(10000L, row.longContextOutputTokens)
        assertEquals(200000L, row.longContextCachedTokens)
        assertEquals(0L, row.longContextCacheWriteTokens)
    }

    @Test fun lifetimePreservesUndatedTotalsWithoutAddingThemToDateFilteredUsage() {
        val session = SessionEntity("same-chat", "Five-day chat", 1, 100, totalInputTokens = 10000,
            totalOutputTokens = 1000, totalCachedTokens = 4000, totalCacheWriteTokens = 100, requestCount = 50)
        val today = listOf(StatsUsagePojo("same-chat", "P", "model", 100, 10, 20, 0, 1))
        assertEquals(110L, statsSnapshot(today).bundle.let { it.input + it.output })
        val lifetime = statsSnapshot(today, listOf(session))
        assertEquals(11000L, lifetime.bundle.let { it.input + it.output })
        assertEquals(50L, lifetime.bundle.requests)
        assertEquals(4000L, lifetime.bundle.cached)
        assertEquals(110L, lifetime.byModel.single().totalTokens)
    }

    @Test fun lifetimeLegacyTokensAreUnattributedNotCurrentModel() {
        // Session totals with no dated rows are a legacy share with
        // no recorded model/provider; dated rows reduce it per
        // session, and another session whose rows exceed its totals
        // cannot cancel it.
        val legacy = SessionEntity("legacy", "Old chat", 1, 100,
            totalInputTokens = 10000, totalOutputTokens = 1000, requestCount = 50)
        val mixed = SessionEntity("mixed", "Mixed chat", 1, 100,
            totalInputTokens = 5000, totalOutputTokens = 500, requestCount = 10)
        val overRowed = SessionEntity("over", "Imported chat", 1, 100,
            totalInputTokens = 100, totalOutputTokens = 10, requestCount = 1)
        val rows = listOf(
            StatsUsagePojo("mixed", "P", "model", 4000, 500, 0, 0, 8),
            StatsUsagePojo("over", "P", "model", 9000, 900, 0, 0, 9),
        )
        val lifetime = statsSnapshot(rows, listOf(legacy, mixed, overRowed))
        assertEquals(11000L + 1000L, lifetime.legacyUnattributedTokens)
        // Legacy tokens never enter the by-model breakdown, so no
        // cost subtotal can price them under a borrowed model.
        assertEquals(13000L, lifetime.byModel.sumOf { it.inputTokens })
        // Date-filtered ranges count dated rows only: no legacy share.
        assertEquals(0L, statsSnapshot(rows).legacyUnattributedTokens)
        // Fully row-backed lifetime totals have no legacy share.
        val backed = SessionEntity("backed", "New chat", 1, 100,
            totalInputTokens = 4000, totalOutputTokens = 500, requestCount = 8)
        assertEquals(0L, statsSnapshot(
            listOf(StatsUsagePojo("backed", "P", "model", 4000, 500, 0, 0, 8)),
            listOf(backed)).legacyUnattributedTokens)
    }

    @Test fun emptyWindowHasNoRequestsSessionsOrCacheScore() {
        assertEquals(StatsSnapshot(), statsSnapshot(emptyList()))
    }

    @Test fun globalAndPeakCacheAggregatesExcludeUnreportedRows() {
        // chat-a: 1000 reported input, 900 cached, plus 9000 unreported
        // input whose stored split is unknown (bogus 9000 cached here).
        // chat-b: only unreported rows. Totals keep every row; cache
        // aggregates and both hit rates must ignore the unreported part,
        // matching the 4.1-85 session rule.
        val rows = listOf(
            StatsUsagePojo("chat-a", "P", "main", 10000, 100, 9900, 0, 2,
                reportedInputTokens = 1000, reportedCachedTokens = 900,
                reportedCacheWriteTokens = 50),
            StatsUsagePojo("chat-b", "P", "main", 5000, 50, 0, 0, 1,
                reportedInputTokens = 0, reportedCachedTokens = 0,
                reportedCacheWriteTokens = 0),
        )
        val stats = statsSnapshot(rows)
        assertEquals(15000L, stats.bundle.input)
        assertEquals(150L, stats.bundle.output)
        assertEquals(3L, stats.bundle.requests)
        assertEquals(1000L, stats.bundle.reportedInput)
        assertEquals(900L, stats.bundle.cached)
        assertEquals(50L, stats.bundle.cacheWrite)
        assertEquals(50L, stats.bundle.freshInput)
        assertEquals(0.9, stats.bundle.hitRate!!, 0.0001)
        assertEquals(0.9, stats.bundle.peakHitRate!!, 0.0001)
        val model = stats.byModel.single()
        assertEquals(15000L, model.inputTokens)
        assertEquals(1000L, model.reportedInputTokens)
        assertEquals(900L, model.reportedCachedTokens)
        assertEquals(50L, model.reportedCacheWriteTokens)
    }

    @Test fun noReportedRowsMeansUnknownHitRateNotZero() {
        val rows = listOf(StatsUsagePojo("chat", "P", "main", 5000, 50, 0, 0, 1,
            reportedInputTokens = 0, reportedCachedTokens = 0, reportedCacheWriteTokens = 0))
        val stats = statsSnapshot(rows)
        assertEquals(5000L, stats.bundle.input)
        assertNull(stats.bundle.hitRate)
        assertNull(stats.bundle.peakHitRate)
        assertEquals(0L, stats.bundle.cached)
        assertEquals(0L, stats.bundle.freshInput)
    }
}
