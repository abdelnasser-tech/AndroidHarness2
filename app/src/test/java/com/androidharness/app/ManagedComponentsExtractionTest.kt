package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for god-object slice 1: managed-component upkeep and
 * env_status lines live in ManagedComponents, AppContainer only
 * delegates, and the behavior-bearing literals (prefs file/keys,
 * component names, notes) moved verbatim — no throttle, gate, or
 * env_status wording change may ride along with the extraction.
 */
class ManagedComponentsExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAndKeepsCallSites() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains(
            "internal fun managedComponentUpdates() = managedComponents.updates()"))
        // The lines call site moved with capabilitySnapshot in slice 2.
        assertTrue(source("CapabilitySnapshotBuilder.kt")
            .contains("managedComponents().lines(app, pluginRecords)"))
        // Delegate definition only; the delayed start pass moved to
        // PluginAutoUpdateInit.kt and the onForeground call site to
        // ForegroundTriggers.kt.
        assertEquals(1, Regex("managedComponentUpdates\\(\\)").findAll(app).count())
        assertTrue(source("PluginAutoUpdateInit.kt").contains("managedComponentUpdates()"))
        assertTrue(source("ForegroundTriggers.kt").contains("managedComponentUpdates()"))
        assertFalse(app.contains("managed_updates"))
        assertFalse(app.contains("codeGraphCheck"))
    }

    @Test
    fun movedLiteralsAreVerbatim() {
        val moved = source("ManagedComponents.kt")
        for (literal in listOf(
            "\"managed_updates\"", "\"codeGraphCheck\"", "\"jadxAutoUpdate\"",
            "\"jadxConverge\"", "\"gpuConverge\"", "\"gpu-runtime\"",
            "\"AndroidHarness 2 app\"", "\"CodeGraph\"", "\"JADX MCP\"",
            "\"9Router\"", "\"Plugins\"", "\"Linux toolchain\"",
            "\"GPU runtime\"", "\"Local models\"", "\"MCP servers\"",
            "update checks run automatically; installing is always the user's tap",
            "per-plugin toggle; npm/github/git sources update themselves, others are manual",
            "multi-GB user-chosen files; never replaced automatically",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
        // One in-flight guard, reset in finally, as before.
        assertTrue(moved.contains("updatesInFlight.compareAndSet(false, true)"))
        assertTrue(moved.contains("updatesInFlight.set(false)"))
    }
}
