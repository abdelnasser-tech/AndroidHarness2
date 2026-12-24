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
        // Message count alone never triggers below 90 percent of the
        // ratio threshold: 25 messages well before the limit would fold
        // the chat and destroy the prompt cache for almost no saving.
        assertTrue(!AutoCompaction.shouldCompact(base, 100_000, threshold, 25))
        assertTrue(!AutoCompaction.shouldCompact(base, 375_000, threshold, 25))
        assertTrue(AutoCompaction.shouldCompact(base, 675_000, threshold, 25))
        assertTrue(!AutoCompaction.shouldCompact(base.copy(byMessageCount = false), 100_000, threshold, 100))
        assertTrue(!AutoCompaction.shouldCompact(base.copy(enabled = false), 900_000, threshold, 100))
        // Disabled wins even over overflow force-compaction.
        assertTrue(!AutoCompaction.shouldCompact(base.copy(enabled = false), 900_000, threshold, 100, force = true))
        assertTrue(AutoCompaction.shouldCompact(base, 100_000, threshold, 0, force = true))
        assertEquals(0.95f, SummarySettings(tokenThreshold = 2f).validated().tokenThreshold)
        assertEquals(100, SummarySettings(messageCountThreshold = 500).validated().messageCountThreshold)
    }

    @Test fun decideUsesRatioOnly() {
        val d = AutoCompaction.decide(SummarySettings(tokenThreshold = 0.5f), 499_999, 1_000_000, 32_768, 0, false, scale = { it })
        assertEquals(500_000, d.threshold)
        assertTrue(!d.needsCompaction)
        val d2 = AutoCompaction.decide(SummarySettings(tokenThreshold = 0.5f), 500_000, 1_000_000, 32_768, 0, false, scale = { it })
        assertTrue(d2.needsCompaction)
    }

    @Test fun `message count at six percent of a large window does not compact`() {
        // The reported failure: 56.7K of 1M tokens, ratio 0.75, message
        // count trigger on at 25, compacting three times in one turn.
        val settings = SummarySettings(enabled = true, tokenThreshold = 0.75f,
            byMessageCount = true, messageCountThreshold = 25)
        val threshold = AutoCompaction.threshold(0.75f, 1_000_000, 32_768)
        assertEquals(750_000, threshold)
        assertFalse(AutoCompaction.shouldCompact(settings, 56_700, threshold, 25))
        assertFalse(AutoCompaction.shouldCompact(settings, 56_700, threshold, 100))
        // The reported early compaction: 411K of 1M, ratio 0.75,
        // count on at 25. The old half floor (375K) fired here; the
        // 90 percent floor (675K) must not.
        assertFalse(AutoCompaction.shouldCompact(settings, 411_000, threshold, 25))
        assertFalse(AutoCompaction.shouldCompact(settings, 674_999, threshold, 25))
        // Near the ratio limit the count trigger applies again.
        assertTrue(AutoCompaction.shouldCompact(settings, 675_000, threshold, 25))
        assertTrue(AutoCompaction.shouldCompact(settings, 680_000, threshold, 25))
    }

    @Test fun `retained budget accounts for fixed overhead and summary`() {
        // Small window: half the trigger minus system, tools and the
        // summary allowance, below the cap and unchanged.
        assertEquals(48_000 - 20_000 - 4_500,
            AutoCompaction.retainedBudgetTokens(96_000, 20_000, 4_500))
        assertEquals(50_000 - 20_000 - 4_500,
            AutoCompaction.retainedBudgetTokens(100_000, 20_000, 4_500))
        // Overhead larger than the target leaves no tail budget.
        assertEquals(0, AutoCompaction.retainedBudgetTokens(100_000, 60_000, 4_500))
    }

    @Test fun `retained tail is capped so the post fold prefix is not paid cold at window scale`() {
        // Device case: fold at a 750K trigger retained toward half
        // the trigger (297 messages, ~353K prefix, 3.76% first
        // post-fold cache hit, 340,279 uncached). The tail budget
        // must cap far below half the trigger.
        assertEquals(AutoCompaction.MAX_RETAINED_TAIL_TOKENS,
            AutoCompaction.retainedBudgetTokens(750_000, 20_000, 4_500))
        // Same at the 675K ratio trigger: the 64K tail cap binds
        // before the 160K post-compaction target cap (160K - 24.5K
        // overhead and summary would leave a 135.5K tail).
        assertEquals(AutoCompaction.MAX_RETAINED_TAIL_TOKENS,
            AutoCompaction.retainedBudgetTokens(675_000, 20_000, 4_500))
        assertTrue(AutoCompaction.MAX_RETAINED_TAIL_TOKENS < 750_000 / 4)
        // With large fixed overhead the 160K post-compaction target
        // cap binds first, below the tail cap: the whole folded
        // request, not just the tail, stays bounded.
        assertEquals(160_000 - 120_000 - 4_500,
            AutoCompaction.retainedBudgetTokens(750_000, 120_000, 4_500))
        // A repeat or overflow cut retains half the cap.
        assertEquals(AutoCompaction.MAX_RETAINED_TAIL_TOKENS / 2,
            AutoCompaction.retainedBudgetTokens(750_000, 20_000, 4_500, deepen = true))
        // The cap binds however large the window grows.
        assertEquals(AutoCompaction.MAX_RETAINED_TAIL_TOKENS,
            AutoCompaction.retainedBudgetTokens(2_000_000, 0, 0))
    }

    @Test fun `retained tail fills by tokens and never starts with a tool result`() {
        val roles = listOf(
            com.androidharness.app.core.Role.USER,
            com.androidharness.app.core.Role.ASSISTANT,
            com.androidharness.app.core.Role.TOOL,
            com.androidharness.app.core.Role.USER,
            com.androidharness.app.core.Role.ASSISTANT,
        )
        // Budget fits the last two short messages plus the tool result,
        // but the boundary then moves back to include its call.
        assertEquals(4, AutoCompaction.retainedCount(
            listOf(50_000, 100, 100, 100, 100), roles, 300))
        // Many short messages are kept when the budget allows, not capped
        // at a fixed count.
        assertEquals(19, AutoCompaction.retainedCount(
            List(20) { 100 }, List(20) { com.androidharness.app.core.Role.USER }, 10_000))
        // One huge last message is always kept.
        assertEquals(1, AutoCompaction.retainedCount(
            listOf(100, 500_000), roles.take(2), 1_000))
    }

    @Test fun `retained tail never splits a tool call from its results`() {
        val user = com.androidharness.app.core.Role.USER
        val assistant = com.androidharness.app.core.Role.ASSISTANT
        val tool = com.androidharness.app.core.Role.TOOL
        // Budget fits only the last result; the boundary moves back
        // over both results to include their call, over budget.
        assertEquals(3, AutoCompaction.retainedCount(
            listOf(50_000, 5_000, 100, 100),
            listOf(user, assistant, tool, tool), 150))
        // A huge tool result keeps its call too, however far over
        // the budget the pair lands.
        assertEquals(2, AutoCompaction.retainedCount(
            listOf(50_000, 100, 500_000),
            listOf(user, assistant, tool), 1_000))
        // Many short messages fill the token cap, not a count cap:
        // 297 messages at ~1,200 tokens retained ~353K before; at
        // the 64K cap only the newest ~53 stay verbatim.
        val count = AutoCompaction.retainedCount(
            List(297) { 1_200 }, List(297) { user },
            AutoCompaction.MAX_RETAINED_TAIL_TOKENS)
        assertEquals(53, count)
        assertTrue(count * 1_200 <= AutoCompaction.MAX_RETAINED_TAIL_TOKENS)
    }

    @Test fun `hysteresis holds off a second compaction unless overflow or ceiling`() {
        assertTrue(AutoCompaction.suppressedByHysteresis(1, false, 800_000, 950_000))
        assertTrue(AutoCompaction.suppressedByHysteresis(3, false, 800_000, 950_000))
        assertFalse(AutoCompaction.suppressedByHysteresis(4, false, 800_000, 950_000))
        // Provider overflow always compacts, and so does reaching the
        // hard ceiling; both then take the deeper cut.
        assertFalse(AutoCompaction.suppressedByHysteresis(1, true, 800_000, 950_000))
        assertFalse(AutoCompaction.suppressedByHysteresis(1, false, 950_000, 950_000))
        assertFalse(AutoCompaction.suppressedByHysteresis(Int.MAX_VALUE / 2, false, 800_000, 950_000))
        // One automatic compaction per turn: round five of the same
        // turn is still suppressed after a fold this run, unless the
        // provider overflowed or the hard ceiling is reached.
        assertTrue(AutoCompaction.suppressedByHysteresis(5, false, 380_000, 950_000, compactionsThisRun = 1))
        assertTrue(AutoCompaction.suppressedByHysteresis(20, false, 380_000, 950_000, compactionsThisRun = 1))
        assertFalse(AutoCompaction.suppressedByHysteresis(5, true, 380_000, 950_000, compactionsThisRun = 1))
        assertFalse(AutoCompaction.suppressedByHysteresis(5, false, 950_000, 950_000, compactionsThisRun = 1))
    }

    @Test fun `count triggered fold retains against the firing estimate not the ratio threshold`() {
        // Device case: count trigger fired at 411K against a 750K ratio
        // threshold, retained toward half of 750K, landed near 380K,
        // and folded again four rounds later. The retain basis must be
        // the firing estimate so the post target is near 205K.
        val settings = SummarySettings(enabled = true, tokenThreshold = 0.75f,
            byMessageCount = true, messageCountThreshold = 25)
        val d = AutoCompaction.decide(settings, 411_000, 1_000_000, 32_768, 25, false, scale = { it })
        assertEquals(750_000, d.threshold)
        assertEquals(411_000, d.retainBasisTokens)
        // Half the firing estimate minus overhead would be 181K;
        // the retained-tail cap binds first.
        assertEquals(AutoCompaction.MAX_RETAINED_TAIL_TOKENS,
            AutoCompaction.retainedBudgetTokens(d.retainBasisTokens, 20_000, 4_500))
        // A ratio triggered fold keeps the threshold as its basis.
        val d2 = AutoCompaction.decide(settings, 800_000, 1_000_000, 32_768, 0, false, scale = { it })
        assertTrue(d2.needsCompaction)
        assertEquals(750_000, d2.retainBasisTokens)
    }

    @Test fun `hygiene defers only when compaction is likely to fold`() {
        val settings = SummarySettings(enabled = true, tokenThreshold = 0.75f)
        fun likely(chars: Int, enabled: Boolean = true, force: Boolean = false) =
            AutoCompaction.likelyBeforeHygiene(
                settings.copy(enabled = enabled),
                listOf(com.androidharness.app.core.ChatMessage(
                    com.androidharness.app.core.Role.USER, "x".repeat(chars))),
                systemChars = 40_000, contextLimit = 1_000_000,
                outputTokens = 32_768, force = force, scale = { it },
                charsPerToken = 3.0, anchor = null, anchorKey = "k")
        // Small history: hygiene batch may run at the turn boundary.
        assertFalse(likely(10_000))
        // Near the 750k trigger: defer hygiene so the warm summary
        // replays the exact prior prefix instead of a rewritten one.
        assertTrue(likely(2_100_000))
        // Summary off never defers; overflow force always does.
        assertFalse(likely(2_100_000, enabled = false))
        assertTrue(likely(10_000, force = true))
    }

    @Test fun `economics defers fold only on flat cheap-cache large windows`() {
        val ember11 = AutoCompaction.CacheEconomics(0.07, 0.002, longContextPremium = false)
        val settings = SummarySettings(tokenThreshold = 0.75f)
        // 1M window: 0.75 ratio (786,432) defers to 0.90 (943,718).
        assertEquals(943_718, AutoCompaction.economicsThreshold(
            settings, 1_048_576, 32_768, ember11))
        // Output headroom binds when the reply budget is large.
        assertEquals(1_048_576 - 131_072, AutoCompaction.economicsThreshold(
            settings, 1_048_576, 131_072, ember11))
        // Premium tier (ember-1.0 shape) never defers.
        assertEquals(786_432, AutoCompaction.economicsThreshold(
            settings, 1_048_576, 32_768,
            AutoCompaction.CacheEconomics(0.30, 0.012, longContextPremium = true)))
        // Expensive cache read (spark shape, 12 percent) never defers.
        assertEquals(150_000, AutoCompaction.economicsThreshold(
            settings, 200_000, 32_768,
            AutoCompaction.CacheEconomics(1.25, 0.15, longContextPremium = false)))
        // Explicit earlier user ratio is never raised.
        assertEquals(524_288, AutoCompaction.economicsThreshold(
            SummarySettings(tokenThreshold = 0.5f), 1_048_576, 32_768, ember11))
        // No economics (off-origin/unpriced) keeps the ratio trigger.
        assertEquals(786_432, AutoCompaction.economicsThreshold(
            settings, 1_048_576, 32_768, null))
        // decide() carries the deferred trigger; count floor follows it.
        val d = AutoCompaction.decide(settings, 800_000, 1_048_576, 32_768,
            0, false, { it }, ember11)
        assertEquals(943_718, d.threshold)
        assertFalse(d.needsCompaction)
        // Meta price table: ember-1.1 flat, ember-1.0 premium, off-origin null.
        assertEquals(false, AutoCompaction.cacheEconomics(
            "https://api.meta.ai/v1", "muse-ember-1.1", 1_048_576)?.longContextPremium)
        assertEquals(true, AutoCompaction.cacheEconomics(
            "https://api.meta.ai/v1", "muse-ember-1.0", 1_048_576)?.longContextPremium)
        assertEquals(null, AutoCompaction.cacheEconomics(
            "https://example.com/v1", "muse-ember-1.1", 1_048_576))
    }

    @Test fun `truncate at or after the boundary keeps the summary`() {
        assertTrue(AutoCompaction.keepSummaryOnTruncate(1_000, 1_000))
        assertTrue(AutoCompaction.keepSummaryOnTruncate(1_000, 2_000))
        assertFalse(AutoCompaction.keepSummaryOnTruncate(1_000, 999))
        assertFalse(AutoCompaction.keepSummaryOnTruncate(0, 2_000))
    }

    @Test fun `huge context warns on absolute size not fraction`() {
        // Device: 586,182 tokens cold after restart, 56% of 1M window.
        assertTrue(AutoCompaction.isHugeContext(586_182))
        assertTrue(AutoCompaction.isHugeContext(400_000))
        assertFalse(AutoCompaction.isHugeContext(399_999))
        val ember11 = AutoCompaction.CacheEconomics(0.07, 0.002, false)
        // 586,182 * $0.07/1M = $0.0410 cold re-bill.
        assertEquals(0.04103274,
            AutoCompaction.coldMissCostUsd(586_182, ember11)!!, 1e-9)
        assertEquals(null, AutoCompaction.coldMissCostUsd(586_182, null))
        // Warm deferral unchanged: warning never lowers the trigger.
        val d = AutoCompaction.decide(SummarySettings(), 586_182, 1_048_576,
            32_768, 0, false, { it }, ember11)
        assertFalse(d.needsCompaction)
    }
}
