package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the keys/settings/debug-log + plugin-cluster
 * god-object slice: the construction expressions live in
 * PluginCluster.kt as AppContainer extensions, the container keeps
 * every declaration at its exact former position (init blocks
 * interleaved) and only delegates, the debug log and plugin runtime
 * stay lazy, and the construction arguments moved verbatim — no
 * construction-order, prompt, tool, schema, settings, or
 * cache-prefix change may ride along with the extraction.
 */
class PluginClusterExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "val keys = buildKeys()",
            "init { installKeysAndSafetySecret() }",
            "val settings = buildSettings()",
            "val debugLog: com.androidharness.app.llm.debug.DebugLogRepository by lazy { buildDebugLog() }",
            "@Volatile internal var debugPersist = false",
            "init { startDebugCaptureCollectors() }",
            "internal val configurationRevision = buildConfigurationRevision()",
            "val pluginManager = buildPluginManager()",
            "internal val pluginRuntime by lazy { buildPluginRuntime() }",
            "val configuration = buildConfiguration()",
            "val pluginHooks = buildPluginHooks()",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        // Declaration/init order inside the cluster is unchanged,
        // bounded by the pending-nav getters above and the foreground
        // plugin check below.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        assertTrue(positions.first() > app.indexOf("val pendingSettingsScroll"))
        assertTrue(positions.last() < app.indexOf("val lastForegroundPluginCheck"))
        // The construction expressions themselves left the container.
        assertFalse(app.contains("KeyStoreManager(appContext)"))
        assertFalse(app.contains("SettingsRepository(appContext)"))
        assertFalse(app.contains("DebugLogDatabase.open"))
        assertFalse(app.contains("MutableStateFlow(0L)"))
        assertFalse(app.contains("PluginManager(appContext"))
        assertFalse(app.contains("PluginDownloads("))
        assertFalse(app.contains("object : com.androidharness.app.plugins.PluginRuntime"))
        assertFalse(app.contains("HarnessConfigRepository(appContext"))
        assertFalse(app.contains("PluginHooks(appContext"))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("PluginCluster.kt")
        val expected = listOf(
            "internal fun AppContainer.buildKeys() = KeyStoreManager(appContext)",
            "internal fun AppContainer.buildSettings() = SettingsRepository(appContext)",
            "internal fun AppContainer.buildDebugLog()",
            "com.androidharness.app.llm.debug.DebugLogRepository(",
            "com.androidharness.app.llm.debug.DebugLogDatabase.open(appContext).dao(),",
            ") { id -> db.dao().session(id)?.title }",
            "internal fun AppContainer.buildConfigurationRevision()",
            "kotlinx.coroutines.flow.MutableStateFlow(0L)",
            "internal fun AppContainer.buildPluginManager()",
            "com.androidharness.app.plugins.PluginManager(appContext, configurationRevision,",
            "com.androidharness.app.plugins.PluginDownloads(githubToken = { github.accessToken() })) { pluginRuntime }",
            "internal fun AppContainer.buildPluginRuntime(): com.androidharness.app.plugins.PluginRuntime",
            "object : com.androidharness.app.plugins.PluginRuntime {",
            "override val ready get() = linuxEnv.isReady",
            "val index = linuxEnv.getPackageIndex()",
            "val core = if (linuxEnv.bashExecutable() == null) linuxEnv.corePackages else emptyList()",
            "return (core + wanted).distinct().filter { it in index }",
            "if (packages.isNotEmpty()) linuxEnv.install(packages, requester, progress).getOrThrow()",
            "override fun process(command: String) = linuxEnv.shellProcessBuilder(command)",
            "internal fun AppContainer.buildConfiguration()",
            "com.androidharness.app.config.HarnessConfigRepository(appContext, keys, pluginManager, configurationRevision)",
            "internal fun AppContainer.buildPluginHooks()",
            "com.androidharness.app.config.PluginHooks(appContext) { linuxEnv.shellProcessBuilder(it) }",
        )
        expected.forEach { assertTrue(it, moved.contains(it)) }
        val positions = expected.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
