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
 * copies: changing Option C keepalive, the economics fold, the
 * bounded-choice card, or the action ladder must update this file and
 * the doc in the same commit. Device-only halves (provider eviction,
 * update cache hit, rendered card) stay manual in the doc; CI-green
 * here is not device-verified.
 */
class ProofSuiteTest {

    /** G3: Option C keepalive — 25m first ping, 30m after a full hit,
     * 16-token ping output, 50% budget, 95% eviction stop, 30h cap. */
    @Test fun keepaliveOptionCProofPins() {
        assertEquals(25, CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        assertEquals(30, CacheKeepalivePolicy.BACKOFF_CAP_MINUTES)
        assertEquals(25, CacheKeepalivePolicy.backoffIntervalMinutes(25, 0))
        assertEquals(30, CacheKeepalivePolicy.backoffIntervalMinutes(25, 1))
        // A longer configured base is the user's choice: never shortened.
        assertEquals(45, CacheKeepalivePolicy.backoffIntervalMinutes(45, 1))
        assertEquals(16, CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS)
        assertEquals(95.0, CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT, 0.0)
        assertEquals(30L * 60L * 60L * 1_000L, CacheKeepalivePolicy.MAX_DURATION_MS)
        // 50% of the cold-miss extra buys 16 full-hit pings at any
        // prefix size; the last lands at 475 idle minutes (7.9h).
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 400_000)!!
        assertEquals(economics.coldMissExtraUsd * 0.50,
            CacheKeepalivePolicy.maxTotalCostUsd(economics), 1e-9)
        assertEquals(475, CacheKeepalivePolicy.backoffCoverageMinutes(25, 16))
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
