package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CI half of the device proof suite (scripts/device-proof-suite.md).
 *
 * These pins exist so the Gemini proof checks G1/G3/G4/G5 fail in CI
 * when a constant or classifier drifts, instead of being rediscovered
 * on the phone at real cache cost. They assert production values, not
 * copies: changing dense/ladder keepalive, the economics fold, the
 * bounded-choice card, or the action ladder must update this file and
 * the doc in the same commit. Device-only halves (provider eviction,
 * update cache hit, rendered card) stay manual in the doc; CI-green
 * here is not device-verified.
 */
class ProofSuiteTest {

    /** G3: dense/ladder keepalive — 15m first ping, dense 15m
     * through 120 idle minutes, then ladder 20/25/30/45/60/90/120
     * (16 pings to 630m spacing), 16-token ping output, budget
     * fractions 0.25/0.40/0.50 rising to 0.60 only on proven
     * overnight spacing, break-even exactly 34, first eviction
     * below 95% repopulates and protects (not a stop), second
     * eviction stops, forward budget excludes the sunk
     * repopulation, 30h cap. */
    @Test fun keepaliveDenseLadderProofPins() {
        assertEquals(15, CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        assertEquals(15, CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES)
        assertEquals(120, CacheKeepalivePolicy.DENSE_PHASE_MINUTES)
        assertEquals(10, CacheKeepalivePolicy.DENSE_FALLBACK_MINUTES)
        assertEquals(listOf(20, 25, 30, 45, 60, 90, 120),
            CacheKeepalivePolicy.PROBE_LADDER_MINUTES)
        assertEquals(120, CacheKeepalivePolicy.PROBE_CAP_MINUTES)
        // Stored 10/15/25 are auto (dense); >=30 sparse is kept exact.
        for (stored in listOf(10, 15, 25)) {
            assertEquals(15, CacheKeepalivePolicy.startingIntervalMinutes(stored))
        }
        for (sparse in listOf(30, 45, 60)) {
            assertEquals(sparse, CacheKeepalivePolicy.startingIntervalMinutes(sparse))
            assertEquals(sparse, CacheKeepalivePolicy.nextIntervalMinutes(
                sparse, 0, 0, CacheKeepalivePolicy.Evidence(), 0L))
        }
        assertEquals(16, CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS)
        assertEquals(95.0, CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT, 0.0)
        assertEquals(30L * 60L * 60L * 1_000L, CacheKeepalivePolicy.MAX_DURATION_MS)
        assertEquals(8, CacheKeepalivePolicy.PROTECT_MAX_PINGS)
        assertEquals(1, CacheKeepalivePolicy.MAX_REPOPULATIONS_PER_IDLE)
        assertEquals(2L * 60L * 60L * 1_000L,
            CacheKeepalivePolicy.PROTECTION_WINDOW_MS)
        // Spacing simulated through the seam: 8 dense pings to
        // 120m, then the ladder lands ping 16 at 630m.
        val gaps = mutableListOf(CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        var minute = gaps[0]
        for (ping in 1 until 16) {
            val gap = CacheKeepalivePolicy.nextIntervalMinutes(
                15, minute, ping, CacheKeepalivePolicy.Evidence(), 0L)
            gaps += gap
            minute += gap
        }
        assertEquals(listOf(15, 15, 15, 15, 15, 15, 15, 15,
            20, 25, 30, 45, 60, 90, 120, 120), gaps)
        assertEquals(630, minute)
        assertEquals(630, CacheKeepalivePolicy.probeCoverageMinutes(16))
        // Break-even exactly 34 (cold extra is 34x the cached
        // price) at any prefix size; base budget is half the
        // cold-miss extra.
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, 0)!!
        assertEquals(34.0, economics.breakEvenPings, 1e-9)
        assertEquals(economics.coldMissExtraUsd * 0.50,
            CacheKeepalivePolicy.maxTotalCostUsd(economics), 1e-9)
        // Budget fractions step by idle phase; 0.60 overnight only
        // with proven survival at the spacing.
        val now = 420L * 60_000L
        assertEquals(0.25, CacheKeepalivePolicy.budgetFraction(
            119, 15, 8, CacheKeepalivePolicy.Evidence(), now), 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.budgetFraction(
            120, 15, 8, CacheKeepalivePolicy.Evidence(), now), 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.budgetFraction(
            121, 20, 8, CacheKeepalivePolicy.Evidence(), now), 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.budgetFraction(
            240, 25, 9, CacheKeepalivePolicy.Evidence(), now), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            241, 30, 10, CacheKeepalivePolicy.Evidence(), now), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            420, 45, 8, CacheKeepalivePolicy.Evidence(), now), 0.0)
        val proven45 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = now)
        assertEquals(0.60, CacheKeepalivePolicy.budgetFraction(
            420, 45, 8, proven45, now), 0.0)
        assertEquals(economics.coldMissExtraUsd * 0.60,
            CacheKeepalivePolicy.maxTotalCostUsd(
                economics, 420, 45, 8, proven45, now), 1e-9)
        // First eviction below 95% repopulates and protects; it is
        // not a stop, and its sunk cost leaves the forward budget.
        // A second eviction stops.
        val coldCost = 400_000 * 0.07 / 1_000_000.0 +
            CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS * 0.35 / 1_000_000.0
        val evictNow = 15L * 60_000L
        val evidence = CacheKeepalivePolicy.recordEvidence(
            CacheKeepalivePolicy.Evidence(), 15, 0.0, evictNow)
        fun evictionDecision(priorRepopulations: Int, total: Double,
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
        val first = evictionDecision(0, coldCost, 0.0, 0, evictNow)
        assertNull(first.stopDetail)
        assertEquals(1, first.repopulations)
        assertEquals(coldCost, first.budgetBaselineUsd, 1e-9)
        assertEquals(8, first.protectionPingsRemaining)
        assertEquals(10, first.protectionIntervalMinutes)
        assertTrue(first.detail.contains("protecting repopulated prefix"))
        assertEquals(0.0, CacheKeepalivePolicy.forwardSpentUsd(
            coldCost, first.budgetBaselineUsd), 0.0)
        val second = evictionDecision(1, coldCost * 2,
            first.budgetBaselineUsd, first.protectionPingsRemaining,
            evictNow + 10L * 60_000L)
        assertTrue(second.stopDetail!!.contains("evicted again"))
        assertEquals(coldCost, CacheKeepalivePolicy.forwardSpentUsd(
            coldCost * 2, first.budgetBaselineUsd), 1e-9)
    }

    /** G4: compaction fold defers to ~943,718 on a 1M Ember window. */
    @Test fun compactionThresholdProofPin() {
        val ember11 = AutoCompaction.CacheEconomics(0.07, 0.002, longContextPremium = false)
        assertEquals(943_718, AutoCompaction.economicsThreshold(
            SummarySettings(tokenThreshold = 0.75f), 1_048_576, 32_768, ember11))
        // Off-economics shapes keep the plain ratio trigger.
        assertEquals(786_432, AutoCompaction.economicsThreshold(
            SummarySettings(tokenThreshold = 0.75f), 1_048_576, 32_768, null))
    }

    /** G5: a genuine bounded choice cards; a worldbook report-dump
     * does not, and a second consecutive dump gets the hard stop. */
    @Test fun boundedChoiceAndReportDumpProofPins() {
        val parsed = BoundedChoiceGuard.parse(
            "Which scratch file name should I use?\n" +
                "1. **a.txt (Recommended)** - Short and first.\n" +
                "2. **b.txt** - The other one.\n" +
                "Reply with a number.")
        assertNotNull(parsed)
        assertEquals(2, parsed!!.options.size)
        assertTrue(parsed.options[0].recommended)

        val dumpOptions = listOf(
            AskUserOption("Search optimization",
                "no new online search was needed. This was direct on-device " +
                    "package verification, with package paths treated as " +
                    "authoritative. The broader website searches were already " +
                    "done in prior turns."),
            AskUserOption("Ask-user checkpoint",
                "this edit was already approved by your option 1 selection. " +
                    "No further settings change was made beyond re-suspending " +
                    "the already locked packages."),
        )
        assertNotNull(askUserReportDumpRejection(
            "**Worldbook items in this turn**", dumpOptions, priorRejections = 0))
        val hardStop = askUserReportDumpRejection(
            "**Worldbook entries in this turn, each addressed**", dumpOptions,
            priorRejections = 1)
        assertNotNull(hardStop)
        assertTrue(hardStop!!.contains("Do not call ask_user again this turn"))
        // A corrected genuine concise question still cards.
        assertNull(askUserReportDumpRejection(
            "Which scratch file name should I use?",
            listOf(AskUserOption("a.txt"), AskUserOption("b.txt")),
            priorRejections = 1))
    }

    /** G1: reversible scratch work is pre-authorized by a fix request;
     * approval-required actions never classify as reversible. */
    @Test fun actionLadderProofPins() {
        assertTrue(ActionLadderGuard.userAuthorizedFixOrDiagnosis(
            "Fix this: create a scratch file proof-ladder.txt, verify it, delete it"))
        assertEquals(ActionLadderGuard.MitigationClass.REVERSIBLE_SCOPED,
            ActionLadderGuard.classify("deploy the reversible mitigation and re-run the probe"))
        assertEquals(ActionLadderGuard.MitigationClass.APPROVAL_REQUIRED,
            ActionLadderGuard.classify("reboot the phone"))
        assertEquals(ActionLadderGuard.MitigationClass.APPROVAL_REQUIRED,
            ActionLadderGuard.classify("delete the workspace"))
    }
}
