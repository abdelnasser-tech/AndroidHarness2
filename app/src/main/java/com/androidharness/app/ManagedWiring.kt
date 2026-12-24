package com.androidharness.app

/**
 * Managed-components / capability-snapshot lazy wiring and the
 * runtime policy extracted from [AppContainer] (god-object slice):
 * the [ManagedComponents] auto-update coordinator, the
 * [CapabilitySnapshotBuilder] behind env_status, and the eager
 * [AppRuntimePolicy]. The container keeps every declaration at its
 * exact former position and only delegates here, so construction
 * order is identical by construction: both coordinators stay
 * `by lazy` in the container and still build on first access, never
 * during container construction, and the runtime policy still
 * builds eagerly right after the plugin auto-update init, before
 * the voice/editor block. Every provider lambda captures the
 * container and resolves the same members at call time as the
 * inline initializers did (including the later-declared runManager,
 * codeGraph, jadx, localModels, nineRouter, linuxEnv, mcp, updates,
 * sessions, skills, providers, and dailyBackup), so no manager is
 * touched earlier than before. `managedComponents` widened private
 * to internal so the capability builder's provider lambda can read
 * it from here. No prompt, tool, schema, settings, or cache-prefix
 * change: env_status output and managed-component update policy are
 * untouched.
 */

/** Delegates from AppContainer.managedComponents; still lazy there. */
internal fun AppContainer.buildManagedComponents(): ManagedComponents =
    ManagedComponents(
        appContext = appContext,
        ioScope = ioScope,
        settings = settings,
        runsActive = {
            runManager.runningSessionIds.value.isNotEmpty() ||
                runManager.subagents.runs.value.any { it.status.active }
        },
        codeGraph = { codeGraph },
        jadx = { jadx },
        localModels = { localModels },
        nineRouter = { nineRouter },
        linuxEnv = { linuxEnv },
        mcp = { mcp },
        updateManager = { updates },
    )

/** Delegates from AppContainer.capabilitySnapshots; still lazy there. */
internal fun AppContainer.buildCapabilitySnapshots(): CapabilitySnapshotBuilder =
    CapabilitySnapshotBuilder(
        appContext = appContext,
        deviceAccess = { deviceAccess },
        settings = { settings },
        mcp = { mcp },
        pluginManager = { pluginManager },
        sessions = { sessions },
        dhizuku = { dhizuku },
        linuxEnv = { linuxEnv },
        jadx = { jadx },
        jadxMcpEnabled = { jadxMcpEnabled.get() },
        codeGraph = { codeGraph },
        nineRouter = { nineRouter },
        localModels = { localModels },
        skills = { skills },
        providers = { providers },
        dailyBackup = { dailyBackup },
        shizuku = { shizuku },
        managedComponents = { managedComponents },
    )

/** Delegates from [AppContainer.runtimePolicy]; see there for position. */
internal fun AppContainer.buildRuntimePolicy(): AppRuntimePolicy =
    AppRuntimePolicy(appContext, settings)
