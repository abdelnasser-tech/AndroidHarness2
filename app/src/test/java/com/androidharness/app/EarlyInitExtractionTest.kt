package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the debug-capture / plugin-auto-update god-object
 * slice: both early init clusters live in their own files as
 * AppContainer extensions, the container keeps the same init
 * positions and only delegates, and the behavior-bearing literals
 * and launch order moved verbatim — no init-order, prompt, tool,
 * schema, settings, or cache-prefix change may ride along with the
 * extraction.
 */
class EarlyInitExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameInitPositions() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("init { startDebugCaptureCollectors() }"))
        assertTrue(app.contains("init { startPluginAutoUpdateCheck() }"))
        // Delegate only; the clusters themselves left the container.
        assertEquals(1, Regex("startDebugCaptureCollectors\\(\\)").findAll(app).count())
        assertEquals(1, Regex("startPluginAutoUpdateCheck\\(\\)").findAll(app).count())
        assertFalse(app.contains("provider-debug-traces.enc"))
        assertFalse(app.contains("debugConsoleEnabled"))
        assertFalse(app.contains("debug log persist failed"))
        // The no-arg startup check moved to PluginAutoUpdateInit; the
        // foreground check with its interval moved to ForegroundTriggers.
        assertFalse(app.contains("pluginManager.autoUpdate()"))
        assertFalse(app.contains("pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS)"))
        assertTrue(source("ForegroundTriggers.kt")
            .contains("pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS)"))
        // Debug delegate stays after settings/debugLog, before
        // pluginManager; plugin delegate stays after
        // managedComponentUpdates, before runtimePolicy.
        val debugDelegate = app.indexOf("init { startDebugCaptureCollectors() }")
        assertTrue(debugDelegate > app.indexOf("val settings = SettingsRepository(appContext)"))
        assertTrue(debugDelegate < app.indexOf("val pluginManager ="))
        val pluginDelegate = app.indexOf("init { startPluginAutoUpdateCheck() }")
        assertTrue(pluginDelegate > app.indexOf("internal fun managedComponentUpdates()"))
        assertTrue(pluginDelegate < app.indexOf("internal val runtimePolicy"))
    }

    @Test
    fun debugCaptureCollectorsAreVerbatimAndInOrder() {
        val moved = source("DebugCaptureCollectors.kt")
        assertTrue(moved.contains("internal fun AppContainer.startDebugCaptureCollectors() {"))
        // Both collectors moved; none dropped or duplicated.
        assertEquals(2, Regex("ioScope\\.launch").findAll(moved).count())
        val order = listOf(
            "val debugCapture = com.androidharness.app.llm.debug.DebugCapture",
            "java.io.File(appContext.filesDir, \"provider-debug-traces.enc\").delete()",
            "settings.settings.collect { value ->",
            "debugCapture.enabled = value.debugConsoleEnabled",
            "debugCapture.captureBodies = value.debugConsoleBodies",
            "debugPersist = value.debugConsolePersist && value.debugConsoleEnabled",
            "debugCapture.store.traces.collect { traces ->",
            "if (!debugPersist) return@collect",
            "kotlinx.coroutines.delay(800)",
            "debugLog.save(traces)",
            "debugLog.prune()",
            "\"debug log persist failed\"",
        )
        val positions = order.map { moved.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }

    @Test
    fun pluginAutoUpdateCheckIsVerbatimAndInOrder() {
        val moved = source("PluginAutoUpdateInit.kt")
        assertTrue(moved.contains("internal fun AppContainer.startPluginAutoUpdateCheck() {"))
        assertEquals(1, Regex("ioScope\\.launch").findAll(moved).count())
        val order = listOf(
            "kotlinx.coroutines.delay(30_000)",
            "runCatching { pluginManager.autoUpdate() }.getOrNull()",
            "com.androidharness.app.plugins.PluginAutoUpdateWorker.notifyFailure(appContext, it)",
            "managedComponentUpdates()",
        )
        val positions = order.map { moved.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }
}
