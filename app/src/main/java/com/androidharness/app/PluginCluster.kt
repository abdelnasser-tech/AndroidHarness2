package com.androidharness.app

import com.androidharness.app.data.KeyStoreManager
import com.androidharness.app.data.SettingsRepository

/**
 * Keys/settings/debug-log and plugin-cluster construction extracted
 * from [AppContainer] (god-object slice): the key store, settings
 * repository, lazy durable request log, the shared configuration
 * revision flow, plugin manager, lazy plugin runtime, harness
 * configuration repository, and plugin hooks. The container keeps
 * every declaration at its exact former position — including the
 * keys/safety-secret and debug-capture init blocks interleaved
 * between them — and only delegates here, so construction order is
 * identical by construction. A holder object was rejected for this
 * cluster: constructing it at the keys position would build the
 * plugin manager and configuration before the safety-secret install
 * and debug-capture collectors that currently run between these
 * declarations. The debug log and plugin runtime stay `by lazy` in
 * the container, so both still build on first access, never during
 * container construction; every lambda captures the container and
 * resolves the same members at call time as the inline initializers
 * did (including the later-declared github and linuxEnv).
 * `debugPersist` stays in the container: it is a `@Volatile var`
 * with a backing field, which an extension cannot own.
 * `configurationRevision` and `pluginRuntime` widened private to
 * internal for these extensions. No prompt, tool, schema, settings,
 * or cache-prefix change.
 */

/** Delegates from [AppContainer.keys]; see there for position. */
internal fun AppContainer.buildKeys() =
    StartupDeferral.timed("buildKeys") { KeyStoreManager(appContext) }

/** Delegates from [AppContainer.settings]; see there for position. */
internal fun AppContainer.buildSettings() = SettingsRepository(appContext)

/** Delegates from [AppContainer.debugLog]; still lazy there. */
internal fun AppContainer.buildDebugLog() =
    com.androidharness.app.llm.debug.DebugLogRepository(
        com.androidharness.app.llm.debug.DebugLogDatabase.open(appContext).dao(),
    ) { id -> db.dao().session(id)?.title }

/** Delegates from [AppContainer.configurationRevision]; see there for position. */
internal fun AppContainer.buildConfigurationRevision() =
    kotlinx.coroutines.flow.MutableStateFlow(0L)

/** Delegates from [AppContainer.pluginManager]; see there for position. */
internal fun AppContainer.buildPluginManager() =
    com.androidharness.app.plugins.PluginManager(appContext, configurationRevision,
        com.androidharness.app.plugins.PluginDownloads(githubToken = { github.accessToken() })) { pluginRuntime }

/** Delegates from [AppContainer.pluginRuntime]; still lazy there. */
internal fun AppContainer.buildPluginRuntime(): com.androidharness.app.plugins.PluginRuntime =
    object : com.androidharness.app.plugins.PluginRuntime {
        override val ready get() = linuxEnv.isReady
        override suspend fun available(wanted: List<String>): List<String> {
            val index = linuxEnv.getPackageIndex()
            // A fresh environment needs its core shell before any runtime can start.
            val core = if (linuxEnv.bashExecutable() == null) linuxEnv.corePackages else emptyList()
            return (core + wanted).distinct().filter { it in index }
        }
        override suspend fun install(packages: List<String>, requester: String,
            progress: suspend (com.androidharness.app.data.env.PackageInstallStatus) -> Unit) {
            if (packages.isNotEmpty()) linuxEnv.install(packages, requester, progress).getOrThrow()
        }
        override fun process(command: String) = linuxEnv.shellProcessBuilder(command)
    }

/** Delegates from [AppContainer.configuration]; see there for position. */
internal fun AppContainer.buildConfiguration() =
    com.androidharness.app.config.HarnessConfigRepository(appContext, keys, pluginManager, configurationRevision)

/** Delegates from [AppContainer.pluginHooks]; see there for position. */
internal fun AppContainer.buildPluginHooks() =
    com.androidharness.app.config.PluginHooks(appContext) { linuxEnv.shellProcessBuilder(it) }
