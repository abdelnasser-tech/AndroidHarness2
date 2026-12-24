package com.androidharness.app.data.update

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex

/** How one update check ended, for retry purposes. */
internal enum class UpdateCheckOutcome {
    SUCCESS,

    /** Network drop / 5xx: retrying in this foreground session may help. */
    TRANSIENT_FAILURE,

    /**
     * HTTP 4xx (including GitHub 403/429 rate limits and 404): resending
     * seconds later cannot succeed and burns the signed-out GitHub quota
     * (60 requests/hour), so exactly one attempt, then suppress.
     */
    NON_RETRYABLE_FAILURE,
}

/** One foreground session retries transient failures only; success and non-retryable failures cool down. */
internal class ForegroundUpdateChecks(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val retryDelays: List<Long> = listOf(0, 10_000, 30_000),
    private val nonRetryableCooldownMs: Long = 15 * 60_000L,
    // 10 min, not 60s: repeatOnLifecycle(RESUMED) fires on every
    // return to the app, and the signed-out GitHub quota is
    // 60 requests/hour per IP. A 60s cooldown lets ordinary app
    // switching burn the whole quota (then manual checks 403 too);
    // a new release prompting up to 10 min later costs nothing.
    private val successCooldownMs: Long = 10 * 60_000L,
) {
    private val running = Mutex()
    private var suppressUntil: Long? = null

    suspend fun run(check: suspend () -> UpdateCheckOutcome) {
        if (!running.tryLock()) return
        try {
            if (suppressUntil?.let { clock() < it } == true) return
            for (wait in retryDelays) {
                delay(wait)
                when (check()) {
                    UpdateCheckOutcome.SUCCESS -> {
                        suppressUntil = clock() + successCooldownMs
                        return
                    }
                    UpdateCheckOutcome.NON_RETRYABLE_FAILURE -> {
                        suppressUntil = clock() + nonRetryableCooldownMs
                        return
                    }
                    UpdateCheckOutcome.TRANSIENT_FAILURE -> Unit
                }
            }
        } finally { running.unlock() }
    }

    companion object {
        /** 408 may pass on retry; every other 4xx is terminal for this session. */
        fun outcomeForHttp(code: Int): UpdateCheckOutcome =
            if (code == 408 || code >= 500) UpdateCheckOutcome.TRANSIENT_FAILURE
            else UpdateCheckOutcome.NON_RETRYABLE_FAILURE
    }
}
