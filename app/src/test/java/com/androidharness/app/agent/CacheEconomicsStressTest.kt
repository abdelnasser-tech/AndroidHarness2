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
    )

    private fun simulate(
        tokens: Int,
        hitRate: Double,
        baseInterval: Int = 10,
        maxPings: Int = 24,
        idleMinutes: Int = 24 * 60,
        finalTurnBoundTokens: Int = 0,
        outputTokens: Int = CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS,
    ): Run? {
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", tokens, finalTurnBoundTokens) ?: return null
        val budget = CacheKeepalivePolicy.maxTotalCostUsd(economics)
        var spent = 0.0
        var lastCost = 0.0
        var pings = 0
        var minute = 0
        var streak = 0
        var gap = CacheKeepalivePolicy.startingIntervalMinutes(baseInterval)
        var lastPing = 0
        while (true) {
            val reserve = CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost)
            if (CacheKeepalivePolicy.shouldContinueReason(
                    pings, maxPings, 0L,
                    (minute + gap).toLong() * 60_000L,
                    spent, reserve, budget,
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
            economics.coldMissExtraUsd)
    }

    @Test fun `option C matrix spends within half the saving or stops on eviction`() {
        for (tokens in listOf(50_000, 100_000, 200_000, 365_854, 443_820, 650_000, 850_000, 900_000)) {
            for (hit in listOf(1.0, 0.995, 0.95, 0.90, 0.75, 0.50, 0.0)) {
                val run = simulate(tokens, hit)
                if (tokens < CacheKeepalivePolicy.MIN_CONTEXT_TOKENS) {
                    assertEquals("below minimum must be ineligible", null, run)
                    continue
                }
                run!!
                if (hit >= 0.95) {
                    // Continuing pings stay within the 50 percent
                    // budget (plus the 16-token ping output per
                    // ping, which the input-only reserve does not
                    // price on the first ping).
                    assertTrue("$tokens/$hit spent ${run.spentUsd} > budget ${run.budgetUsd}",
                        run.spentUsd <= run.budgetUsd +
                            run.pings * CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS *
                            0.35 / 1_000_000.0 + 1e-9)
                    assertTrue(run.spentUsd < run.coldMissExtraUsd)
                }
                if (hit < 0.95) assertEquals("$tokens/$hit must stop after eviction proof",
                    1, run.pings)
            }
        }
    }

    @Test fun `option C coverage is 16 pings to 475 minutes at default base`() {
        // Scale-invariant: 50 percent of a 34x saving buys 16
        // full-hit pings at every prefix size once the 16-token
        // output is reserved; 25m then 30m spacing lands the last
        // at 475 idle minutes (7.9h) on the old backoff spacing
        // this simulation mirrors, at half the old budget spend.
        // (The live probe ladder stretches the same 16 pings to
        // 1,570m; pinned in CacheKeepaliveTest.)
        for (tokens in listOf(100_000, 443_820, 850_000)) {
            val run = simulate(tokens, 1.0)!!
            assertEquals("$tokens pings", 16, run.pings)
            assertEquals(475, run.lastPingMinute)
            assertTrue(run.spentUsd <= run.budgetUsd + 1e-9)
        }
        // Short idle spans only buy the pings that fit.
        assertEquals(0, simulate(443_820, 1.0, idleMinutes = 10)!!.pings)
        assertEquals(1, simulate(443_820, 1.0, idleMinutes = 35)!!.pings)
        assertEquals(16, simulate(443_820, 1.0, idleMinutes = 604)!!.pings)
        // A longer configured base is kept, never shortened.
        val base60 = simulate(850_000, 1.0, baseInterval = 60)!!
        assertEquals(60, CacheKeepalivePolicy.backoffCoverageMinutes(60, 1))
        assertTrue(base60.lastPingMinute % 60 == 0)
        assertEquals(475, CacheKeepalivePolicy.backoffCoverageMinutes(10, 16))
    }

    @Test fun `global spend ledger survives record replacement and prunes by window`() {
        val now = 100L * 60L * 60L * 1_000L
        var entries = emptyList<Pair<Long, Double>>()
        // Three chats cycling idle periods inside one 10h window: every
        // ping lands in the ledger even though records get overwritten.
        repeat(3) { entries = appendKeepaliveSpend(entries, now, 0.04) }
        assertEquals(0.12, keepaliveGlobalSpendUsd(entries, now), 1e-9)
        assertTrue(keepaliveGlobalSpendUsd(entries, now) +
            0.04 > CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)
        // Entries older than the rolling 10h global window stop
        // counting, even though one idle period may now run 30h:
        // the global rate is not rationed over the longer wall.
        assertEquals(0.0, keepaliveGlobalSpendUsd(entries, now + 11L * 60L * 60L * 1_000L), 1e-9)
        val later = now + CacheKeepalivePolicy.GLOBAL_SPEND_WINDOW_MS + 1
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
            // Pair integrity wins over the cap by at most the one
            // call message pulled in so the tail never starts with
            // an orphan TOOL result (2,000 tokens in this fixture).
            assertTrue("tail $tail over cap", tail <=
                AutoCompaction.MAX_RETAINED_TAIL_TOKENS + 2_000)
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
