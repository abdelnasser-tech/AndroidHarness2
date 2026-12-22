package com.androidharness.app.router

import org.junit.Assert.*
import org.junit.Test

class NineRouterReleaseTest {
    @Test fun versionsUseNumericOrderingAndStableReleasePrecedence() {
        assertTrue(NineRouterRelease.newer("0.5.112", "0.5.99"))
        assertFalse(NineRouterRelease.newer("0.5.99", "0.5.112"))
        assertFalse(NineRouterRelease.newer("0.5.112", "0.5.112"))
        assertTrue(NineRouterRelease.newer("1.0.0", "1.0.0-rc.2"))
        assertFalse(NineRouterRelease.newer("1.0.0-rc.3", "1.0.0"))
        assertTrue(NineRouterRelease.newer("1.0.0-rc.10", "1.0.0-rc.2"))
    }
    @Test fun releaseMetadataCannotBecomeShellArguments() {
        for (bad in listOf("latest", "1.0.0;touch /tmp/x", "1.0.0\n", "https://other", "1.0.0'", "../payload")) {
            assertThrows(IllegalArgumentException::class.java) { NineRouterRelease.validate(bad) }
        }
    }
    @Test fun updateButtonOnlyAppearsForANewerInstalledRelease() {
        assertTrue(NineRouterState(NineRouterPhase.READY, installedVersion = "0.5.111", latestVersion = "0.5.112").updateAvailable)
        assertFalse(NineRouterState(NineRouterPhase.READY, installedVersion = "0.5.112", latestVersion = "0.5.112").updateAvailable)
        assertFalse(NineRouterState(NineRouterPhase.INSTALL, latestVersion = "0.5.112").updateAvailable)
    }

    @Test fun automaticUpdateDefersWhileARunUsesTheRouter() {
        val policy = NineRouterAutoUpdatePolicy
        assertEquals(NineRouterAutoUpdatePolicy.Decision.UPDATE_NOW,
            policy.decide("0.6.3", "0.6.5", autoUpdate = true, inUse = false, now = 100, lastFailure = 0))
        assertEquals(NineRouterAutoUpdatePolicy.Decision.DEFER_IN_USE,
            policy.decide("0.6.3", "0.6.5", autoUpdate = true, inUse = true, now = 100, lastFailure = 0))
        assertEquals(NineRouterAutoUpdatePolicy.Decision.DISABLED,
            policy.decide("0.6.3", "0.6.5", autoUpdate = false, inUse = false, now = 100, lastFailure = 0))
        assertEquals(NineRouterAutoUpdatePolicy.Decision.UP_TO_DATE,
            policy.decide("0.6.5", "0.6.5", autoUpdate = true, inUse = false, now = 100, lastFailure = 0))
        assertEquals(NineRouterAutoUpdatePolicy.Decision.UP_TO_DATE,
            policy.decide(null, "0.6.5", autoUpdate = true, inUse = false, now = 100, lastFailure = 0))
    }
    @Test fun automaticUpdateBacksOffAfterFailureAndChecksAreThrottled() {
        val policy = NineRouterAutoUpdatePolicy
        val failedAt = 1_000_000L
        assertEquals(NineRouterAutoUpdatePolicy.Decision.BACKOFF,
            policy.decide("0.6.3", "0.6.5", true, inUse = false, now = failedAt + 60_000, lastFailure = failedAt))
        assertEquals(NineRouterAutoUpdatePolicy.Decision.UPDATE_NOW,
            policy.decide("0.6.3", "0.6.5", true, inUse = false,
                now = failedAt + policy.FAILURE_BACKOFF_MS, lastFailure = failedAt))
        assertTrue(policy.checkDue(now = 500, lastCheck = 0, pendingUpdate = false))
        assertFalse(policy.checkDue(now = 500 + policy.CHECK_INTERVAL_MS - 1, lastCheck = 500, pendingUpdate = false))
        assertTrue(policy.checkDue(now = 500 + policy.CHECK_INTERVAL_MS, lastCheck = 500, pendingUpdate = false))
        // A pending update bypasses the check throttle so idle retries promptly.
        assertTrue(policy.checkDue(now = 501, lastCheck = 500, pendingUpdate = true))
    }
}
