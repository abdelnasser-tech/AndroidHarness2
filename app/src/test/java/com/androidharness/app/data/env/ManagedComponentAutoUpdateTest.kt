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

    private fun due(
        installed: Boolean = true,
        autoUpdateEnabled: Boolean = true,
        busy: Boolean = false,
        runsActive: Boolean = false,
        lastAttemptMs: Long = 0,
    ): Boolean = ManagedComponentAutoUpdate.due(
        installed = installed,
        autoUpdateEnabled = autoUpdateEnabled,
        busy = busy,
        runsActive = runsActive,
        lastAttemptMs = lastAttemptMs,
        nowMs = now,
    )
}
