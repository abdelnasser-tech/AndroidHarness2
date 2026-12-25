package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.AnthropicProvider
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KeepalivePingRetryTest {
    private fun pingOptions() = cacheKeepaliveOptions(
        RequestOptions(
            maxOutputTokens = 32_768,
            cacheKey = "session-1",
            cacheClass = "main",
            temperature = 0.7,
        ))

    private fun failure(
        message: String, code: Int? = 400, errorCode: String? = null,
    ) = StreamEvent.Failure(message, code, errorCode)

    private fun retry(
        decision: KeepalivePingRetryDecision,
    ): KeepalivePingRetryDecision.Retry {
        assertTrue("expected Retry, was $decision",
            decision is KeepalivePingRetryDecision.Retry)
        return decision as KeepalivePingRetryDecision.Retry
    }

    private fun noRetryReason(decision: KeepalivePingRetryDecision): String {
        assertTrue("expected NoRetry, was $decision",
            decision is KeepalivePingRetryDecision.NoRetry)
        return (decision as KeepalivePingRetryDecision.NoRetry).reason
    }

    @Before
    fun setUp() {
        clearKeepalivePingShapesForTest()
        PromptCachePolicy.clearDowngradesForTest()
    }

    @After
    fun tearDown() {
        clearKeepalivePingShapesForTest()
        PromptCachePolicy.clearDowngradesForTest()
    }

    @Test
    fun `retention field rejection drops only retention strip level`() {
        val current = pingOptions()
        val decision = retry(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"Unknown parameter: prompt_cache_retention","param":"prompt_cache_retention"}}"""),
            current, fallbacksUsed = 0, usageReceived = false))
        assertEquals("dropRetention", decision.label)
        assertEquals(1, decision.options.cacheStrip)
        // Prefix-deciding fields are untouched.
        assertEquals(current.cacheKey, decision.options.cacheKey)
        assertEquals(current.cacheRoutingClass, decision.options.cacheRoutingClass)
        assertEquals(current.temperature, decision.options.temperature)
        assertEquals(current.maxOutputTokens, decision.options.maxOutputTokens)
    }

    @Test
    fun `cache key and safety rejection strips to level 2`() {
        for (field in listOf("prompt_cache_key", "safety_identifier")) {
            val decision = retry(classifyKeepalivePingFailure(
                failure("unsupported parameter $field"),
                pingOptions(), fallbacksUsed = 0, usageReceived = false))
            assertEquals(field, 2, decision.options.cacheStrip)
        }
    }

    @Test
    fun `reasoning summary rejection strips to level 3`() {
        val decision = retry(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"reasoning.summary is not supported","param":"reasoning.summary"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false))
        assertEquals("dropReasoningSummary", decision.label)
        assertEquals(3, decision.options.cacheStrip)
    }

    @Test
    fun `metadata rejection strips safety identity and anthropic wire drops it`() {
        val decision = retry(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"Unknown field metadata","param":"metadata"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false, maxStrip = 2))
        assertEquals("dropSafetyMetadata", decision.label)
        assertEquals(2, decision.options.cacheStrip)

        val provider = AnthropicProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
        val config = ProviderConfig(
            "a", "A", ProviderType.ANTHROPIC,
            "https://api.anthropic.com", "claude-sonnet-4-6")
        val messages = listOf(ChatMessage(role = Role.USER, text = "hi"))
        val withMetadata = provider.buildRequestBody(
            config, "system", messages, emptyList(), RequestOptions(cacheStrip = 0))
        val dropped = provider.buildRequestBody(
            config, "system", messages, emptyList(), RequestOptions(cacheStrip = 2))
        assertTrue(withMetadata.containsKey("metadata"))
        assertFalse(dropped.containsKey("metadata"))
        // Everything prefix-shaped is identical; only metadata left.
        assertEquals(withMetadata["system"], dropped["system"])
        assertEquals(withMetadata["messages"], dropped["messages"])
        assertEquals(withMetadata["model"], dropped["model"])
    }

    @Test
    fun `temperature rejection drops only temperature`() {
        val decision = retry(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"temperature is not supported","param":"temperature"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false))
        assertEquals("dropTemperature", decision.label)
        assertNull(decision.options.temperature)
        assertEquals(0, decision.options.cacheStrip)
    }

    @Test
    fun `max output too small retries with parsed minimum`() {
        val decision = retry(classifyKeepalivePingFailure(
            failure("max_output_tokens must be at least 16 when reasoning is enabled"),
            pingOptions(), fallbacksUsed = 0, usageReceived = false))
        assertEquals(16, decision.options.maxOutputTokens)
        assertEquals(0, decision.options.cacheStrip)
    }

    @Test
    fun `max output conflict without a number raises to bounded default`() {
        val decision = retry(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"reasoning tokens exceed max_output_tokens","param":"max_output_tokens"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false))
        assertEquals(16, decision.options.maxOutputTokens)
    }

    @Test
    fun `parsed minimum past spend bound is not retried`() {
        assertEquals("correctedOutputExceedsSpendBound", noRetryReason(
            classifyKeepalivePingFailure(
                failure("max_output_tokens must be at least 4096"),
                pingOptions(), fallbacksUsed = 0, usageReceived = false)))
    }

    @Test
    fun `thinking off rejection steps to minimal with bounded output`() {
        val decision = retry(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"reasoning effort none is not supported for this model","param":"reasoning.effort"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false))
        assertEquals(ThinkingLevel.MINIMAL, decision.options.thinking)
        assertFalse(decision.options.forceThinkingOff)
        assertEquals(16, decision.options.maxOutputTokens)
        assertEquals(0, decision.options.cacheStrip)
    }

    @Test
    fun `auth quota and model not found never retry`() {
        val cases = listOf(
            failure("invalid api key", code = 401) to "auth",
            failure("""{"error":{"code":"invalid_api_key","message":"bad key"}}""") to "auth",
            failure("insufficient_quota: billing limit", code = 429) to "quotaOrRateLimit",
            failure("""{"error":{"message":"quota exceeded for prompt_cache_retention"}}""")
                to "quotaOrRateLimit",
            failure("model muse-x not found", code = 404) to "modelNotFound",
            failure("""{"error":{"code":"model_not_found","message":"no such model"}}""")
                to "modelNotFound",
        )
        for ((event, reason) in cases) {
            assertEquals(reason, noRetryReason(classifyKeepalivePingFailure(
                event, pingOptions(), fallbacksUsed = 0, usageReceived = false)))
        }
    }

    @Test
    fun `content policy overflow prefix param and non-400 never retry`() {
        assertEquals("contentPolicy", noRetryReason(classifyKeepalivePingFailure(
            failure("content_policy_violation", errorCode = "content_policy_violation"),
            pingOptions(), fallbacksUsed = 0, usageReceived = false)))
        assertEquals("contextOverflow", noRetryReason(classifyKeepalivePingFailure(
            failure("maximum context length exceeded"),
            pingOptions(), fallbacksUsed = 0, usageReceived = false)))
        assertEquals("prefixParamRejected", noRetryReason(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"tools invalid","param":"tools"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false)))
        assertEquals("notHttp400", noRetryReason(classifyKeepalivePingFailure(
            failure("HTTP 500 boom", code = 500),
            pingOptions(), fallbacksUsed = 0, usageReceived = false)))
        assertEquals("unknownParam", noRetryReason(classifyKeepalivePingFailure(
            failure("""{"error":{"message":"unknown","param":"frobnicate"}}"""),
            pingOptions(), fallbacksUsed = 0, usageReceived = false)))
    }

    @Test
    fun `generic unnamed 400 strips one level at a time`() {
        val first = retry(classifyKeepalivePingFailure(
            failure("The request contains invalid parameters"),
            pingOptions(), fallbacksUsed = 0, usageReceived = false))
        assertEquals(1, first.options.cacheStrip)
        val second = retry(classifyKeepalivePingFailure(
            failure("The request contains invalid parameters"),
            first.options, fallbacksUsed = 1, usageReceived = false))
        assertEquals(2, second.options.cacheStrip)
    }

    @Test
    fun `fallback bound is two and usage vetoes any retry`() {
        assertEquals("fallbackBoundReached", noRetryReason(
            classifyKeepalivePingFailure(
                failure("unknown parameter prompt_cache_retention"),
                pingOptions(),
                fallbacksUsed = MAX_KEEPALIVE_PING_FALLBACKS,
                usageReceived = false)))
        assertEquals("usageAlreadyBilled", noRetryReason(
            classifyKeepalivePingFailure(
                failure("unknown parameter prompt_cache_retention"),
                pingOptions(), fallbacksUsed = 0, usageReceived = true)))
        // A field already dropped is not retried again.
        assertEquals("fieldAlreadyDropped", noRetryReason(
            classifyKeepalivePingFailure(
                failure("unknown parameter prompt_cache_retention"),
                pingOptions().copy(cacheStrip = 1),
                fallbacksUsed = 0, usageReceived = false)))
    }

    @Test
    fun `successful fallback shape is remembered and applied first next ping`() {
        val initial = pingOptions()
        val accepted = initial.copy(
            cacheStrip = 2, maxOutputTokens = 16, temperature = null)
        val shape = KeepalivePingShape.fromFallback(initial, accepted)
        assertEquals(2, shape.cacheStrip)
        assertEquals(16, shape.maxOutputTokens)
        assertTrue(shape.temperatureOff)

        rememberKeepalivePingShape(
            "muse-ember-1.1", "responses", "https://api.meta.ai/v1", shape)
        val remembered = rememberedKeepalivePingShape(
            "muse-ember-1.1", "responses", "https://api.meta.ai/v1")
        assertEquals(shape, remembered)
        // Strip also landed in the shared downgrade registry.
        assertEquals(2, PromptCachePolicy.downgradeLevel(
            "muse-ember-1.1", "responses", "https://api.meta.ai/v1"))

        val nextPing = remembered!!.applyTo(pingOptions())
        assertEquals(2, nextPing.cacheStrip)
        assertEquals(16, nextPing.maxOutputTokens)
        assertNull(nextPing.temperature)
        // Prefix-deciding fields still come from the capture.
        assertEquals(initial.cacheKey, nextPing.cacheKey)
        assertEquals(initial.cacheRoutingClass, nextPing.cacheRoutingClass)
    }

    @Test
    fun `remembered shape expires with downgrade ttl and merges deeper`() {
        val shape = KeepalivePingShape(cacheStrip = 1)
        rememberKeepalivePingShape(
            "m", "chat", "https://api.meta.ai/v1", shape, nowMs = 1_000L)
        assertNull(rememberedKeepalivePingShape(
            "m", "chat", "https://api.meta.ai/v1",
            nowMs = 1_000L + PromptCachePolicy.DOWNGRADE_TTL_MS + 1L))
        rememberKeepalivePingShape(
            "m", "chat", "https://api.meta.ai/v1",
            KeepalivePingShape(cacheStrip = 3, maxOutputTokens = 16),
            nowMs = 2_000L)
        rememberKeepalivePingShape(
            "m", "chat", "https://api.meta.ai/v1",
            KeepalivePingShape(cacheStrip = 1), nowMs = 3_000L)
        val merged = rememberedKeepalivePingShape(
            "m", "chat", "https://api.meta.ai/v1", nowMs = 3_000L)
        assertEquals(3, merged!!.cacheStrip)
        assertEquals(16, merged.maxOutputTokens)
    }

    @Test
    fun `max strip by wire family`() {
        assertEquals(3, keepalivePingMaxStrip(
            ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1"))
        assertEquals(2, keepalivePingMaxStrip(
            ProviderType.OPENAI_RESPONSES, "https://api.openai.com/v1"))
        assertEquals(2, keepalivePingMaxStrip(
            ProviderType.ANTHROPIC, "https://api.anthropic.com"))
        assertEquals(0, keepalivePingMaxStrip(
            ProviderType.OPENAI_COMPAT, "https://gateway.example.com/v1"))
    }
}
