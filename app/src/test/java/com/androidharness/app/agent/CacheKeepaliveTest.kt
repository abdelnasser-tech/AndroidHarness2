package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.MetaReasoningSummary
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.OpenAiCompatProvider
import com.androidharness.app.llm.OpenAiResponsesProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheKeepaliveTest {
    private fun config(
        model: String = "muse-ember-1.1",
        type: ProviderType = ProviderType.OPENAI_COMPAT,
        baseUrl: String = "https://api.meta.ai/v1",
    ) = ProviderConfig("meta", "Meta", type, baseUrl, model)

    @Test
    fun `economics gates to large exact Meta Ember only`() {
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183)
        assertTrue(economics != null)
        assertEquals(0.001700366, economics!!.cachedPingCostUsd, 0.0000001)
        assertTrue(economics.breakEvenPings > 30.0)
        assertNull(CacheKeepalivePolicy.economics("muse-ember-1.1", 99_999))
        assertNull(CacheKeepalivePolicy.economics("muse-spark-1.3", 850_183))
        assertNull(CacheKeepalivePolicy.economics("muse-wonder-1.0", 850_183))
        assertNull(CacheKeepalivePolicy.economics("unknown-model", 850_183))
        assertTrue(CacheKeepalivePolicy.eligible(config(), 850_183))
        assertFalse(CacheKeepalivePolicy.eligible(config(baseUrl = "https://api.meta.ai.evil.example/v1"), 850_183))
        assertFalse(CacheKeepalivePolicy.eligible(config(type = ProviderType.ANTHROPIC), 850_183))
    }

    @Test
    fun `interval ping duration and cost caps are bounded`() {
        assertEquals(10, CacheKeepalivePolicy.intervalMinutes(31))
        assertEquals(10, CacheKeepalivePolicy.intervalMinutes(10))
        assertEquals(25, CacheKeepalivePolicy.intervalMinutes(25))
        assertEquals(24, CacheKeepalivePolicy.maxPings(99))
        assertTrue(CacheKeepalivePolicy.shouldContinue(11, 12, 0L, 1_000L, 0.02, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(12, 12, 0L, 1_000L, 0.02, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(1, 12, 0L, CacheKeepalivePolicy.MAX_DURATION_MS, 0.0, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(1, 12, 0L, 1_000L, 0.049, 0.002))
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183)!!
        assertEquals(0.0433, CacheKeepalivePolicy.maxTotalCostUsd(economics), 0.0002)
    }

    @Test
    fun `tiny tail rides after exact stable prefix and final assistant`() {
        val captured = listOf(
            ChatMessage(Role.USER, "first", id = "u1"),
            ChatMessage(Role.USER, "volatile", ephemeral = true),
        )
        val out = cacheKeepaliveMessages(
            captured,
            listOf(ChatMessage(Role.ASSISTANT, "final", id = "a1")),
        )
        assertEquals(listOf("first", "final", "Cache keepalive. Reply OK. Do not call tools."), out.map { it.text })
        assertTrue(out.last().ephemeral)
        assertEquals(captured.size, 2)
    }

    @Test
    fun `keepalive options keep main routing key but record keepalive class`() {
        val options = cacheKeepaliveOptions(
            RequestOptions(cacheClass = "main", maxOutputTokens = 32_768, thinking = ThinkingLevel.MAX),
            MetaReasoningSummary.DETAILED,
        )
        assertEquals("keepalive", options.cacheClass)
        assertEquals("main", options.cacheRoutingClass)
        assertEquals(128, options.maxOutputTokens)
        assertEquals(ThinkingLevel.OFF, options.thinking)
        assertEquals("keepalive", CacheDiagnostics(cacheClass = "keepalive").sanitized().cacheClass)
    }

    @Test
    fun `chat body reuses main key tools order retention and safety identifier`() {
        val provider = OpenAiCompatProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
        val tools = listOf(
            ToolSchema("zeta", "z", Json.parseToJsonElement("{}").jsonObject),
            ToolSchema("alpha", "a", Json.parseToJsonElement("{}").jsonObject),
        )
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        val main = provider.buildRequestBody(config(), "system", messages, tools, RequestOptions())
        val keepalive = provider.buildRequestBody(
            config(),
            "system",
            messages + ChatMessage(Role.USER, "Cache keepalive. Reply OK. Do not call tools.", ephemeral = true),
            tools,
            cacheKeepaliveOptions(RequestOptions(), MetaReasoningSummary.DETAILED),
        )
        assertEquals(main["prompt_cache_key"], keepalive["prompt_cache_key"])
        assertEquals("24h", keepalive["prompt_cache_retention"]!!.jsonPrimitive.content)
        assertEquals(main["safety_identifier"], keepalive["safety_identifier"])
        assertEquals(
            listOf("zeta", "alpha"),
            keepalive["tools"]!!.jsonArray.map {
                it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
            },
        )
        assertNull(keepalive["tool_choice"])
    }

    @Test
    fun `meta responses summary setting is detailed by default and selectable`() {
        val provider = OpenAiResponsesProvider(OkHttpClient(), ProviderFactory.json)
        val meta = config(type = ProviderType.OPENAI_RESPONSES)
        fun summary(options: RequestOptions) = provider.buildRequestBody(
            meta,
            "system",
            listOf(ChatMessage(Role.USER, "hi")),
            emptyList(),
            options,
        )["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content
        assertEquals("detailed", summary(RequestOptions(thinking = ThinkingLevel.MAX)))
        assertEquals(
            "concise",
            summary(
                RequestOptions(
                    thinking = ThinkingLevel.MAX,
                    metaReasoningSummary = MetaReasoningSummary.CONCISE,
                ),
            ),
        )
        val nonMeta = provider.buildRequestBody(
            config(type = ProviderType.OPENAI_RESPONSES, baseUrl = "https://api.openai.com/v1", model = "gpt-5.6"),
            "system",
            listOf(ChatMessage(Role.USER, "hi")),
            emptyList(),
            RequestOptions(thinking = ThinkingLevel.HIGH),
        )
        assertEquals("auto", nonMeta["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }
}
