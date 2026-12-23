package com.androidharness.app.agent

import com.androidharness.app.llm.ApiException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RetryPolicyTest {

    @Test
    fun `key scoped faults fail over instead of pinning`() {
        for (code in listOf(401, 402, 403, 429)) assertTrue("$code", RetryPolicy.keyScopedFault(code, null))
        assertTrue(RetryPolicy.keyScopedFault(null, "insufficient_quota"))
        assertTrue(RetryPolicy.keyScopedFault(400, "Rate_Limit_Exceeded"))
        // Transient network/server faults keep the pin for cache locality.
        for (code in listOf(408, 500, 502, 503)) assertFalse("$code", RetryPolicy.keyScopedFault(code, null))
        assertFalse(RetryPolicy.keyScopedFault(null, null))
        assertFalse(RetryPolicy.keyScopedFault(null, "overloaded_error"))
    }

    @Test
    fun `parallel read exclusions cover shared state writers`() {
        val excluded = AgentEngine.PARALLEL_READ_EXCLUSIONS
        for (name in listOf("codegraph_sync", "lsp", "offer_code_handoff", "ask_user"))
            assertTrue(name, name in excluded)
        for (name in listOf("read_file", "grep", "web_search", "skill_view"))
            assertFalse(name, name in excluded)
    }

    @Test
    fun `http retryable codes`() {
        assertTrue(RetryPolicy.isRetryableCode(408))
        assertTrue(RetryPolicy.isRetryableCode(429))
        assertTrue(RetryPolicy.isRetryableCode(500))
        assertTrue(RetryPolicy.isRetryableCode(502))
        assertTrue(RetryPolicy.isRetryableCode(503))
        assertTrue(RetryPolicy.isRetryableCode(599))
        assertFalse(RetryPolicy.isRetryableCode(400))
        assertFalse(RetryPolicy.isRetryableCode(401))
        assertFalse(RetryPolicy.isRetryableCode(403))
        assertFalse(RetryPolicy.isRetryableCode(404))
        assertFalse(RetryPolicy.isRetryableCode(422))
    }

    @Test
    fun `api exception classifies by code`() {
        assertTrue(RetryPolicy.isRetryable(ApiException(429, "rate limit"), null))
        assertFalse(RetryPolicy.isRetryable(ApiException(400, "bad request"), null))
    }

    @Test
    fun `message-only http-4xx text does not match transient regex`() {
        // No typed cause available (flattened message): must not retry.
        assertFalse(RetryPolicy.isRetryable(null, "HTTP 400: invalid request"))
        assertFalse(RetryPolicy.isRetryable(null, "HTTP 401: unauthorized"))
    }

    @Test
    fun `plain io exception is retryable`() {
        assertTrue(RetryPolicy.isRetryable(IOException("Connection reset by peer"), null))
        assertTrue(RetryPolicy.isRetryable(null, "Connection reset by peer"))
    }

    @Test
    fun `wrapped io exception is retryable`() {
        val wrapped = RuntimeException("stream failed", IOException("socket closed"))
        assertTrue(RetryPolicy.isRetryable(wrapped, "stream failed"))
    }

    @Test
    fun `wrapped api exception classifies by code not wrapper`() {
        val wrapped = RuntimeException("request failed", ApiException(500, "boom"))
        assertTrue(RetryPolicy.isRetryable(wrapped, null))
        val wrapped400 = RuntimeException("request failed", ApiException(400, "nope"))
        assertFalse(RetryPolicy.isRetryable(wrapped400, null))
    }

    @Test
    fun `certificate verdicts are not retried`() {
        // #169: retrying an untrusted or mismatched certificate cannot help;
        // the user has to fix the trust anchor or the base URL.
        val untrusted = javax.net.ssl.SSLHandshakeException(
            "java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.",
        )
        assertFalse(RetryPolicy.isRetryable(untrusted, untrusted.message))
        assertFalse(
            RetryPolicy.isRetryable(
                null,
                "SSL handshake failed: Hostname api.example.com not verified:\n    certificate: CN=other",
            ),
        )
        // Plain network failures still retry.
        assertTrue(RetryPolicy.isRetryable(IOException("Connection reset by peer"), null))
    }

    @Test
    fun `transient in-stream messages are retryable`() {
        assertTrue(RetryPolicy.isRetryable(null, "The server is overloaded"))
        assertTrue(RetryPolicy.isRetryable(null, "Rate limit exceeded"))
        assertTrue(RetryPolicy.isRetryable(null, "Request timed out"))
    }

    @Test
    fun `permanent in-stream messages are not retryable`() {
        assertFalse(RetryPolicy.isRetryable(null, "Invalid API key provided"))
        assertFalse(RetryPolicy.isRetryable(null, "model not found"))
        assertFalse(RetryPolicy.isRetryable(null, null))
    }

    @Test
    fun `generic 400 never retries even with timeout wording`() {
        assertEquals(0, RetryPolicy.maxRetries(ApiException(400, "timeout"), null))
        assertEquals(0, RetryPolicy.maxRetries(null, "timeout", code = 400))
    }

    @Test
    fun `risky failures get one resend, 429 keeps full budget`() {
        assertEquals(1, RetryPolicy.maxRetries(null, "gateway", code = 503))
        assertEquals(1, RetryPolicy.maxRetries(null, "gateway", code = 504))
        assertEquals(1, RetryPolicy.maxRetries(IOException("socket closed"), null))
        assertEquals(1, RetryPolicy.maxRetries(null,
            "Stream stalled - no data received for 15 min (timed out)"))
        assertEquals(RetryPolicy.MAX_RETRIES, RetryPolicy.maxRetries(null, "rate limit", code = 429))
        assertEquals(1, RetryPolicy.maxRetries(null, "overloaded", code = 503, requested = 5))
        assertEquals(0, RetryPolicy.maxRetries(null, "overloaded", code = 503, requested = 0))
    }

    @Test
    fun `meta output cap exact origin only`() {
        assertEquals(65_536, RetryPolicy.cappedOutputTokens("https://api.meta.ai/v1", 524_288))
        assertEquals(8_192, RetryPolicy.cappedOutputTokens("https://api.meta.ai/v1/", 8_192))
        assertEquals(524_288, RetryPolicy.cappedOutputTokens("http://api.meta.ai/v1", 524_288))
        assertEquals(524_288, RetryPolicy.cappedOutputTokens("https://api.meta.ai.evil.com/v1", 524_288))
        assertEquals(524_288, RetryPolicy.cappedOutputTokens("https://api.openai.com/v1", 524_288))
    }

    @Test
    fun `backoff grows exponentially within bounds`() {
        val d1 = RetryPolicy.delayMs(1)
        val d2 = RetryPolicy.delayMs(2)
        val d3 = RetryPolicy.delayMs(3)
        // 1s, 2s, 4s bases each ±30% jitter.
        assertTrue(d1 in 700..1300)
        assertTrue(d2 in 1400..2600)
        assertTrue(d3 in 2800..5200)
        assertEquals(3, RetryPolicy.MAX_RETRIES)
    }

    @Test fun safetyScreening503RetriesBoundedSameModel() {
        val msg = "HTTP 503: Content safety screening is temporarily unavailable. Please try again later."
        assertTrue(RetryPolicy.isSafetyScreeningUnavailable(msg, 503))
        assertTrue(RetryPolicy.isRetryable(null, msg, 503))
        assertEquals(RetryPolicy.BillingRisk.NONE, RetryPolicy.billingRisk(null, msg, 503))
        assertEquals(3, RetryPolicy.maxRetries(null, msg, 503))
        assertEquals(2_000L, RetryPolicy.safetyScreeningDelayMs(1))
        assertEquals(10_000L, RetryPolicy.safetyScreeningDelayMs(3))
        assertFalse(RetryPolicy.isSafetyScreeningUnavailable("Content blocked by safety screening", 400))
    }
}
