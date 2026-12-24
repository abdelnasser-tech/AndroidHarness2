package com.androidharness.app

import kotlinx.coroutines.launch

/**
 * God-object slice: the plugin auto-update startup check extracted
 * verbatim from AppContainer. The container keeps the same init
 * position (after pluginManager and managedComponentUpdates exist,
 * before runtimePolicy) and this function launches the same delayed
 * check in the same order: plugin auto-update with failure
 * notification, then managed-component updates. No prompt, tool,
 * schema, settings, or cache-prefix change.
 */

internal fun AppContainer.startPluginAutoUpdateCheck() {
    // Plugins with automatic updates are checked shortly after start, away from the first screen's work.
    // The periodic worker covers long-running installs; failures notify either way.
    ioScope.launch {
        kotlinx.coroutines.delay(30_000)
        runCatching { pluginManager.autoUpdate() }.getOrNull()
            ?.failures?.takeIf { it.isNotEmpty() }
            ?.let { com.androidharness.app.plugins.PluginAutoUpdateWorker.notifyFailure(appContext, it) }
        managedComponentUpdates()
    }
}
