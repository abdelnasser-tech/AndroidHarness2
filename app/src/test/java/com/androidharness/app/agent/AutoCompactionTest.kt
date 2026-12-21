package com.androidharness.app.agent

import org.junit.Assert.*
import org.junit.Test

class AutoCompactionTest {
    @Test fun `legacy token amounts still parse for ratio conversion`() {
        mapOf("250K" to 250_000, "1M" to 1_000_000, "258000" to 258_000).forEach { (input, expected) ->
            assertEquals(input, expected, AutoCompaction.parse(input))
        }
        listOf("", "0", "-350K", "1K", "auto", "350KK").forEach {
            assertNull(it, AutoCompaction.parse(it))
        }
    }

    @Test fun `ratio parsing accepts fraction percent and legacy tokens`() {
        assertEquals(0.75f, AutoCompaction.parseRatio("0.75", 1_000_000))
        assertEquals(0.75f, AutoCompaction.parseRatio("75%", 1_000_000))
        assertEquals(0.75f, AutoCompaction.parseRatio("75", 1_000_000))
        assertEquals(0.35f, AutoCompaction.parseRatio("350K", 1_000_000))
        assertEquals(0.95f, AutoCompaction.parseRatio("2M", 1_000_000))
        assertEquals(0.1f, AutoCompaction.parseRatio("10K", 1_000_000))
        listOf("", "0", "0.05", "96%", "abc", "auto").forEach {
            assertNull(it, AutoCompaction.parseRatio(it, 1_000_000))
        }
    }

    @Test fun `legacy absolute migrates to ratio`() {
        assertEquals(0.35f, AutoCompaction.ratioFromTokens(350_000, 1_000_000))
        assertNull(AutoCompaction.ratioFromTokens(0, 1_000_000))
        assertEquals(0.95f, AutoCompaction.ratioFromTokens(1_000_000, 1_000_000))
    }

    @Test fun `saved ratio and legacy absolute migrate to the smaller trigger`() {
        // Both present: min(saved, absolute / context), either way round.
        assertEquals(0.35f, AutoCompaction.effectiveRatio(0.75f, 350_000, 1_000_000))
        assertEquals(0.5f, AutoCompaction.effectiveRatio(0.5f, 900_000, 1_000_000))
        // Only one present.
        assertEquals(0.6f, AutoCompaction.effectiveRatio(0.6f, null, 1_000_000))
        assertEquals(0.6f, AutoCompaction.effectiveRatio(0.6f, 0, 1_000_000))
        assertEquals(0.35f, AutoCompaction.effectiveRatio(null, 350_000, 1_000_000))
        assertNull(AutoCompaction.effectiveRatio(null, null, 1_000_000))
        assertNull(AutoCompaction.effectiveRatio(null, 0, 1_000_000))
        // Clamp and non-finite saved values.
        assertEquals(0.95f, AutoCompaction.effectiveRatio(2f, null, 1_000_000))
        assertEquals(0.1f, AutoCompaction.effectiveRatio(null, 10_000, 1_000_000))
        assertEquals(0.35f, AutoCompaction.effectiveRatio(Float.NaN, 350_000, 1_000_000))
    }

    @Test fun `ratio threshold leaves reply headroom`() {
        assertEquals(750_000, AutoCompaction.threshold(0.75f, 1_000_000, 32_768))
        assertEquals(950_000, AutoCompaction.threshold(0.95f, 1_000_000, 32_768))
        assertEquals(32_000, AutoCompaction.threshold(0.95f, 64_000, 32_768))
        assertEquals(100_000, AutoCompaction.threshold(0.1f, 1_000_000, 32_768))
    }

    @Test fun summaryTriggerTokenMessageDisabled() {
        val base = SummarySettings(enabled = true, tokenThreshold = 0.75f, byMessageCount = true, messageCountThreshold = 25)
        val threshold = AutoCompaction.threshold(0.75f, 1_000_000, 32_768)
        assertTrue(AutoCompaction.shouldCompact(base, 750_000, threshold, 3))
        assertTrue(!AutoCompaction.shouldCompact(base, 100_000, threshold, 24))
        assertTrue(AutoCompaction.shouldCompact(base, 100_000, threshold, 25))
        assertTrue(!AutoCompaction.shouldCompact(base.copy(byMessageCount = false), 100_000, threshold, 100))
        assertTrue(!AutoCompaction.shouldCompact(base.copy(enabled = false), 900_000, threshold, 100))
        // Disabled wins even over overflow force-compaction.
        assertTrue(!AutoCompaction.shouldCompact(base.copy(enabled = false), 900_000, threshold, 100, force = true))
        assertTrue(AutoCompaction.shouldCompact(base, 100_000, threshold, 0, force = true))
        assertEquals(0.95f, SummarySettings(tokenThreshold = 2f).validated().tokenThreshold)
        assertEquals(100, SummarySettings(messageCountThreshold = 500).validated().messageCountThreshold)
    }

    @Test fun decideUsesRatioOnly() {
        val d = AutoCompaction.decide(SummarySettings(tokenThreshold = 0.5f), 499_999, 1_000_000, 32_768, 0, false) { it }
        assertEquals(500_000, d.threshold)
        assertTrue(!d.needsCompaction)
        val d2 = AutoCompaction.decide(SummarySettings(tokenThreshold = 0.5f), 500_000, 1_000_000, 32_768, 0, false) { it }
        assertTrue(d2.needsCompaction)
    }
}
