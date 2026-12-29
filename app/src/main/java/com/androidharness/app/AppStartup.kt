package com.androidharness.app

import android.app.Application.ActivityLifecycleCallbacks
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Application startup wiring, extracted verbatim from
 * [HarnessApp.onCreate]: pausable-prefetch workaround, storage gate,
 * cache-prefix logger, container construction, privileged storage
 * route, alarm/backup re-anchoring, plugin auto-update scheduling,
 * foreground lifecycle callbacks, and provider model auto-refresh.
 * Statement order is identical to the inline version; [publish] is
 * invoked with the container at the exact point it was assigned to
 * [HarnessApp.container] inline, before any launch or callback
 * registration that could observe it.
 */
@OptIn(ExperimentalFoundationApi::class)
internal fun HarnessApp.runStartup(memoryScope: CoroutineScope, publish: (AppContainer) -> Unit) {
    // Paused LazyColumn prefetch crashes when chat items change
    // (LayoutNode.onChildRemoved). The original crash (b/469669851)
    // was fixed in Compose 1.10.1 / BOM 2026.01.01, but BOM
    // 2026.08.00 (Compose 1.12, current) has a fresh pausable-prefetch
    // crash report (b/578128208) with this flag as the workaround, and
    // 1.13 removes the flag entirely. Recheck when bumping past
    // BOM 2026.08.00: remove only with a device scroll test of a long
    // chat, or when the flag disappears upstream.
    ComposeFoundationFlags.isPausableCompositionInPrefetchEnabled = false
    // WebView.enableSlowWholeDocumentDraw() is deliberately NOT called
    // here: only the browser screenshot path needs whole-document
    // draw, and BrowserController enables it before creating its
    // WebView. Artifact/preview WebViews never pay for it.
    // Before any workspace is resolved, so no tool ever sees a filtered shared-storage tree.
    com.androidharness.app.data.env.StorageGate.install(packageName,
        granted = { com.androidharness.app.data.env.StorageAccess.isGranted(this) })
    com.androidharness.app.agent.CachePrefixLogger.init(this)
    val containerStart = StartupDeferral.nowMs()
    val container = AppContainer(this)
    StartupDeferral.mark("container construction", containerStart)
    publish(container)
    com.androidharness.app.data.env.StorageGate.installPrivilegedRoute { cwd ->
        container.deviceAccess.liveTier(cwd).let {
            it == com.androidharness.app.data.env.ExecutionTier.ROOT || it == com.androidharness.app.data.env.ExecutionTier.PRIVILEGED
        }
    }
    memoryScope.launch { container.settings.ensureRumbleCombo() }
    // v33 provider-attribution backfill: freeze stable id/key onto
    // legacy usage rows whose display name still resolves
    // unambiguously. Attribution-only, idempotent, and off the first
    // screen's path; failure leaves rows unknown and retries next
    // start, never blocks startup or touches history.
    memoryScope.launch {
        runCatchingStartup {
            container.sessions.backfillProviderAttribution(
                container.providers.providers.first(),
            )
        }
    }
    // A force stop clears every alarm without telling the app, so set them again on each start.
    memoryScope.launch { runCatchingStartup { container.reminders.rescheduleAll() } }
    // WorkManager survives reboot; re-anchor after force-stop or time changes.
    memoryScope.launch { runCatchingStartup { container.dailyBackup.reschedule() } }
    com.androidharness.app.plugins.PluginAutoUpdateScheduler.schedule(this)
    // Foreground/resume trigger, in addition to the app-start pass and
    // the hourly worker: a long-lived process that is only resumed
    // would otherwise wait for the worker. Throttled in the container.
    registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: android.app.Activity) { container.onForeground() }
        override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
        override fun onActivityStarted(activity: android.app.Activity) = Unit
        override fun onActivityPaused(activity: android.app.Activity) = Unit
        override fun onActivityStopped(activity: android.app.Activity) = Unit
        override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
        override fun onActivityDestroyed(activity: android.app.Activity) = Unit
    })
    // Provider model auto-refresh: schedule the periodic pass from the
    // saved toggle/interval, and refresh stale catalogs shortly after
    // start, away from the first screen's work. Silent either way.
    memoryScope.launch {
        runCatchingStartup {
            val saved = container.settings.settings.first()
            com.androidharness.app.data.ModelAutoRefreshScheduler.schedule(
                this@runStartup, saved.modelAutoRefreshEnabled, saved.modelAutoRefreshIntervalHours,
            )
        }
        kotlinx.coroutines.delay(20_000)
        runCatchingStartup { container.providers.refreshAllStaleCatalogs() }
    }
}

/**
 * runCatching for startup work that must not swallow cancellation:
 * a cancelled startup coroutine stays cancelled (structured
 * concurrency), every other failure is contained exactly as
 * runCatching contained it.
 */
internal suspend inline fun <T> runCatchingStartup(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
