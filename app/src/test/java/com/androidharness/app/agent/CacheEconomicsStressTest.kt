package com.androidharness.app.agent

import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Stress matrix for keepalive economics and compaction sizing.
 * Mirrors the manager loop (reserve pricing, backoff, eviction stop,
 * duration/ping/budget caps) over prefix sizes, hit rates, and idle
 * spans, and fuzzes retained-tail selection. Ember prices pinned
 * here match ModelsDev.metaCachePrices for muse-ember-1.1.
 */
class CacheEconomicsStressTest {
    private data class Run(
        val pings: Int,
        val spentUsd: Double,
        val lastPingMinute: Int,
        val budgetUsd: Double,
        val coldMissExtraUsd: Double,
        val hardCapUsd: Double,
    )

    private fun simulate(
        tokens: Int,
        hitRate: Double,
        baseInterval: Int = 10,
        maxPings: Int = 24,
        idleMinutes: Int = 24 * 60,
        maxOutputTokens: Int = 32_768,
        outputTokens: Int = 2,
    ): Run? {
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", tokens, maxOutputTokens) ?: return null
        val budget = CacheKeepalivePolicy.maxTotalCostUsd(economics)
        var spent = 0.0
        var lastCost = 0.0
        var pings = 0
        var minute = 0
        var streak = 0
        var gap = CacheKeepalivePolicy.intervalMinutes(baseInterval)
        var lastPing = 0
        while (true) {
            val reserve = CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost)
            if (CacheKeepalivePolicy.shouldContinueReason(
                    pings, maxPings, 0L,
                    (minute + gap).toLong() * 60_000L,
                    spent, reserve, budget,
                    worstCaseNextPingCostUsd = economics.coldPingCostUsd,
                    hardCapUsd = CacheKeepalivePolicy.hardCapUsd(economics),
                ) != null) break
            if (minute + gap > idleMinutes) break
            minute += gap
            pings++
            lastPing = minute
            val cost = tokens * hitRate * 0.002 / 1_000_000.0 +
                tokens * (1.0 - hitRate) * 0.07 / 1_000_000.0 +
                outputTokens * 0.35 / 1_000_000.0
            spent += cost
            lastCost = cost
            streak = CacheKeepalivePolicy.nextFullHitStreak(
                streak, (tokens * hitRate).toInt(), tokens)
            if (hitRate * 100.0 < CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT) break
            gap = CacheKeepalivePolicy.backoffIntervalMinutes(baseInterval, streak)
        }
        return Run(pings, spent, lastPing, budget,
            economics.coldMissExtraUsd, CacheKeepalivePolicy.hardCapUsd(economics))
    }

    @Test fun `keepalive never outspends the saving it protects across the matrix`() {
        for (tokens in listOf(50_000, 100_000, 200_000, 365_854, 443_820, 650_000, 850_000, 900_000)) {
            for (hit in listOf(1.0, 0.995, 0.95, 0.90, 0.75, 0.50, 0.0)) {
                val run = simulate(tokens, hit)
                if (tokens < CacheKeepalivePolicy.MIN_CONTEXT_TOKENS) {
                    assertEquals("below minimum must be ineligible", null, run)
                    continue
                }
                run!!
                // Absolute bound: cold-miss extra plus one worst
                // cached ping (exactly one cold ping).
                assertTrue("$tokens/$hit spent ${run.spentUsd} > hard ${run.hardCapUsd}",
                    run.spentUsd <= run.hardCapUsd + 1e-9)
                if (hit >= 0.50) {
                    // Any ping that at least half-hit repopulated or kept
                    // the prefix; total spend stays within the budget and
                    // therefore under the cold-miss saving.
                    assertTrue("$tokens/$hit spent ${run.spentUsd} > budget ${run.budgetUsd}",
                        run.spentUsd <= run.budgetUsd + 1e-9)
                    assertTrue(run.spentUsd < run.coldMissExtraUsd)
                }
                if (hit < 0.90) assertEquals("$tokens/$hit must stop after eviction proof",
                    1, run.pings)
            }
        }
    }

    @Test fun `worst case bound permits one guaranteed ping per idle period`() {
        // Strict bound arithmetic: a cold ping costs exactly
        // coldMissExtra + worstCachedPing, so spent + cold fits the
        // bound only at spent = 0. One ping per idle period is the
        // guarantee; coverage beyond that was bought by risking
        // budget + cold (1.59x the saving at 400k after 19 hits).
        for (tokens in listOf(100_000, 443_820, 850_000)) {
            val run = simulate(tokens, 1.0)!!
            assertEquals(1, run.pings)
            assertEquals(10, run.lastPingMinute)
            assertTrue(run.spentUsd <= run.hardCapUsd + 1e-9)
            assertTrue(run.spentUsd < run.coldMissExtraUsd)
        }
        // Idle span does not buy more pings under the bound.
        assertEquals(1, simulate(443_820, 1.0, idleMinutes = 10)!!.pings)
        assertEquals(1, simulate(443_820, 1.0, idleMinutes = 604)!!.pings)
        assertEquals(1, simulate(443_820, 1.0, idleMinutes = 24 * 60)!!.pings)
        // A larger base interval lands the one ping later.
        val base60 = simulate(850_000, 1.0, baseInterval = 60)!!
        assertEquals(1, base60.pings)
        assertEquals(60, base60.lastPingMinute)
        // Backoff coverage arithmetic itself is unchanged; it now
        // describes spacing the bound no longer lets spend reach.
        assertEquals(640, CacheKeepalivePolicy.backoffCoverageMinutes(10, 24))
    }

    @Test fun `global spend ledger survives record replacement and prunes by window`() {
        val now = 100L * 60L * 60L * 1_000L
        var entries = emptyList<Pair<Long, Double>>()
        // Three chats cycling idle periods inside one 12h window: every
        // ping lands in the ledger even though records get overwritten.
        repeat(3) { entries = appendKeepaliveSpend(entries, now, 0.04) }
        assertEquals(0.12, keepaliveGlobalSpendUsd(entries, now), 1e-9)
        assertTrue(keepaliveGlobalSpendUsd(entries, now) +
            0.04 > CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)
        // Entries older than the window stop counting.
        val later = now + CacheKeepalivePolicy.MAX_DURATION_MS + 1
        assertEquals(0.0, keepaliveGlobalSpendUsd(entries, later), 1e-9)
        entries = appendKeepaliveSpend(entries, later, 0.01)
        assertEquals(0.01, keepaliveGlobalSpendUsd(entries, later), 1e-9)
    }

    @Test fun `retained tail fuzz keeps pair integrity and budget`() {
        val random = Random(7)
        val roles = listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.TOOL, Role.SYSTEM)
        repeat(20_000) {
            val n = random.nextInt(2, 61)
            val messageRoles = List(n) { roles[random.nextInt(roles.size)] }
            val tokens = List(n) {
                listOf(10, 100, 1_000, 5_000, 20_000, 100_000, 400_000)[random.nextInt(7)]
            }
            val budget = listOf(0, 1_000, 32_000, 64_000)[random.nextInt(4)]
            val count = AutoCompaction.retainedCount(tokens, messageRoles, budget)
            assertTrue(count in 0..n)
            if (count in 1 until n) {
                // Tail never starts with an orphan tool result when a
                // valid boundary exists.
                assertTrue("tail starts with TOOL: n=$n count=$count roles=$messageRoles",
                    messageRoles[n - count] != Role.TOOL)
            }
            if (count == 0) {
                // Only when every boundary would orphan a tool result or
                // leave nothing to summarize: the whole history folds.
                assertTrue(messageRoles.drop(1).all { it == Role.TOOL } ||
                    messageRoles.all { it == Role.TOOL })
            }
            val tailTokens = tokens.takeLast(count).sum()
            if (count > 1 && tailTokens > budget) {
                // Over budget only for pair integrity: dropping the first
                // retained message would orphan its tool results.
                assertTrue(messageRoles[n - count + 1] == Role.TOOL)
            }
        }
    }

    @Test fun `post fold request stays under cap across overhead and summary sizes`() {
        for (overhead in listOf(0, 20_000, 50_000, 100_000, 150_000)) {
            for (summary in listOf(4_500, 16_384)) {
                val tail = AutoCompaction.retainedBudgetTokens(750_000, overhead, summary)
                assertTrue(tail <= AutoCompaction.MAX_RETAINED_TAIL_TOKENS)
                if (overhead + summary <= AutoCompaction.POST_COMPACTION_TARGET_CAP_TOKENS) {
                    assertTrue("overhead=$overhead summary=$summary tail=$tail",
                        overhead + summary + tail <=
                            AutoCompaction.POST_COMPACTION_TARGET_CAP_TOKENS)
                } else {
                    // Overhead alone busts the cap; tail correctly zero.
                    assertEquals(0, tail)
                }
                val deepened = AutoCompaction.retainedBudgetTokens(
                    750_000, overhead, summary, deepen = true)
                assertEquals(tail / 2, deepened)
            }
        }
    }

    @Test fun `repeated folds shrink and the folded prefix is byte stable`() {
        // Simulate growth between folds at a 750K trigger: each fold
        // keeps at most the tail cap, so post-fold size is bounded no
        // matter how many folds came before.
        var historyTokens = List(400) { 2_000 }
        var historyRoles = List(400) { if (it % 3 == 2) Role.TOOL else Role.ASSISTANT }
        repeat(5) {
            val budget = AutoCompaction.retainedBudgetTokens(750_000, 25_000, 4_500)
            val count = AutoCompaction.retainedCount(historyTokens, historyRoles, budget)
            val tail = historyTokens.takeLast(count).sum()
            assertTrue("tail $tail over cap", tail <= AutoCompaction.MAX_RETAINED_TAIL_TOKENS)
            // Summary message bytes are a pure function of the summary:
            // identical across reconstructions, so the folded prefix
            // does not churn between requests.
            val first = ContextHygiene.summaryMessage("fold summary")
            val second = ContextHygiene.summaryMessage("fold summary")
            assertEquals(first.text, second.text)
            assertEquals(first.role, second.role)
            // Grow back toward the trigger for the next fold.
            historyTokens = listOf(4_500) + historyTokens.takeLast(count) +
                List(300) { 2_000 }
            historyRoles = listOf(Role.SYSTEM) + historyRoles.takeLast(count) +
                List(300) { if (it % 3 == 2) Role.TOOL else Role.ASSISTANT }
        }
        // One huge last message is kept verbatim (pair integrity and
        // last-message rule win over budget); the caller acceptance
        // check, not truncation, handles it.
        assertEquals(1, AutoCompaction.retainedCount(
            listOf(100, 900_000), listOf(Role.USER, Role.USER), 64_000))
        assertEquals(2, AutoCompaction.retainedCount(
            listOf(100, 100, 900_000),
            listOf(Role.USER, Role.ASSISTANT, Role.TOOL), 64_000))
    }
}
