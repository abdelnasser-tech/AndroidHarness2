package com.androidharness.app.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestInputGuardTest {
    @Test fun screenshotStaleRecapAfterFreezeReportIsSentBack() {
        assertTrue(LatestInputGuard.isStaleRecap(
            "Phones starting to freeze again",
            "All set on this thread. Completed items already verified. " +
                "The freeze cause was saved, the shared-storage blindspot was saved, " +
                "ADDRESS_ALL_INPUTS skill installed, blindspot-checklist installed, " +
                "and no Operit data changed."))
    }

    @Test fun substantiveFreezeFinalPasses() {
        assertFalse(LatestInputGuard.isStaleRecap(
            "Phones starting to freeze again",
            "Checking now: I will run env_status and read_logcat for ANR and OOM signals, " +
                "then check CPU, memory, thermal, and wake locks before naming a cause."))
    }

    @Test fun statusAndContinueMayRecap() {
        val recap = "All set. Completed items already verified and installed."
        assertFalse(LatestInputGuard.isStaleRecap("status?", recap))
        assertFalse(LatestInputGuard.isStaleRecap("continue", recap))
    }

    @Test fun envelopeCarriesNewestVerbatimAndDemotesCompleted() {
        val envelope = LatestInputGuard.envelope("Phones starting to freeze again", "turn-1")
        assertTrue(envelope.contains("Phones starting to freeze again"))
        assertTrue(envelope.contains("background reference only"))
        assertTrue(envelope.contains("intent=problem"))
    }

    @Test fun freezeEnvelopeRoutesMemoryFirstPlaybookAndActionLadder() {
        val env = LatestInputGuard.envelope("Phone froze and rebooted again, fix it", "t1")
        assertTrue(env.contains("Incident memory first"))
        assertTrue(env.contains("mistake log"))
        assertTrue(env.contains("module.prop"))
        assertTrue(env.contains("same-boot"))
        assertTrue(env.contains("Action ladder"))
        assertTrue(env.contains("/data/local/tmp"))
    }
}
