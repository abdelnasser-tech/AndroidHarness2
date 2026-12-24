package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the managed-components / capability-snapshot /
 * runtime-policy god-object slice: the construction expressions
 * live in ManagedWiring.kt as AppContainer extensions, the
 * container keeps every declaration at its exact former position
 * and only delegates, both coordinators stay lazy, and the
 * provider-lambda arguments moved verbatim — no construction-order,
 * prompt, tool, schema, settings, or cache-prefix change may ride
 * along with the extraction.
 */
class ManagedWiringExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "val pluginHooks = buildPluginHooks()",
            "internal val lastForegroundPluginCheck",
            "internal val managedComponents by lazy { buildManagedComponents() }",
            "private val capabilitySnapshots by lazy { buildCapabilitySnapshots() }",
            "fun onForeground() = handleForeground()",
            "internal fun managedComponentUpdates() = managedComponents.updates()",
            "init { startPluginAutoUpdateCheck() }",
            "internal val runtimePolicy = buildRuntimePolicy()",
            "val voiceProviders = buildVoiceProviders()",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        // Declaration/init order inside the cluster is unchanged:
        // lazy coordinators after the plugin cluster, runtime policy
        // eager after the plugin auto-update init, before voice.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        // The construction expressions themselves left the container.
        assertFalse(app.contains("ManagedComponents(\n"))
        assertFalse(app.contains("CapabilitySnapshotBuilder("))
        assertFalse(app.contains("AppRuntimePolicy(appContext"))
        assertFalse(app.contains("runsActive = {"))
        assertFalse(app.contains("jadxMcpEnabled = { jadxMcpEnabled.get() }"))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("ManagedWiring.kt")
        val literals = listOf(
            "internal fun AppContainer.buildManagedComponents(): ManagedComponents =",
            "appContext = appContext,",
            "ioScope = ioScope,",
            "settings = settings,",
            "runsActive = {",
            "runManager.runningSessionIds.value.isNotEmpty() ||",
            "runManager.subagents.runs.value.any { it.status.active }",
            "codeGraph = { codeGraph },",
            "jadx = { jadx },",
            "localModels = { localModels },",
            "nineRouter = { nineRouter },",
            "linuxEnv = { linuxEnv },",
            "mcp = { mcp },",
            "updateManager = { updates },",
            "internal fun AppContainer.buildCapabilitySnapshots(): CapabilitySnapshotBuilder =",
            "deviceAccess = { deviceAccess },",
            "settings = { settings },",
            "pluginManager = { pluginManager },",
            "sessions = { sessions },",
            "dhizuku = { dhizuku },",
            "jadxMcpEnabled = { jadxMcpEnabled.get() },",
            "skills = { skills },",
            "providers = { providers },",
            "dailyBackup = { dailyBackup },",
            "shizuku = { shizuku },",
            "managedComponents = { managedComponents },",
            "internal fun AppContainer.buildRuntimePolicy(): AppRuntimePolicy =",
            "AppRuntimePolicy(appContext, settings)",
        )
        literals.forEach { assertTrue(it, moved.contains(it)) }
        val positions = literals.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
