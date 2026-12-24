package com.androidharness.app

import kotlinx.coroutines.launch

/**
 * Resume trigger for automatic updates, throttled so activity churn
 * cannot hammer sources. Extracted verbatim from AppContainer
 * (god-object audit slice); the container's onForeground() delegates
 * here and every call site is unchanged.
 */
internal fun AppContainer.handleForeground() {
    // 9Router throttles itself and defers while a run is using it.
    runCatching { nineRouter.onForeground() }
    runCatching { cacheKeepalive.recoverOnForeground() }
    runCatching { dailyBackup.migrateOnForeground() }
    managedComponentUpdates()
    val now = System.currentTimeMillis()
    val policy = com.androidharness.app.plugins.PluginAutoUpdatePolicy
    // Read once: the due check and the CAS must agree on the same
    // previous value, or a racing foreground call can slip through.
    val lastCheck = lastForegroundPluginCheck.get()
    if (!policy.foregroundDue(lastCheck, now)) return
    if (!lastForegroundPluginCheck.compareAndSet(lastCheck, now)) return
    ioScope.launch {
        runCatching { pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS) }.getOrNull()
            ?.failures?.takeIf { it.isNotEmpty() }
            ?.let { com.androidharness.app.plugins.PluginAutoUpdateWorker.notifyFailure(appContext, it) }
    }
}
