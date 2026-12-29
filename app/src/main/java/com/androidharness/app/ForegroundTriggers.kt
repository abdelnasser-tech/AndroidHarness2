package com.androidharness.app

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Resume trigger for automatic updates and foreground recovery,
 * throttled so activity churn cannot hammer sources. Extracted from
 * AppContainer (god-object audit slice); the container's
 * onForeground() delegates here and every call site is unchanged.
 *
 * 4.1-168: the whole burst is deferred and staggered off the main
 * thread (see [StartupDeferral]) instead of firing synchronously on
 * activity resume during cold start. Every item still runs
 * automatically on foreground with its own throttle intact: the
 * plugin due check and CAS happen at execution time, not schedule
 * time, and an overdue keepalive ping still fires within its caps
 * after the short recovery delay. One staggered pass at a time;
 * resumes during a pass are covered by that pass and by each item's
 * own throttle.
 */
private val foregroundPassInFlight = AtomicBoolean(false)

internal fun AppContainer.handleForeground() {
    if (!foregroundPassInFlight.compareAndSet(false, true)) return
    ioScope.launch {
        try {
            delay(StartupDeferral.RECOVERY_DELAY_MS)
            runCatching { cacheKeepalive.recoverOnForeground() }
            runCatching { dailyBackup.migrateOnForeground() }

            delay(
                StartupDeferral.NINE_ROUTER_CHECK_DELAY_MS -
                    StartupDeferral.RECOVERY_DELAY_MS,
            )
            // 9Router throttles itself and defers while a run is using it.
            runCatching { nineRouter.onForeground() }

            delay(
                StartupDeferral.MANAGED_CHECK_DELAY_MS -
                    StartupDeferral.NINE_ROUTER_CHECK_DELAY_MS,
            )
            managedComponentUpdates()

            delay(
                StartupDeferral.PLUGIN_CHECK_DELAY_MS -
                    StartupDeferral.MANAGED_CHECK_DELAY_MS,
            )
            val now = System.currentTimeMillis()
            val policy = com.androidharness.app.plugins.PluginAutoUpdatePolicy
            // Read once: the due check and the CAS must agree on the same
            // previous value, or a racing foreground call can slip through.
            val lastCheck = lastForegroundPluginCheck.get()
            if (!policy.foregroundDue(lastCheck, now)) return@launch
            if (!lastForegroundPluginCheck.compareAndSet(lastCheck, now)) return@launch
            runCatching { pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS) }.getOrNull()
                ?.failures?.takeIf { it.isNotEmpty() }
                ?.let { com.androidharness.app.plugins.PluginAutoUpdateWorker.notifyFailure(appContext, it) }
        } finally {
            foregroundPassInFlight.set(false)
        }
    }
}
