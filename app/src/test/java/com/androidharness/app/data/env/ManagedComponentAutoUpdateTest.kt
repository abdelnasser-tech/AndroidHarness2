package com.androidharness.app.data.env

import com.androidharness.app.data.AppSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedComponentAutoUpdateTest {
    private val now = 100L * 60 * 60 * 1000

    @Test
    fun `auto-update toggles default on`() {
        assertTrue(AppSettings().codeGraphAutoUpdate)
        assertTrue(AppSettings().jadxAutoUpdate)
    }

    @Test
    fun `due only for an installed component with the toggle on`() {
        assertTrue(due())
        // Never a first install.
        assertFalse(due(installed = false))
        assertFalse(due(autoUpdateEnabled = false))
    }

    @Test
    fun `never while busy or a run is active`() {
        assertFalse(due(busy = true))
        assertFalse(due(runsActive = true))
        assertFalse(ManagedComponentAutoUpdate.allowed(
            installed = true, autoUpdateEnabled = true, busy = false, runsActive = true))
        assertTrue(ManagedComponentAutoUpdate.allowed(
            installed = true, autoUpdateEnabled = true, busy = false, runsActive = false))
    }

    @Test
    fun `attempts are throttled to the interval`() {
        assertFalse(due(lastAttemptMs = now - ManagedComponentAutoUpdate.INTERVAL_MS + 1))
        assertTrue(due(lastAttemptMs = now - ManagedComponentAutoUpdate.INTERVAL_MS))
        assertTrue(due(lastAttemptMs = 0))
    }

    @Test
    fun `converge needs a stale install and respects busy runs and throttle`() {
        fun converge(
            stale: Boolean = true, busy: Boolean = false,
            runsActive: Boolean = false, lastAttemptMs: Long = 0,
        ) = ManagedComponentAutoUpdate.convergeDue(
            staleInstallPresent = stale, busy = busy, runsActive = runsActive,
            lastAttemptMs = lastAttemptMs, nowMs = now,
        )
        assertTrue(converge())
        // No orphaned prior install: never a first install, a deleted
        // runtime stays deleted.
        assertFalse(converge(stale = false))
        assertFalse(converge(busy = true))
        assertFalse(converge(runsActive = true))
        assertFalse(converge(lastAttemptMs = now - ManagedComponentAutoUpdate.INTERVAL_MS + 1))
        assertTrue(converge(lastAttemptMs = now - ManagedComponentAutoUpdate.INTERVAL_MS))
    }

    @Test
    fun `large downloads defer on a metered network`() {
        assertFalse(due(meteredNetwork = true))
        assertFalse(ManagedComponentAutoUpdate.allowed(
            installed = true, autoUpdateEnabled = true, busy = false,
            runsActive = false, meteredNetwork = true))
        assertFalse(ManagedComponentAutoUpdate.convergeDue(
            staleInstallPresent = true, busy = false, runsActive = false,
            lastAttemptMs = 0, nowMs = now, meteredNetwork = true))
        // Unmetered keeps the old behavior exactly.
        assertTrue(due(meteredNetwork = false))
    }

    private fun due(
        installed: Boolean = true,
        autoUpdateEnabled: Boolean = true,
        busy: Boolean = false,
        runsActive: Boolean = false,
        lastAttemptMs: Long = 0,
        meteredNetwork: Boolean = false,
    ): Boolean = ManagedComponentAutoUpdate.due(
        installed = installed,
        autoUpdateEnabled = autoUpdateEnabled,
        busy = busy,
        runsActive = runsActive,
        lastAttemptMs = lastAttemptMs,
        nowMs = now,
        meteredNetwork = meteredNetwork,
    )
}
