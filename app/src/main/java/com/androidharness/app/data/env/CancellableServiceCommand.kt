package com.androidharness.app.data.env

import com.androidharness.app.IHarnessService
import kotlinx.coroutines.*

/** Binder calls block their caller, so a separate child must deliver cancellation to the service. */
internal suspend fun IHarnessService.execCancellable(
    cmd: Array<String>, env: Array<String>?, dir: String?, maxBytes: Int, timeoutMs: Int,
    onProgress: ((ServiceProgressPoll) -> Unit)? = null,
    progressIntervalMs: Long = 1_000L,
): String = withContext(Dispatchers.IO) {
    val id = registerCommand()
    try {
        coroutineScope {
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() }
                finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { cancelCommand(id) }
                    }
                }
            }
            // Diagnostics heartbeat: poll the runner for pid/output/CPU while
            // the exec binder call blocks. A runner from an older build has
            // no commandProgress; name that limitation once instead of
            // leaving diagnostics at "unknown from this runner".
            val polling = if (onProgress == null) null else launch(Dispatchers.IO) {
                while (isActive) {
                    delay(progressIntervalMs)
                    val raw = runCatching { commandProgress(id) }
                    if (raw.isFailure) {
                        runCatching {
                            onProgress(ServiceProgressPoll(null,
                                "runner does not report output/CPU progress (older runner build)"))
                        }
                        break
                    }
                    val progress = ServiceCommandProgress.parse(raw.getOrNull())
                    // Empty means the command finished between polls.
                    if (progress == null) break
                    runCatching { onProgress(ServiceProgressPoll(progress)) }
                }
            }
            try {
                ensureActive()
                execRegistered(id, cmd, env, dir, maxBytes, timeoutMs)
            } finally {
                polling?.cancel()
                withContext(NonCancellable) { cancellation.cancelAndJoin() }
            }
        }
    } finally {
        // Also release a reservation if cancellation wins before the watcher starts.
        withContext(NonCancellable + Dispatchers.IO) { runCatching { cancelCommand(id) } }
    }
}
