package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the Application startup extraction: onCreate only
 * delegates to runStartup in AppStartup.kt, the startup statements
 * keep their exact order there (prefetch workaround, storage gate,
 * cache-prefix logger, container construction + publish, privileged
 * route, alarm/backup re-anchoring, plugin auto-update scheduling,
 * lifecycle callbacks, model auto-refresh), and the container is
 * published at the exact point it was assigned inline.
 */
class AppStartupExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun onCreateOnlyDelegates() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("runStartup(memoryScope) { container = it }"))
        assertEquals(1, app.split("runStartup(memoryScope)").size - 1)
        // attachBaseContext and the memory callbacks stay in HarnessApp.
        assertTrue(app.contains("GpuDeliveryFactory.attach(this)"))
        assertTrue(app.contains("override fun onTrimMemory(level: Int)"))
        assertTrue(app.contains("override fun onLowMemory()"))
        // Startup wiring moved out entirely.
        for (literal in listOf(
            "isPausableCompositionInPrefetchEnabled",
            "StorageGate.install(packageName",
            "CachePrefixLogger.init(this)",
            "installPrivilegedRoute",
            "ensureRumbleCombo",
            "PluginAutoUpdateScheduler.schedule(this)",
            "registerActivityLifecycleCallbacks",
            "ModelAutoRefreshScheduler.schedule(",
            "refreshAllStaleCatalogs",
        )) {
            assertFalse(literal, app.contains(literal))
        }
    }

    @Test
    fun startupStatementsKeepExactOrder() {
        val startup = source("AppStartup.kt")
        assertTrue(
            startup.contains(
                "internal fun HarnessApp.runStartup(memoryScope: CoroutineScope, publish: (AppContainer) -> Unit)",
            ),
        )
        val sequence = listOf(
            "ComposeFoundationFlags.isPausableCompositionInPrefetchEnabled = false",
            "com.androidharness.app.data.env.StorageGate.install(packageName,",
            "com.androidharness.app.agent.CachePrefixLogger.init(this)",
            "val container = AppContainer(this)",
            "publish(container)",
            "com.androidharness.app.data.env.StorageGate.installPrivilegedRoute { cwd ->",
            "memoryScope.launch { container.settings.ensureRumbleCombo() }",
            "container.sessions.backfillProviderAttribution(",
            "memoryScope.launch { runCatchingStartup { container.reminders.rescheduleAll() } }",
            "memoryScope.launch { runCatchingStartup { container.dailyBackup.reschedule() } }",
            "com.androidharness.app.plugins.PluginAutoUpdateScheduler.schedule(this)",
            "registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {",
            "override fun onActivityResumed(activity: android.app.Activity) { container.onForeground() }",
            "val saved = container.settings.settings.first()",
            "com.androidharness.app.data.ModelAutoRefreshScheduler.schedule(",
            "kotlinx.coroutines.delay(20_000)",
            "runCatchingStartup { container.providers.refreshAllStaleCatalogs() }",
        )
        val indices = sequence.map { literal ->
            val index = startup.indexOf(literal)
            assertTrue(literal, index >= 0)
            index
        }
        assertEquals(indices.sorted(), indices)
        // Publish happens exactly once, immediately after construction.
        assertEquals(1, startup.split("publish(container)").size - 1)
    }
}
