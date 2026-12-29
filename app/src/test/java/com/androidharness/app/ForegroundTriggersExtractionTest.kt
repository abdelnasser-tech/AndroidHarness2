package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the AppContainer audit slice: the foreground/resume
 * trigger lives in ForegroundTriggers.kt as an AppContainer extension,
 * the container only delegates, and the behavior-bearing lines
 * (throttle CAS, due policy, failure notification) moved verbatim —
 * no update-policy change may ride along with the extraction.
 */
class ForegroundTriggersExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAndKeepsCallSites() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("fun onForeground() = handleForeground()"))
        // Delegate definition only; the activity-resume call site
        // moved to AppStartup with the onCreate extraction.
        assertEquals(1, Regex("onForeground\\(\\)").findAll(app).count())
        assertEquals(1, Regex("container\\.onForeground\\(\\)")
            .findAll(source("AppStartup.kt")).count())
        assertFalse(app.contains("foregroundDue"))
        assertFalse(app.contains("FOREGROUND_INTERVAL_MS"))
    }

    @Test
    fun movedTriggerIsVerbatim() {
        val moved = source("ForegroundTriggers.kt")
        for (literal in listOf(
            "internal fun AppContainer.handleForeground()",
            "runCatching { nineRouter.onForeground() }",
            "runCatching { cacheKeepalive.recoverOnForeground() }",
            "runCatching { dailyBackup.migrateOnForeground() }",
            "managedComponentUpdates()",
            "if (!policy.foregroundDue(lastCheck, now)) return@launch",
            "if (!lastForegroundPluginCheck.compareAndSet(lastCheck, now)) return@launch",
            "pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS)",
            "PluginAutoUpdateWorker.notifyFailure(appContext, it)",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }
}
