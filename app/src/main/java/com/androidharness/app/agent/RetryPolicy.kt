package com.androidharness.app.agent

import com.androidharness.app.llm.ApiException
import com.androidharness.app.llm.MetaCacheOrigin
import com.androidharness.app.llm.ProviderTls
import java.io.IOException

/**
 * Decides which provider failures are worth retrying and how long to wait.
 * Transient conditions only, rate limits, server overload, network drops.
 * Permanent errors (bad request, auth, not found) surface to the user at once.
 */
internal object RetryPolicy {
    const val MAX_RETRIES = 3

    /**
     * Retries after a failure that may already have been processed and billed
     * (stall after long silence, gateway 502/503/504, dropped connection,
     * timeout) are capped at one resend. Providers do not document billing
     * on failed or timed-out requests, and resending a huge context three
     * more times can multiply the input bill for one turn. A 429 is a
     * rejection before inference, so it keeps the full retry budget.
     * Generic 400s never retry, see [isRetryable].
     */
    const val MAX_RISKY_RETRIES = 1

    /** Hard cap on total sends for one turn across retries and fallback hops. */
    const val MAX_TOTAL_SENDS = 10

    /** Meta reserves max output against TPM; cap the reservation. */
    const val META_MAX_OUTPUT_TOKENS = 65_536

    enum class BillingRisk { NONE, POSSIBLE_DUPLICATE }

    /** NVIDIA-style pre-inference safety screening outage: transient, not a content verdict. */
    fun isSafetyScreeningUnavailable(message: String?, code: Int? = null): Boolean =
        (code == null || code == 503) && message != null &&
            Regex("content safety screening.*temporarily unavailable|safety screening.*unavailable", RegexOption.IGNORE_CASE)
                .containsMatchIn(message)

    fun billingRisk(cause: Throwable?, message: String?, code: Int? = null): BillingRisk {
        if (isSafetyScreeningUnavailable(message, code)) return BillingRisk.NONE
        if (code != null) return if (code == 408 || code in 500..599) BillingRisk.POSSIBLE_DUPLICATE else BillingRisk.NONE
        var c = cause
        while (c != null) {
            if (c is ApiException) return billingRisk(null, message, c.code)
            if (c is IOException) return BillingRisk.POSSIBLE_DUPLICATE
            c = c.cause
        }
        val m = message.orEmpty()
        return if (m.contains("stalled - no data received", ignoreCase = true) ||
            m.contains("timed out", ignoreCase = true) || m.contains("timeout", ignoreCase = true) ||
            m.contains("connection reset", ignoreCase = true) || m.contains("socket closed", ignoreCase = true)
        ) BillingRisk.POSSIBLE_DUPLICATE else BillingRisk.NONE
    }

    /** Retry budget for one failure, never above [requested]. */
    fun maxRetries(cause: Throwable?, message: String?, code: Int? = null, requested: Int = MAX_RETRIES): Int {
        if (!isRetryable(cause, message, code)) return 0
        val cap = if (billingRisk(cause, message, code) == BillingRisk.POSSIBLE_DUPLICATE) MAX_RISKY_RETRIES else MAX_RETRIES
        return minOf(requested, cap).coerceAtLeast(0)
    }

    /** Exact Meta origin only: https, api.meta.ai, port 443, path /v1. */
    fun isMetaOrigin(baseUrl: String): Boolean = MetaCacheOrigin.isMeta(baseUrl)

    /** Output reservation cap for Meta TPM protection; other providers unchanged. */
    fun cappedOutputTokens(baseUrl: String, requested: Int): Int =
        if (isMetaOrigin(baseUrl)) minOf(requested, META_MAX_OUTPUT_TOKENS) else requested

    private const val BASE_DELAY_MS = 1_000L

    private val TRANSIENT_MESSAGE = Regex(
        "overloaded|rate.?limit|timeout|timed out|temporarily|try again|" +
            "connection reset|connection refused|ECONNRESET|socket closed|JSON error injected into SSE stream",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Faults scoped to the API key/account, not the connection: another saved
     * key may succeed where this one was rejected or limited. Retries after
     * these must NOT pin the rejected key (pinning exists to protect the
     * prompt cache on transient network drops, where the key is innocent).
     * Mirrors RotatingKeyProvider's within-attempt failover set.
     */
    fun keyScopedFault(code: Int?, errorCode: String?): Boolean =
        // Policy blocks are not key faults to fail over from: another
        // key must not receive the identical filtered payload.
        !com.androidharness.app.llm.PolicyBlock.isPolicyCode(errorCode) &&
            !com.androidharness.app.llm.PolicyBlock.isUserBlockedCode(errorCode) &&
            (code in setOf(401, 402, 403, 429) ||
            errorCode?.lowercase() in setOf(
                "rate_limit_exceeded", "rate_limit_error", "insufficient_quota",
                "quota_exceeded", "resource_exhausted", "credit_balance_too_low",
            ))

    /** HTTP codes worth another attempt: request timeout, rate limit, server errors. */
    fun isRetryableCode(code: Int): Boolean =
        code == 408 || code == 429 || code in 500..599

    /**
     * Classifies a failure from its (optional) thrown cause and (optional)
     * in-stream message. [ApiException] is checked before [IOException]
     * because it subclasses it, an HTTP 400 must not retry even though it
     * arrives as an IOException. An explicit in-stream [code] also takes
     * precedence over message-based guesses.
     */
    fun isRetryable(cause: Throwable?, message: String?, code: Int? = null): Boolean {
        // A content-policy block is never retryable as-is, whatever
        // transient wording ("try again") the provider wrapped it in:
        // resending bills the full input and repeated violations
        // restrict the API key (403 user_blocked).
        if (com.androidharness.app.llm.PolicyBlock.isPolicyText(message)) return false
        if (isSafetyScreeningUnavailable(message, code)) return true
        if (code != null) return isRetryableCode(code)
        var ioFailure = false
        var c = cause
        while (c != null) {
            if (c is ApiException) return isRetryableCode(c.code)
            if (c is IOException) ioFailure = true
            c = c.cause
        }
        // A certificate verdict (untrusted CA, host name mismatch, expired or
        // not-yet-valid certificate) cannot change between two attempts made
        // seconds apart, so retrying only delays the explanation.
        if (ProviderTls.verdict(cause, message) != null) return false
        if (ioFailure) return true
        return message != null && TRANSIENT_MESSAGE.containsMatchIn(message)
    }

    /**
     * Harness's free models share Kilo's anonymous gateway, which throttles in
     * short windows. Three quick retries over about 7 seconds rarely outlast
     * the window, so a "temporarily limited" reply gets more, slower attempts
     * (about a minute in all) before the run stops and asks the user.
     */
    const val FREE_RATE_RETRIES = 6
    private val FREE_RATE_DELAYS_MS = longArrayOf(2_000, 4_000, 8_000, 12_000, 15_000, 20_000)
    private const val MAX_FREE_RATE_DELAY_MS = 30_000L

    /** Waits at least as long as the gateway asked, capped so one reply cannot park the run. */
    fun freeRateDelayMs(attempt: Int, retryAfterSeconds: Long?): Long {
        val planned = FREE_RATE_DELAYS_MS[(attempt - 1).coerceIn(0, FREE_RATE_DELAYS_MS.lastIndex)]
        val asked = retryAfterSeconds?.takeIf { it > 0 }?.let { minOf(it, MAX_FREE_RATE_DELAY_MS / 1_000) * 1_000 } ?: 0
        return maxOf(planned, asked)
    }

    fun safetyScreeningDelayMs(attempt: Int): Long =
        longArrayOf(2_000, 5_000, 10_000)[(attempt - 1).coerceIn(0, 2)]

    /** Exponential backoff 1s / 2s / 4s with +/-30% jitter. [attempt] is 1-based. */
    fun delayMs(attempt: Int): Long {
        val exp = (attempt - 1).coerceIn(0, 4)
        val base = BASE_DELAY_MS shl exp
        val jitter = (base * 0.3 * (Math.random() * 2 - 1)).toLong()
        return base + jitter
    }
}
