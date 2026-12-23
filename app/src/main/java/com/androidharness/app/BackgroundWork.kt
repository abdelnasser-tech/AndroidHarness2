package com.androidharness.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Central supervision for fire-and-forget background work.
 *
 * Every unmanaged IO scope in the app (application memory work, the
 * container's IO work, shell-tier deploy) is created here so they share
 * one policy: a SupervisorJob so one failure cannot cancel siblings, and
 * an exception handler that logs *and records* the failure. Recording
 * matters: log-only failures were invisible to the user and to
 * env_status, so a managed component that kept failing to converge
 * looked identical to one that was up to date. [failures] is the
 * surface env_status reads; areas clear themselves on success.
 */
internal object BackgroundWork {
    private val _failures = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Last failure (or deferral) per area, e.g. "codegraph" -> message. */
    val failures: StateFlow<Map<String, String>> = _failures

    fun record(area: String, message: String) {
        _failures.update { it + (area to message.take(300)) }
    }

    fun record(area: String, error: Throwable) {
        if (error is CancellationException) return
        record(area, error.message ?: error.javaClass.simpleName)
    }

    fun clear(area: String) {
        _failures.update { it - area }
    }

    fun handler(area: String) = CoroutineExceptionHandler { _, e ->
        if (e !is CancellationException) {
            android.util.Log.e("HarnessApp", "background $area work failed", e)
            record(area, e)
        }
    }

    /** The one shape of unmanaged IO scope: supervised, IO, recorded. */
    fun ioScope(area: String): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + handler(area))
}
