package com.androidharness.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * God-object slice: the provider debug-capture init cluster extracted
 * verbatim from AppContainer. The container keeps the same init
 * position (after settings and the debugLog delegate are declared,
 * before pluginManager) and this function runs the same statements in
 * the same order: leftover archive deletion, the settings collector
 * mirroring the persisted debug switches, then the debounced trace
 * persistence collector. No prompt, tool, schema, settings, or
 * cache-prefix change.
 */

internal fun AppContainer.startDebugCaptureCollectors() {
    // Provider debug console: persisted switches. History lives in its own database,
    // so nothing has to be restored into memory at startup.
    val debugCapture = com.androidharness.app.llm.debug.DebugCapture
    // The file-based archive is gone; drop its leftover so no old log lingers.
    runCatching { java.io.File(appContext.filesDir, "provider-debug-traces.enc").delete() }
    ioScope.launch {
        settings.settings.collect { value ->
            debugCapture.enabled = value.debugConsoleEnabled
            debugCapture.captureBodies = value.debugConsoleBodies
            debugPersist = value.debugConsolePersist && value.debugConsoleEnabled
        }
    }
    ioScope.launch {
        // A live stream republishes every half second; debounce the write so a
        // running answer does not hit SQLite on every event.
        var pending: kotlinx.coroutines.Job? = null
        debugCapture.store.traces.collect { traces ->
            if (!debugPersist) return@collect
            pending?.cancel()
            pending = launch {
                kotlinx.coroutines.delay(800)
                runCatching {
                    debugLog.save(traces)
                    debugLog.prune()
                }.onFailure {
                    if (it is CancellationException) throw it
                    android.util.Log.e("HarnessApp", "debug log persist failed", it)
                }
            }
        }
    }
}
