package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the late-managers slice: the construction
 * expressions live in LateManagers.kt as AppContainer extensions,
 * the container keeps the same property declarations in the same
 * position and order (after the engine/run-manager/cache-keepalive
 * wiring init, before refreshGitHubAuth and the final init
 * collectors), `telegram` stays a var, and `nineRouter` stays lazy
 * so it still builds on first access rather than during container
 * construction. No prompt, tool, schema, wire, settings, or
 * cache-prefix change may ride along with the extraction.
 */
class LateManagersExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesInPlace() {
        val app = source("HarnessApp.kt")
        val order = listOf(
            "init { wireEngineRunCallbacks() }",
            "val githubRepositories = buildGithubRepositories()",
            "val automation = buildAutomation()",
            "val reminders = buildReminders()",
            "val clockAlarms = buildClockAlarms()",
            "val projectDeletion = buildProjectDeletion()",
            "internal var telegram = buildTelegram()",
            "val interactiveTerminal = buildInteractiveTerminal()",
            "val terminal = buildTerminal()",
            "val storage = buildStorage()",
            "val projectChecks = buildProjectChecks()",
            "val nineRouter by lazy { buildNineRouter() }",
            "suspend fun refreshGitHubAuth()",
            "init { startInitCollectors() }",
        ).map { app.indexOf(it) }
        assertTrue(order.all { it >= 0 })
        assertEquals(order.sorted(), order)
        for (builder in listOf(
            "buildGithubRepositories", "buildAutomation", "buildReminders",
            "buildClockAlarms", "buildProjectDeletion", "buildTelegram",
            "buildInteractiveTerminal", "buildTerminal", "buildStorage",
            "buildProjectChecks", "buildNineRouter",
        )) {
            assertEquals(builder, 1, Regex("$builder\\(\\)").findAll(app).count())
        }
        // The construction cluster itself is gone from the container.
        for (literal in listOf(
            "GitHubWorkspaces(this)",
            "AutomationManager(this)",
            "ReminderManager(appContext)",
            "ClockAlarms(appContext)",
            "ProjectDeletion(this)",
            "TelegramManager(this)",
            "InteractiveTerminalManager(linuxEnv, runManager)",
            "TerminalManager(appContext, linuxEnv, shizuku, runManager, shellRouter, interactiveTerminal)",
            "StorageManager(this)",
            "ProjectCheckStore(appContext, terminal)",
            "NineRouterManager(appContext, linuxEnv,",
            "routerInUse = {",
        )) {
            assertFalse(literal, app.contains(literal))
        }
    }

    @Test
    fun movedConstructionIsVerbatimAndOrdered() {
        val moved = source("LateManagers.kt")
        val expressions = listOf(
            "internal fun AppContainer.buildGithubRepositories() =",
            "com.androidharness.app.github.GitHubWorkspaces(this)",
            "internal fun AppContainer.buildAutomation() =",
            "com.androidharness.app.automation.AutomationManager(this)",
            "internal fun AppContainer.buildReminders() =",
            "com.androidharness.app.reminders.ReminderManager(appContext)",
            "internal fun AppContainer.buildClockAlarms() =",
            "com.androidharness.app.reminders.ClockAlarms(appContext)",
            "internal fun AppContainer.buildProjectDeletion() =",
            "com.androidharness.app.workspace.ProjectDeletion(this)",
            "internal fun AppContainer.buildTelegram() =",
            "com.androidharness.app.telegram.TelegramManager(this)",
            "internal fun AppContainer.buildInteractiveTerminal() =",
            "com.androidharness.app.terminal.InteractiveTerminalManager(linuxEnv, runManager)",
            "internal fun AppContainer.buildTerminal() =",
            "com.androidharness.app.data.TerminalManager(appContext, linuxEnv, shizuku, runManager, shellRouter, interactiveTerminal)",
            "internal fun AppContainer.buildStorage() =",
            "com.androidharness.app.data.storage.StorageManager(this)",
            "internal fun AppContainer.buildProjectChecks() =",
            "com.androidharness.app.data.ProjectCheckStore(appContext, terminal)",
            "internal fun AppContainer.buildNineRouter() =",
            "com.androidharness.app.router.NineRouterManager(appContext, linuxEnv,",
            "runManager::acquireBackgroundKeepalive, runManager::releaseBackgroundKeepalive, providers, settings,",
            "routerInUse = {",
            "val routerIds = providers.providers.first()",
            ".filter { com.androidharness.app.router.NineRouterManager.isRouterProvider(it) }",
            "runManager.runningSessionIds.value.any { sid ->",
            "record.provider?.let { com.androidharness.app.router.NineRouterManager.isRouterProvider(it) } == true ||",
            "} || runManager.subagents.runs.value.any { it.status.active && it.providerId in routerIds }",
        ).map { moved.indexOf(it) }
        assertTrue(expressions.all { it >= 0 })
        assertEquals(expressions.sorted(), expressions)
    }
}
