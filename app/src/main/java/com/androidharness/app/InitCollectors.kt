package com.androidharness.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * God-object slice: the container's final init collectors extracted
 * verbatim from AppContainer. The container keeps the same init
 * position (after every manager is declared) and this function runs
 * the same statements in the same order: runtime-policy observer
 * first, then the models.dev cache load, then the ioScope collectors
 * in their original launch order, so emission handling, throttles,
 * and failure logging are identical. No prompt, tool, schema,
 * settings, or cache-prefix change.
 */

internal fun AppContainer.startInitCollectors() {
    runtimePolicy.start(onBackgroundDisabled = {
        runManager.stopIfBackgroundDisabled()
        if (!runtimePolicy.canRun()) {
            // One unavailable device backend must not disable the policy observer.
            runCatching { telegram.suspendForBackground() }
            runCatching { ftpShare.stop() }
            runCatching { terminal.stopTerminal() }
            runCatching { backgroundProcesses.killAll() }
            AgentService.stop(appContext)
        }
    }, onAvailable = { telegram.restoreIfEnabled() })
    // models.dev thinking-capability catalog: load the cached copy
    // off the main thread (the shipped table covers the gap, the
    // revision flow republishes when it lands), then refresh in the
    // background (daily cadence).
    com.androidharness.app.llm.ModelsDev.loadAsync(appContext)
    ioScope.launch {
        combine(settings.settings, providers.providers) { saved, available -> saved to available.map { it.id }.toSet() }
            .collect { (saved, availableIds) ->
                val selected = listOf(saved.activeProviderId, saved.planningProviderId, saved.executionProviderId, saved.subagentProviderId, saved.assistantProviderId)
                if (selected.any { it != null && (com.androidharness.app.local.LocalModelCatalog.isLocal(it) || com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it)) && it !in availableIds }) {
                    settings.clearMissingLocalProviderSelections(availableIds)
                }
            }
    }
    ioScope.launch {
        // Chats that held several workspaces before projects existed each move into a project of their own.
        runCatching { workspace.adoptUnfiledChats() }
    }
    ioScope.launch {
        // Learned wire per Harness model (chat vs anthropic vs responses),
        // persisted by the first-request probe; mirrored into memory so
        // every request path reads it synchronously.
        providers.harnessWires.collect { com.androidharness.app.llm.HarnessProvider.pins = it }
    }
    ioScope.launch {
        // Restore routes before fetching; failed refreshes leave the cache intact.
        providers.providers.first()
        val result = runCatching {
            com.androidharness.app.llm.ModelCatalog.listModels(
                com.androidharness.app.llm.HarnessProvider.config,
                com.androidharness.app.llm.HarnessProvider.KEYLESS,
            )
        }.onFailure {
            if (it is CancellationException) throw it
            android.util.Log.e("HarnessApp", "model catalog refresh failed", it)
        }.getOrNull()
        when (result) {
            is com.androidharness.app.llm.ModelCatalog.Result.Models ->
                providers.saveCatalog(com.androidharness.app.llm.HarnessProvider.ID, result.models)
            is com.androidharness.app.llm.ModelCatalog.Result.Failed, null -> Unit
        }
    }
    ioScope.launch {
        runCatching { com.androidharness.app.llm.ModelsDev.refresh(appContext) }
            .onFailure {
                if (it is CancellationException) throw it
                android.util.Log.e("HarnessApp", "models.dev refresh failed", it)
            }
    }
    ioScope.launch {
        settings.settings.collect {
            disabledSkills.set(it.disabledSkills)
            cavemanSettings.set(it)
            jadxMcpEnabled.set(it.jadxMcpEnabled)
            if (!it.jadxMcpEnabled) jadx.shutdown()
            search.onSettings(it)
        }
    }
    ioScope.launch {
        workspace.current.collect { fs ->
            projectSkillsDir = fs.shellRoot?.resolve(".harness/skills")
        }
    }
    // Regenerate the linker shims the moment the environment is ready: an
    // older format (broken argv[0] for coreutils applets) must not survive
    // an app update, and the header check makes this a no-op when current.
    ioScope.launch {
        linuxEnv.state.collect {
            if (it is com.androidharness.app.data.env.EnvState.Ready) {
                // runCatching per emission: one failure must not kill
                // the collector, the next Ready state retries.
                runCatching { linuxEnv.ensureShims() }
                    .onFailure { e -> android.util.Log.e("HarnessApp", "ensureShims failed", e) }
            }
        }
    }
    // Eagerly deploy the shell-user toolchain copy the moment both the
    // Linux environment and Shizuku are ready, so every tier works from
    // the first command (foreground shell, background spawn, terminal).
    ioScope.launch {
        // include serviceState so a retry fires once the user service binds
        combine(linuxEnv.state, shizuku.state, shizuku.serviceState) { e, s, v -> Triple(e, s, v) }
            .collect { (e, s, v) ->
                if (e is com.androidharness.app.data.env.EnvState.Ready &&
                    s == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                    v.isReady
                ) {
                    runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                        .onFailure {
                            if (it is CancellationException) throw it
                            android.util.Log.e("HarnessApp", "shell deploy failed", it)
                        }
                }
            }
    }
    // Self-heal prefixes installed by older builds: relink dangling
    // termux-absolute symlinks, rewrite Termux shebangs, resume installs
    // that were interrupted and reinstall packages whose binaries
    // vanished. Silent when the prefix is already healthy; network
    // failures never demote a Ready environment (retried next launch).
    ioScope.launch {
        val repaired = runCatching { linuxEnv.repairIfNeeded() }
            .onFailure {
                if (it is CancellationException) throw it
                android.util.Log.e("HarnessApp", "environment repair failed", it)
            }.getOrNull()
        // A repair changes prefix content (reinstalled pip, rewritten
        // shebangs) without necessarily changing the package-set hash, and
        // StateFlow conflates the unchanged Ready state so the deploy
        // collector above never re-fires, re-stage the shell-tier copy
        // explicitly so it picks the fixes up.
        if (repaired != null &&
            shizuku.state.value == com.androidharness.app.data.env.ShizukuState.GRANTED &&
            shizuku.serviceState.value.isReady
        ) {
            runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                .onFailure {
                    if (it is CancellationException) throw it
                    android.util.Log.e("HarnessApp", "shell deploy after repair failed", it)
                }
        }
    }
}
