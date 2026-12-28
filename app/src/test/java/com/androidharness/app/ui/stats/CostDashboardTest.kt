package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.UsageEventEntity
import org.junit.Assert.*
import org.junit.Test

class CostDashboardTest {
    private fun row(
        input: Long, cached: Long, reported: Boolean = true, writes: Long = 0,
        model: String = "muse-ember-1.1", output: Long = 0, cacheClass: String? = "main",
    ) = UsageEventEntity(sessionId = "s", providerName = "p", model = model,
        inputTokens = input, outputTokens = output, cachedTokens = cached,
        cacheWriteTokens = writes, createdAt = 1, turnId = "t", cacheReported = reported,
        cacheClass = cacheClass)

    @Test fun `baseline week aggregates to 36 point 4 weighted with ember input cost`() {
        // User baseline Dec 13 to 19, 2026: 32.6M input, 36.4% cached.
        // Input cost excludes output: 20.7336M x $0.07 + 11.8664M x $0.002.
        val dash = costDashboardSummary(listOf(row(32_600_000, 11_866_400, output = 53_700)))
        assertEquals(36.4, dash.hitRatePercent!!, 0.0001)
        assertEquals(1.4750848, dash.knownInputCost, 0.0000001)
        assertEquals(0.8069152, dash.knownSavings, 0.0000001)
        assertTrue(dash.costComplete)
        assertEquals(0, dash.unknownRequests)
        assertFalse(dash.partial)
    }

    @Test fun `hit rate weights tokens never averages percentages`() {
        // A 390k request at 2.52% plus a 2k request at 100% is not 51% money.
        val dash = costDashboardSummary(listOf(row(390_684, 9_844), row(2_000, 2_000)))
        assertEquals(11_844.0 * 100.0 / 392_684.0, dash.hitRatePercent!!, 0.0001)
        assertTrue(dash.hitRatePercent!! < 4.0)
    }

    @Test fun `unknown rows excluded from denominator counted and partial over ten percent`() {
        val dash = costDashboardSummary(listOf(
            row(100_000, 90_000),
            row(900_000, 0, reported = false),
            row(100, 101), // invalid counts are unknown, not a fake full hit
        ))
        assertEquals(90.0, dash.hitRatePercent!!, 0.0001)
        assertEquals(2, dash.unknownRequests)
        assertEquals(900_100L, dash.unknownInput)
        assertTrue(dash.partial)
        assertEquals(1, dash.validRequests)
    }

    @Test fun `unknown model shows tokens with no guessed estimate`() {
        val dash = costDashboardSummary(listOf(
            row(1_000_000, 500_000),
            row(2_000_000, 1_000_000, model = "totally-unknown-model-xyz"),
        ))
        assertEquals(1, dash.unknownPriceRows)
        assertEquals(2_000_000L, dash.unknownPriceInput)
        assertEquals(1, dash.unknownCostRows)
        assertFalse(dash.costComplete)
        // Known subtotal is the Ember row only: 500k x $0.07 + 500k x $0.002 per 1M.
        assertEquals(0.036, dash.knownInputCost, 0.0000001)
        assertEquals(50.0, dash.hitRatePercent!!, 0.0001)
    }

    @Test fun `writes with unknown write price make cost unknown not zero`() {
        // Meta lists no cache-write price, so this total must stay unknown.
        val dash = costDashboardSummary(listOf(row(1_000_000, 200_000, writes = 500_000)))
        assertEquals(1, dash.unknownCostRows)
        assertEquals(0.0, dash.knownInputCost, 0.0)
        assertFalse(dash.costComplete)
        // Savings on cached reads are still known exactly.
        assertEquals(200_000 * (0.07 - 0.002) / 1_000_000.0, dash.knownSavings, 0.0000001)
        assertEquals(300_000L, dash.uncached)
    }

    @Test fun `savings multiple uses paired rows only`() {
        val dash = costDashboardSummary(listOf(
            row(1_000_000, 900_000), // cost 0.1M*.07+0.9M*.002=0.0088, savings 0.9M*.068=0.0612
            row(1_000_000, 900_000, model = "totally-unknown-model-xyz"),
        ))
        assertEquals(0.0088, dash.knownInputCost, 0.0000001)
        assertEquals(0.0612, dash.knownSavings, 0.0000001)
        assertEquals((0.0088 + 0.0612) / 0.0088, dash.noCacheMultiple!!, 0.0001)
    }

    @Test fun `keepalive usage is visible separately`() {
        val dash = costDashboardSummary(listOf(
            row(850_000, 838_000),
            row(850_000, 845_000, cacheClass = "keepalive"),
        ))
        assertEquals(1, dash.keepaliveRequests)
        assertEquals(850_000L, dash.keepaliveInput)
        assertEquals(845_000L, dash.keepaliveCached)
        assertEquals(99.4117647, dash.keepaliveHitRatePercent!!, 0.0001)
        assertTrue(dash.keepaliveKnownInputCost > 0.0)
    }

    @Test fun `empty and all unknown have no hit rate`() {
        assertNull(costDashboardSummary(emptyList()).hitRatePercent)
        val dash = costDashboardSummary(listOf(row(1000, 0, reported = false)))
        assertNull(dash.hitRatePercent)
        assertEquals(1, dash.unknownRequests)
        assertTrue(dash.partial)
    }

    @Test fun `unreported rows count as unknown cost and savings`() {
        // The known subtotal excludes the unreported row, so it must
        // not read complete: footer counts such a row unpriced.
        val dash = costDashboardSummary(listOf(
            row(100_000, 90_000),
            row(900_000, 0, reported = false),
            row(850_000, 0, reported = false, cacheClass = "keepalive"),
        ))
        assertEquals(2, dash.unknownRequests)
        assertEquals(2, dash.unknownCostRows)
        assertEquals(2, dash.unknownSavingsRows)
        assertFalse(dash.costComplete)
        // Keepalive hit-rate counters stay valid-rows-only.
        assertEquals(0, dash.keepaliveRequests)
    }
    @Test fun `compaction spend and hit split out of dashboard totals`() {
        val dash = costDashboardSummary(listOf(
            row(1_000_000, 900_000, cacheClass = "main"),
            row(1_000_000, 0, cacheClass = "compaction"),
            row(100_000, 50_000, cacheClass = "compaction"),
        ))
        assertEquals(2, dash.compactionRequests)
        assertEquals(1_100_000L, dash.compactionInput)
        assertEquals(50_000L, dash.compactionCached)
        assertEquals(50_000.0 * 100.0 / 1_100_000.0,
            dash.compactionHitRatePercent!!, 0.0001)
        // Ember: 1M cold at $0.07 + 50k uncached $0.07 + 50k read
        // $0.002, per 1M.
        assertEquals(0.07 + 0.0035 + 0.0001,
            dash.compactionKnownInputCost, 0.0000001)
        assertEquals(0, dash.compactionUnknownCostRows)
        // Totals still include compaction; the split is additive.
        assertTrue(dash.knownInputCost > dash.compactionKnownInputCost)
    }
}
