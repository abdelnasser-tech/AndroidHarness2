package com.androidharness.app

import kotlinx.coroutines.flow.first

/**
 * God-object slice: the late-manager declarations extracted verbatim
 * from AppContainer. The container keeps the same property
 * declarations in the same position (after the engine/run-manager/
 * cache-keepalive wiring init, before refreshGitHubAuth and the
 * final init collectors) and only delegates, so construction order
 * is unchanged: every builder reads only earlier-declared members
 * (appContext, linuxEnv, shizuku, shellRouter, runManager,
 * providers, settings, and the chain predecessors interactiveTerminal
 * and terminal), and the managers that take the container itself
 * receive the identical `this`. `telegram` stays a var, and
 * `nineRouter` stays lazy — the delegate only moves the construction
 * expression inside the same lazy block, so it still builds on first
 * access, never during container construction. No prompt, tool,
 * schema, wire, settings, or cache-prefix change.
 */

internal fun AppContainer.buildGithubRepositories() =
    com.androidharness.app.github.GitHubWorkspaces(this)

internal fun AppContainer.buildAutomation() =
    com.androidharness.app.automation.AutomationManager(this)

internal fun AppContainer.buildReminders() =
    com.androidharness.app.reminders.ReminderManager(appContext)

internal fun AppContainer.buildClockAlarms() =
    com.androidharness.app.reminders.ClockAlarms(appContext)

internal fun AppContainer.buildProjectDeletion() =
    com.androidharness.app.workspace.ProjectDeletion(this)

internal fun AppContainer.buildTelegram() =
    com.androidharness.app.telegram.TelegramManager(this)

internal fun AppContainer.buildInteractiveTerminal() =
    com.androidharness.app.terminal.InteractiveTerminalManager(linuxEnv, runManager)

internal fun AppContainer.buildTerminal() =
    com.androidharness.app.data.TerminalManager(appContext, linuxEnv, shizuku, runManager, shellRouter, interactiveTerminal)

internal fun AppContainer.buildStorage() =
    com.androidharness.app.data.storage.StorageManager(this)

internal fun AppContainer.buildProjectChecks() =
    com.androidharness.app.data.ProjectCheckStore(appContext, terminal)

internal fun AppContainer.buildNineRouter() =
    com.androidharness.app.router.NineRouterManager(appContext, linuxEnv,
        runManager::acquireBackgroundKeepalive, runManager::releaseBackgroundKeepalive, providers, settings,
        routerInUse = {
            val routerIds = providers.providers.first()
                .filter { com.androidharness.app.router.NineRouterManager.isRouterProvider(it) }
                .map { it.id }.toSet()
            runManager.runningSessionIds.value.any { sid ->
                val record = runManager.controls.flow(sid).value
                record.provider?.let { com.androidharness.app.router.NineRouterManager.isRouterProvider(it) } == true ||
                    record.usedProviderIds.any { it in routerIds }
            } || runManager.subagents.runs.value.any { it.status.active && it.providerId in routerIds }
        })
