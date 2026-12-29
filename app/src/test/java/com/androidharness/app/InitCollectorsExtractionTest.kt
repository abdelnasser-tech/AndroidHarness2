package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the init-collectors god-object slice: the
 * container's final init block (runtime-policy observer, models.dev
 * cache load, and the ioScope collectors) lives in
 * InitCollectors.kt as an AppContainer extension, the container
 * keeps the same init position and only delegates, and the
 * behavior-bearing literals and launch order moved verbatim — no
 * emission-order, prompt, tool, schema, settings, or cache-prefix
 * change may ride along with the extraction.
 */
class InitCollectorsExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameInitPosition() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("init { startInitCollectors() }"))
        // Delegate only; the collectors themselves left the container.
        assertEquals(1, Regex("startInitCollectors\\(\\)").findAll(app).count())
        assertFalse(app.contains("runtimePolicy.start("))
        assertFalse(app.contains("ModelsDev.load("))
        assertFalse(app.contains("adoptUnfiledChats"))
        assertFalse(app.contains("ensureShims"))
        // The delegate init stays after every manager declaration.
        assertTrue(app.indexOf("init { startInitCollectors() }") >
            app.indexOf("suspend fun refreshGitHubAuth()"))
    }

    @Test
    fun movedCollectorsAreVerbatimAndInOrder() {
        val moved = source("InitCollectors.kt")
        assertTrue(moved.contains("internal fun AppContainer.startInitCollectors() {"))
        // All ten collectors moved; none dropped or duplicated.
        assertEquals(10, Regex("ioScope\\.launch").findAll(moved).count())
        // Launch/emission order pins: policy observer first, then the
        // catalog/settings/workspace collectors, shims and deploy
        // after, repair last.
        val order = listOf(
            "runtimePolicy.start(onBackgroundDisabled = {",
            "com.androidharness.app.llm.ModelsDev.loadAsync(appContext)",
            "combine(settings.settings, providers.providers)",
            "workspace.adoptUnfiledChats()",
            "providers.harnessWires.collect",
            "com.androidharness.app.llm.ModelCatalog.listModels(",
            "com.androidharness.app.llm.ModelsDev.refresh(appContext)",
            "disabledSkills.set(it.disabledSkills)",
            "projectSkillsDir = fs.shellRoot?.resolve(\".harness/skills\")",
            "linuxEnv.ensureShims()",
            "combine(linuxEnv.state, shizuku.state, shizuku.serviceState)",
            "linuxEnv.repairIfNeeded()",
        )
        val positions = order.map { moved.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
        for (literal in listOf(
            "runManager.stopIfBackgroundDisabled()",
            "AgentService.stop(appContext)",
            "onAvailable = { telegram.restoreIfEnabled() }",
            "settings.clearMissingLocalProviderSelections(availableIds)",
            "\"model catalog refresh failed\"",
            "\"models.dev refresh failed\"",
            "jadxMcpEnabled.set(it.jadxMcpEnabled)",
            "search.onSettings(it)",
            "\"ensureShims failed\"",
            "\"shell deploy failed\"",
            "\"environment repair failed\"",
            "\"shell deploy after repair failed\"",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }
}
