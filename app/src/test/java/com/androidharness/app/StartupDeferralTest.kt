package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 4.1-168 cold-start deferral pins: the foreground burst is
 * staggered after the first frame, nothing is dropped, and the
 * synchronous main-thread catalog load cannot creep back.
 */
class StartupDeferralTest {
    @Test
    fun scheduleIsStaggeredInFiringOrder() {
        val schedule = StartupDeferral.foregroundSchedule
        assertEquals(
            listOf(
                "recovery", "mcp-warm", "nine-router-check",
                "app-update", "managed-check", "plugin-check",
            ),
            schedule.map { it.first },
        )
        val delays = schedule.map { it.second }
        assertEquals(delays.sorted(), delays)
        // Recovery and MCP stay prompt; update checks move well past
        // the old 2s app-update point.
        assertTrue(StartupDeferral.RECOVERY_DELAY_MS <= 1_000L)
        assertTrue(StartupDeferral.MCP_WARM_DELAY_MS <= 2_000L)
        assertTrue(StartupDeferral.APP_UPDATE_DELAY_MS > 2_000L)
        assertTrue(StartupDeferral.PLUGIN_CHECK_DELAY_MS >= 10_000L)
    }

    @Test
    fun startupPathsUseDeferralAndAsyncCatalog() {
        fun source(path: String) = File("src/main/java/com/androidharness/app/$path").readText()
        val init = source("InitCollectors.kt")
        assertTrue(init.contains("ModelsDev.loadAsync(appContext)"))
        assertFalse(init.contains("ModelsDev.load(appContext)"))

        val foreground = source("ForegroundTriggers.kt")
        for (literal in listOf(
            "StartupDeferral.RECOVERY_DELAY_MS",
            "cacheKeepalive.recoverOnForeground()",
            "dailyBackup.migrateOnForeground()",
            "nineRouter.onForeground()",
            "managedComponentUpdates()",
            "pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS)",
        )) {
            assertTrue(literal, foreground.contains(literal))
        }

        val main = source("MainActivity.kt")
        assertTrue(main.contains("StartupDeferral.MCP_WARM_DELAY_MS"))
        assertTrue(main.contains("container.mcp.reconnectBackground(workspace)"))
        assertTrue(main.contains("container.updates.checkOnForeground()"))
        assertTrue(main.contains("container.shizuku.refreshAsync()"))
        assertFalse(main.contains("container.shizuku.refresh()"))

        val modelsDev = source("llm/ModelsDev.kt")
        assertTrue(modelsDev.contains("fun loadAsync(context: Context)"))
        assertTrue(modelsDev.contains("CacheStateStore.install(context)"))
        assertTrue(modelsDev.contains("withContext(Dispatchers.IO)"))
    }
}
