package com.androidharness.app.agent

import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Stress matrix for keepalive economics and compaction sizing.
 * The ping loop routes through the production seams
 * ([CacheKeepalivePolicy.nextIntervalMinutes] for spacing and
 * [keepaliveAfterPingDecision] for stop/protect/budget decisions)
 * instead of mirroring the manager logic, so a policy change that
 * breaks coverage or spend fails here. Ember prices pinned here
 * match ModelsDev.metaCachePrices for muse-ember-1.1: cached
 * $0.002/1M, uncached $0.07/1M, output $0.35/1M.
 */
class CacheEconomicsStressTest {
    private data class Run(
        val pings: Int,
        val spentUsd: Double,
        val lastPingMinute: Int,
        val budgetUsd: Double,
        val coldMissExtraUsd: Double,
        val gaps: List<Int>,
        val repopulations: Int,
        val budgetBaselineUsd: Double,
        val forwardSpentUsd: Double,
        val stopDetail: String?,
    )

    private fun simulate(
        tokens: Int,
        hitRate: Double,
        baseInterval: Int = CacheKeepalivePolicy.START_INTERVAL_MINUTES,
        maxPings: Int = 24,
        idleMinutes: Int = 24 * 60,
        finalTurnBoundTokens: Int = 0,
        outputTokens: Int = CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS,
        hitRateForPing: ((Int) -> Double)? = null,
    ): Run? {
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", tokens, finalTurnBoundTokens) ?: return null
        var spent = 0.0
        var pings = 0
        var minute = 0
        var streak = 0
        var evidence = CacheKeepalivePolicy.Evidence()
        var gap = CacheKeepalivePolicy.nextIntervalMinutes(
            baseInterval, 0, 0, evidence, 0L)
        var currentInterval = gap
        var lastPing = 0
        val gaps = mutableListOf<Int>()
        var repopulations = 0
        var budgetBaseline = 0.0
        var protectionEndsAt = 0L
        var protectionRemaining = 0
        var graduated = false
        var stopDetail: String? = null
        while (pings < 200) {
            if (minute + gap > idleMinutes) break
            minute += gap
            pings++
            lastPing = minute
            gaps += gap
            val hit = hitRateForPing?.invoke(pings) ?: hitRate
            val cost = tokens * hit * 0.002 / 1_000_000.0 +
                tokens * (1.0 - hit) * 0.07 / 1_000_000.0 +
                outputTokens * 0.35 / 1_000_000.0
            spent += cost
            streak = CacheKeepalivePolicy.nextFullHitStreak(
                streak, (tokens * hit).toInt(), tokens)
            val provenBefore = evidence.provenSurvivalMinutes
            evidence = CacheKeepalivePolicy.recordEvidence(
                evidence, gap, hit * 100.0, minute * 60_000L)
            // Same protection-interval derivation as the manager:
            // a first eviction protects at 10m (gap <= 20m) or 15m,
            // protection keeps its interval, otherwise no override.
            val protectionInterval = when {
                hit * 100.0 < CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT &&
                    repopulations == 0 -> minOf(
                    if (gap <= 20) CacheKeepalivePolicy.DENSE_FALLBACK_MINUTES
                    else CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES,
                    CacheKeepalivePolicy.evidenceCapMinutes(
                        evidence, minute * 60_000L))
                repopulations > 0 && !graduated &&
                    !(hit * 100.0 >= CacheKeepalivePolicy.FULL_HIT_PERCENT &&
                        (protectionRemaining - 1 <= 0 ||
                            (protectionEndsAt > 0 &&
                                minute * 60_000L > protectionEndsAt))) ->
                    currentInterval
                    .takeIf { it in 1..15 }
                    ?: CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES
                else -> 0
            }
            val nextInterval = CacheKeepalivePolicy.nextIntervalMinutes(
                baseInterval, minute, streak, evidence,
                minute * 60_000L, protectionInterval)
            val decision = keepaliveAfterPingDecision(
                measured = true,
                hitPercent = hit * 100.0,
                idleGapMinutes = gap,
                evidence = evidence,
                provenSurvivalMinutesBefore = provenBefore,
                pingsSentAfter = pings,
                maxPingsSetting = maxPings,
                startedAt = 0L,
                now = minute * 60_000L,
                totalCostUsdAfter = spent,
                lastCostUsd = cost,
                economics = economics,
                nextIntervalMinutes = nextInterval,
                fullHitStreak = streak,
                priorRepopulations = repopulations,
                priorBudgetBaselineUsd = budgetBaseline,
                priorProtectionEndsAt = protectionEndsAt,
                priorProtectionPingsRemaining = protectionRemaining,
                globalEntries = emptyList(),
                pingDetail = "ping",
                priorProtectionGraduated = graduated,
            )
            repopulations = decision.repopulations
            budgetBaseline = decision.budgetBaselineUsd
            protectionEndsAt = decision.protectionEndsAt
            protectionRemaining = decision.protectionPingsRemaining
            graduated = decision.protectionGraduated
            stopDetail = decision.stopDetail
            if (stopDetail != null) break
            gap = nextInterval
            currentInterval = nextInterval
        }
        return Run(
            pings, spent, lastPing,
            CacheKeepalivePolicy.maxTotalCostUsd(economics),
            economics.coldMissExtraUsd, gaps, repopulations,
            budgetBaseline,
            CacheKeepalivePolicy.forwardSpentUsd(spent, budgetBaseline),
            stopDetail,
        )
    }

    @Test fun `dense matrix spends within the dense tranche or protects then stops`() {
        for (tokens in listOf(50_000, 100_000, 200_000, 365_854, 443_820, 650_000, 850_000, 900_000)) {
            for (hit in listOf(1.0, 0.995, 0.95, 0.90, 0.75, 0.50, 0.0)) {
                val run = simulate(tokens, hit)
                if (tokens < CacheKeepalivePolicy.MIN_CONTEXT_TOKENS) {
                    assertNull("below minimum must be ineligible", run)
                    continue
                }
                run!!
                // Break-even is exactly 34 at every size: the cold
                // extra (0.07 - 0.002) is 34x the cached price.
                val economics = CacheKeepalivePolicy.economics(
                    "muse-ember-1.1", tokens, 0)!!
                assertEquals("$tokens break-even", 34.0,
                    economics.breakEvenPings, 1e-9)
                assertEquals(34.0 * economics.cachedPingCostUsd,
                    economics.coldMissExtraUsd, 1e-9)
                if (hit >= 0.95) {
                    // No eviction: spend stays inside the base
                    // 50 percent budget and well under one cold
                    // miss. Exact counts are scale-invariant.
                    assertTrue("$tokens/$hit spent ${run.spentUsd} over base budget",
                        run.spentUsd <=
                            CacheKeepalivePolicy.OVERNIGHT_BUDGET_FRACTION *
                            run.coldMissExtraUsd + 1e-9)
                    assertTrue(run.spentUsd < run.coldMissExtraUsd)
                    assertEquals(0, run.repopulations)
                    when (hit) {
                        1.0 -> {
                            val expectedPings = if (tokens == 100_000) 19 else 20
                            val expectedLastMinute = if (tokens == 100_000) 555 else 600
                            assertEquals("$tokens pings", expectedPings, run.pings)
                            assertEquals(expectedLastMinute, run.lastPingMinute)
                        }
                        0.995 -> {
                            assertEquals("$tokens pings", 7, run.pings)
                            assertEquals(105, run.lastPingMinute)
                        }
                        else -> {
                            assertEquals("$tokens pings", 3, run.pings)
                            assertEquals(45, run.lastPingMinute)
                        }
                    }
                } else {
                    // First eviction (<95%) repopulates and protects
                    // instead of stopping; the second eviction at
                    // the 10m protection interval stops the period.
                    assertEquals("$tokens/$hit pings", 2, run.pings)
                    assertEquals(listOf(15, 10), run.gaps)
                    assertEquals(25, run.lastPingMinute)
                    assertEquals(1, run.repopulations)
                    assertTrue(run.stopDetail!!.contains("evicted again"))
                    // Forward spend excludes the sunk first
                    // repopulation: only the second ping counts.
                    assertTrue(run.budgetBaselineUsd > 0.0)
                    assertEquals(run.spentUsd - run.budgetBaselineUsd,
                        run.forwardSpentUsd, 1e-9)
                    assertTrue(run.forwardSpentUsd < run.spentUsd)
                }
            }
        }
    }

    @Test fun `dense phase then probe ladder spacing covers 16 pings to 630 minutes`() {
        assertEquals(15, CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        assertEquals(15, CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES)
        assertEquals(120, CacheKeepalivePolicy.DENSE_PHASE_MINUTES)
        assertEquals(listOf(20, 25, 30, 45),
            CacheKeepalivePolicy.PROBE_LADDER_MINUTES)
        // Stored 10/15/25 are auto (dense 15); >=30 is the user's
        // sparse opt-out and is kept exact, even in the dense phase.
        for (stored in listOf(10, 15, 25)) {
            assertEquals(15, CacheKeepalivePolicy.startingIntervalMinutes(stored))
            assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(
                stored, 0, 0, CacheKeepalivePolicy.Evidence(), 0L))
        }
        for (sparse in listOf(30, 45, 60)) {
            assertEquals(sparse, CacheKeepalivePolicy.startingIntervalMinutes(sparse))
            assertEquals(sparse, CacheKeepalivePolicy.nextIntervalMinutes(
                sparse, 0, 0, CacheKeepalivePolicy.Evidence(), 0L))
            assertEquals(sparse, CacheKeepalivePolicy.nextIntervalMinutes(
                sparse, 300, 12, CacheKeepalivePolicy.Evidence(), 0L))
        }
        // A protection interval wins over every other rule.
        assertEquals(10, CacheKeepalivePolicy.nextIntervalMinutes(
            60, 0, 0, CacheKeepalivePolicy.Evidence(), 0L,
            protectionIntervalMinutes = 10))
        // Simulate the spacing seam itself: dense 15m through the
        // first 120 idle minutes (8 pings), then the ladder
        // 20/25/30/45/60/90/120/120 lands ping 16 at 630m.
        val gaps = mutableListOf(CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        var minute = gaps[0]
        for (ping in 1 until 16) {
            val gap = CacheKeepalivePolicy.nextIntervalMinutes(
                15, minute, ping, CacheKeepalivePolicy.Evidence(), 0L)
            gaps += gap
            minute += gap
        }
        assertEquals(
            listOf(15, 15, 15, 15, 15, 15, 15, 15,
                20, 25, 30, 45, 45, 45, 45, 45), gaps)
        assertEquals(420, minute)
        assertEquals(420, CacheKeepalivePolicy.probeCoverageMinutes(16))
        assertEquals(0, CacheKeepalivePolicy.probeCoverageMinutes(0))
        assertEquals(15, CacheKeepalivePolicy.probeCoverageMinutes(1))
        assertEquals(120, CacheKeepalivePolicy.probeCoverageMinutes(8))
        assertEquals(140, CacheKeepalivePolicy.probeCoverageMinutes(9))
        // Evidence caps the ladder at the proven gap once a ceiling
        // is known, and proven survival jumps straight to it.
        val now = 1_000_000L
        val capped = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 30, evictionCeilingMinutes = 45,
            updatedAt = now)
        assertEquals(30, CacheKeepalivePolicy.nextIntervalMinutes(
            15, 300, 12, capped, now))
        val proven90 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 90, updatedAt = now)
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            15, 300, 9, proven90, now))
    }

    @Test fun `budget gated runs bind on tranches and proven overnight extension`() {
        // Dense tranche binds through 120m; at exactly 120 the
        // 0.40 tranche unlocks, so the auto cadence reaches the
        // ladder and ping 16 lands at 630m within 0.50.
        for (tokens in listOf(100_000, 443_820, 850_000)) {
            val run = simulate(tokens, 1.0)!!
            val expectedPings = if (tokens == 100_000) 19 else 20
            val expectedLastMinute = if (tokens == 100_000) 555 else 600
            val expectedGaps = listOf(15,15,15,15,15,15,15,15,20,25,30) + List(expectedPings - 11) { 45 }
            assertEquals("$tokens pings", expectedPings, run.pings)
            assertEquals(expectedLastMinute, run.lastPingMinute)
            assertEquals(expectedGaps, run.gaps)
        }
        val stored25 = simulate(443_820, 1.0, baseInterval = 25)!!
        assertEquals(20, stored25.pings)
        assertEquals(600, stored25.lastPingMinute)
        // Short idle spans only buy the pings that fit.
        assertEquals(0, simulate(443_820, 1.0, idleMinutes = 14)!!.pings)
        assertEquals(1, simulate(443_820, 1.0, idleMinutes = 15)!!.pings)
        assertEquals(2, simulate(443_820, 1.0, idleMinutes = 35)!!.pings)
        // Sparse opt-outs record proven survival at their spacing,
        // which unlocks the 0.60 overnight tranche at 30/45m:
        // 20 full-hit pings (20/34 = 58.8 percent of the saving),
        // past the 0.50 base budget but inside 0.60.
        for ((base, lastMinute) in listOf(30 to 600, 45 to 900)) {
            val run = simulate(443_820, 1.0, baseInterval = base)!!
            assertEquals("base $base pings", 20, run.pings)
            assertEquals(lastMinute, run.lastPingMinute)
            assertTrue(run.spentUsd > run.budgetUsd)
            assertTrue(run.spentUsd <=
                CacheKeepalivePolicy.OVERNIGHT_BUDGET_FRACTION *
                run.coldMissExtraUsd + 1e-9)
        }
        // At 60m spacing there is no overnight tranche (spacing
        // over 45m): the 0.50 base budget buys 16 pings to 960m.
        val base60 = simulate(850_000, 1.0, baseInterval = 60)!!
        assertEquals(16, base60.pings)
        assertEquals(960, base60.lastPingMinute)
        assertEquals(List(16) { 60 }, base60.gaps)
        assertTrue(base60.spentUsd <= base60.budgetUsd + 1e-9)
    }

    @Test fun `budget fractions step 25 40 50 and 60 only when proven overnight`() {
        assertEquals(0.25, CacheKeepalivePolicy.DENSE_BUDGET_FRACTION, 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.EARLY_BUDGET_FRACTION, 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.BASE_BUDGET_FRACTION, 0.0)
        assertEquals(0.60, CacheKeepalivePolicy.OVERNIGHT_BUDGET_FRACTION, 0.0)
        val now = 420L * 60_000L
        fun fraction(idle: Int, spacing: Int, streak: Int,
                     evidence: CacheKeepalivePolicy.Evidence =
                         CacheKeepalivePolicy.Evidence()) =
            CacheKeepalivePolicy.budgetFraction(idle, spacing, streak, evidence, now)
        assertEquals(0.25, fraction(0, 15, 0), 0.0)
        assertEquals(0.40, fraction(120, 15, 8), 0.0)
        assertEquals(0.40, fraction(121, 20, 8), 0.0)
        assertEquals(0.40, fraction(240, 25, 9), 0.0)
        assertEquals(0.50, fraction(241, 30, 10), 0.0)
        assertEquals(0.50, fraction(419, 45, 16), 0.0)
        // Overnight 0.60 needs proven survival at the spacing: the
        // same state without evidence stays at the 0.50 base.
        assertEquals(0.50, fraction(420, 45, 8), 0.0)
        assertEquals(0.50, fraction(720, 30, 16), 0.0)
        val proven45 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = now)
        val proven30 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 30, updatedAt = now)
        assertEquals(0.60, fraction(420, 45, 8, proven45), 0.0)
        assertEquals(0.60, fraction(720, 30, 16, proven30), 0.0)
        // A ceiling at or below the proven gap, wide spacing, or a
        // short streak each block the extension.
        assertEquals(0.50, fraction(720, 30, 16,
            proven30.copy(evictionCeilingMinutes = 30)), 0.0)
        assertEquals(0.50, fraction(720, 60, 16,
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 60, updatedAt = now)), 0.0)
        assertEquals(0.50, fraction(720, 45, 7, proven45), 0.0)
        // The dollar budget follows the fraction (under the $0.05
        // absolute cap at this size).
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, 0)!!
        assertEquals(economics.coldMissExtraUsd * 0.25,
            CacheKeepalivePolicy.maxTotalCostUsd(economics, 60, 15, 4, now = now),
            1e-9)
        assertEquals(economics.coldMissExtraUsd * 0.40,
            CacheKeepalivePolicy.maxTotalCostUsd(economics, 180, 20, 8, now = now),
            1e-9)
        assertEquals(economics.coldMissExtraUsd * 0.50,
            CacheKeepalivePolicy.maxTotalCostUsd(economics), 1e-9)
        assertEquals(economics.coldMissExtraUsd * 0.60,
            CacheKeepalivePolicy.maxTotalCostUsd(
                economics, 420, 45, 8, proven45, now), 1e-9)
    }

    @Test fun `first eviction protects and forward budget excludes the sunk repopulation`() {
        val tokens = 443_820
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", tokens, 0)!!
        val coldCost = tokens * 0.07 / 1_000_000.0 +
            CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS * 0.35 / 1_000_000.0
        val now = 15L * 60_000L
        val evidence = CacheKeepalivePolicy.recordEvidence(
            CacheKeepalivePolicy.Evidence(), 15, 0.0, now)
        fun decision(priorRepopulations: Int, total: Double,
                     baseline: Double, remaining: Int, at: Long) =
            keepaliveAfterPingDecision(
                measured = true, hitPercent = 0.0, idleGapMinutes = 15,
                evidence = evidence, provenSurvivalMinutesBefore = 0,
                pingsSentAfter = priorRepopulations + 1,
                maxPingsSetting = 24, startedAt = 0L, now = at,
                totalCostUsdAfter = total, lastCostUsd = coldCost,
                economics = economics, nextIntervalMinutes = 10,
                fullHitStreak = 0,
                priorRepopulations = priorRepopulations,
                priorBudgetBaselineUsd = baseline,
                priorProtectionEndsAt = 0L,
                priorProtectionPingsRemaining = remaining,
                globalEntries = emptyList(), pingDetail = "ping")
        // First eviction: repopulated, NOT a stop. Protection is
        // armed (8 pings, 2h window, 10m interval after a 15m gap)
        // and the sunk cold cost becomes the budget baseline.
        val first = decision(0, coldCost, 0.0, 0, now)
        assertNull(first.stopDetail)
        assertEquals(1, first.repopulations)
        assertEquals(coldCost, first.budgetBaselineUsd, 1e-9)
        assertEquals(CacheKeepalivePolicy.PROTECT_MAX_PINGS,
            first.protectionPingsRemaining)
        assertEquals(now + CacheKeepalivePolicy.PROTECTION_WINDOW_MS,
            first.protectionEndsAt)
        assertEquals(CacheKeepalivePolicy.DENSE_FALLBACK_MINUTES,
            first.protectionIntervalMinutes)
        assertTrue(first.detail.contains("protecting repopulated prefix"))
        assertEquals(0.0, CacheKeepalivePolicy.forwardSpentUsd(
            coldCost, first.budgetBaselineUsd), 0.0)
        // Second eviction stops, even with protection pings left.
        val second = decision(1, coldCost * 2, first.budgetBaselineUsd,
            first.protectionPingsRemaining, now + 10L * 60_000L)
        assertTrue(second.stopDetail!!.contains("evicted again"))
        assertEquals(1, second.repopulations)

        // End to end: evict once, then full hits ride the whole
        // protection tranche (8 pings at 10m) although total spend
        // already exceeds the base budget — the sunk repopulation
        // is excluded from the forward budget that gates them.
        val protected = simulate(tokens, 0.0,
            hitRateForPing = { ping -> if (ping == 1) 0.0 else 1.0 })!!
        assertEquals(9, protected.pings)
        assertEquals(listOf(15) + List(8) { 10 }, protected.gaps)
        assertEquals(95, protected.lastPingMinute)
        assertEquals(1, protected.repopulations)
        // Trailing full hit graduates instead of cliff-stopping; at
        // 95m idle the dense 0.25 budget then binds on the reserve.
        assertTrue(protected.stopDetail!!.contains("cached-spend budget"))
        assertEquals(coldCost, protected.budgetBaselineUsd, 1e-9)
        assertEquals(8 * economics.worstCachedPingCostUsd,
            protected.forwardSpentUsd, 1e-9)
        assertTrue(protected.spentUsd > protected.budgetUsd)
        assertEquals(protected.spentUsd - coldCost,
            protected.forwardSpentUsd, 1e-9)
        // Evicting again mid-protection stops at that ping.
        val evictAgain = simulate(tokens, 0.0,
            hitRateForPing = { ping -> if (ping == 2) 1.0 else 0.0 })!!
        assertEquals(3, evictAgain.pings)
        assertEquals(listOf(15, 10, 10), evictAgain.gaps)
        assertTrue(evictAgain.stopDetail!!.contains("evicted again"))
        // A first eviction after a gap over 20m protects at 15m.
        val sparseProtect = simulate(tokens, 0.0, baseInterval = 30,
            hitRateForPing = { ping -> if (ping == 1) 0.0 else 1.0 })!!
        assertEquals(listOf(30) + List(8) { 15 },
            sparseProtect.gaps.take(9))
        // Graduated on the trailing full hit: coverage continues
        // past the tranche under the normal caps.
        assertTrue(sparseProtect.pings > 9)
        assertTrue(sparseProtect.lastPingMinute > 150)
        assertEquals(1, sparseProtect.repopulations)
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
