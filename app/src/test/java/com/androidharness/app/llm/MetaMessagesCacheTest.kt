package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Test

/**
 * Meta Messages (Anthropic wire) cache safety: cache_control breakpoints
 * with the only supported TTL (5m), and never the OpenAI-wire fields
 * prompt_cache_key / prompt_cache_retention, which Meta rejects as unknown
 * top-level fields on this endpoint.
 */
class MetaMessagesCacheTest {

    private val provider = AnthropicProvider(
        client = okhttp3.OkHttpClient(),
        json = Json { ignoreUnknownKeys = true },
    )

    private fun config(baseUrl: String, model: String = "muse-ember-1.1") =
        ProviderConfig("meta", "Meta", ProviderType.ANTHROPIC, baseUrl, model)

    private fun body(
        baseUrl: String,
        cacheKey: String? = "session-123",
        system: String = "You are helpful.",
        messages: List<ChatMessage> = listOf(
            ChatMessage(role = Role.USER, text = "first question"),
            ChatMessage(role = Role.ASSISTANT, text = "first answer"),
            ChatMessage(role = Role.USER, text = "second question"),
        ),
        tools: List<ToolSchema> = listOf(
            ToolSchema("read_file", "Read a file", buildJsonObject {
                put("type", "object")
            }),
        ),
    ): JsonObject = provider.buildRequestBody(
        config(baseUrl), system, messages, tools,
        RequestOptions(cacheKey = cacheKey),
    )

    private fun cacheControls(element: JsonElement): List<JsonObject> = when (element) {
        is JsonObject -> listOfNotNull(element["cache_control"]?.jsonObject) +
            element.values.flatMap(::cacheControls)
        is JsonArray -> element.flatMap(::cacheControls)
        else -> emptyList()
    }

    @Test
    fun `meta messages body has no openai cache fields and only 5m breakpoints`() {
        for (baseUrl in listOf("https://api.meta.ai", "https://api.meta.ai/", "https://api.meta.ai/v1")) {
            val body = body(baseUrl)
            assertFalse(baseUrl, body.containsKey("prompt_cache_key"))
            assertFalse(baseUrl, body.containsKey("prompt_cache_retention"))
            assertFalse(baseUrl, body.containsKey("safety_identifier"))
            assertFalse(baseUrl, body.containsKey("user"))
            val controls = cacheControls(body)
            assertTrue(baseUrl, controls.isNotEmpty())
            assertTrue(baseUrl, controls.size <= 4)
            controls.forEach { control ->
                assertEquals(baseUrl, "ephemeral", control["type"]!!.jsonPrimitive.content)
                assertEquals(baseUrl, "5m", control["ttl"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `meta messages breakpoints are not suppressed by claude minimums`() {
        // Short system, one small tool, short history: far below the 4096
        // token unknown-model Anthropic minimum, but Meta documents no
        // minimum, so system, tool, anchor, and rolling markers all land.
        val controls = cacheControls(body("https://api.meta.ai"))
        assertEquals(4, controls.size)
    }

    @Test
    fun `meta metadata user id is stable safety identifier not session key`() {
        val first = body("https://api.meta.ai", cacheKey = "session-aaa")
        val second = body("https://api.meta.ai", cacheKey = "session-bbb")
        val noKey = body("https://api.meta.ai", cacheKey = null)
        val ids = listOf(first, second, noKey).map {
            it["metadata"]!!.jsonObject["user_id"]!!.jsonPrimitive.content
        }
        assertEquals(List(3) { PromptCachePolicy.safetyIdentifier }, ids)
        assertFalse(ids.first().contains("session"))
    }

    @Test
    fun `exact anthropic origin metadata is safety hash and ttl behavior unchanged`() {
        val body = provider.buildRequestBody(
            ProviderConfig("a", "A", ProviderType.ANTHROPIC,
                "https://api.anthropic.com", "claude-sonnet-4-6"),
            "system ".repeat(2_000),
            listOf(
                ChatMessage(role = Role.USER, text = "first ".repeat(500)),
                ChatMessage(role = Role.USER, text = "second ".repeat(500)),
            ),
            emptyList(),
            RequestOptions(cacheKey = "session-xyz"),
        )
        // metadata.user_id is the per-install safety hash on this wire too,
        // never the session id.
        assertEquals(PromptCachePolicy.safetyIdentifier,
            body["metadata"]!!.jsonObject["user_id"]!!.jsonPrimitive.content)
        val ttls = cacheControls(body).map { it["ttl"]?.jsonPrimitive?.content }
        assertTrue(ttls.contains("1h"))
        assertFalse(ttls.contains("5m"))
    }

    @Test
    fun `anthropic wire gateways get no safety user id`() {
        for (baseUrl in listOf(
            "https://gateway.example.com",
            "https://gateway.example.com/v1",
            "http://api.anthropic.com",
            "https://api.anthropic.com:8443",
            "https://api.anthropic.com.example.com",
            "https://api.anthropic.com@evil.example.com",
            "https://sub.api.anthropic.com",
            "https://api.anthropic.com/custom",
            "http://api.meta.ai",
            "https://api.meta.ai:8443",
        )) {
            assertFalse(baseUrl, body(baseUrl).containsKey("metadata"))
            assertFalse(baseUrl, PromptCachePolicy.sendsSafetyUserId(baseUrl))
        }
        for (baseUrl in listOf(
            "https://api.anthropic.com",
            "https://api.anthropic.com/",
            "https://api.anthropic.com/v1",
            "https://api.anthropic.com:443",
            "https://api.meta.ai",
            "https://api.meta.ai/v1",
        )) {
            assertTrue(baseUrl, PromptCachePolicy.sendsSafetyUserId(baseUrl))
            assertEquals(baseUrl, PromptCachePolicy.safetyIdentifier,
                body(baseUrl)["metadata"]!!.jsonObject["user_id"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `meta messages origin table`() {
        listOf(
            "https://api.meta.ai",
            "https://api.meta.ai/",
            "https://api.meta.ai/v1",
            "https://api.meta.ai/v1/",
            "https://api.meta.ai:443",
            "  https://API.META.AI/v1  ",
        ).forEach { assertTrue(it, MetaCacheOrigin.isMetaMessages(it)) }
        listOf(
            "http://api.meta.ai",
            "https://api.meta.ai:8443",
            "https://api.meta.ai/v2",
            "https://api.meta.ai/v1/messages",
            "https://sub.api.meta.ai",
            "https://api.meta.ai.example.com",
            "https://api.meta.ai@gateway.example.com",
            "https://user:pass@api.meta.ai",
            "https://api.meta.ai?key=1",
            "https://api.meta.ai#frag",
            "https://gateway.example.com/api.meta.ai",
        ).forEach { assertFalse(it, MetaCacheOrigin.isMetaMessages(it)) }
    }

    @Test
    fun `meta messages urls canonicalize both base spellings`() {
        assertEquals("https://api.meta.ai/v1/messages",
            MetaCacheOrigin.messagesUrl("https://api.meta.ai"))
        assertEquals("https://api.meta.ai/v1/messages",
            MetaCacheOrigin.messagesUrl("https://api.meta.ai/v1/"))
        assertEquals("https://api.meta.ai/v1/models",
            MetaCacheOrigin.messagesModelsUrl("https://api.meta.ai/v1"))
        assertNull(MetaCacheOrigin.messagesUrl("https://api.anthropic.com"))
        val request = provider.buildRequest(
            config("https://api.meta.ai/v1"), "test-key",
            "{}".toRequestBody("application/json".toMediaType()), RequestOptions())
        assertEquals("https://api.meta.ai/v1/messages", request.url.toString())
    }

    @Test
    fun `cache field fallback and rotation guard scope`() {
        assertTrue(PromptCachePolicy.supportsMetaCacheFields(
            ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1"))
        assertTrue(PromptCachePolicy.supportsMetaCacheFields(
            ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1"))
        assertFalse(PromptCachePolicy.supportsMetaCacheFields(
            ProviderType.ANTHROPIC, "https://api.meta.ai/v1"))
        assertFalse(PromptCachePolicy.supportsMetaCacheFields(
            ProviderType.ANTHROPIC, "https://api.meta.ai"))
        assertFalse(PromptCachePolicy.supportsMetaCacheFields(
            ProviderType.GEMINI, "https://api.meta.ai/v1"))
        assertTrue(MetaCacheOrigin.rotationSuppressed("https://api.meta.ai", 2))
        assertTrue(MetaCacheOrigin.rotationSuppressed("https://api.meta.ai/v1", 2))
        assertFalse(MetaCacheOrigin.rotationSuppressed("https://api.meta.ai", 1))
        assertFalse(MetaCacheOrigin.rotationSuppressed("https://sub.api.meta.ai", 2))
    }

    @Test
    fun `meta model warnings apply on messages root base`() {
        assertNotNull(MetaCacheOrigin.modelWarning("https://api.meta.ai", "muse-ember-1.0"))
        assertNotNull(MetaCacheOrigin.modelWarning(
            "https://api.meta.ai", "muse-spark-1.3-contributor"))
        assertNull(MetaCacheOrigin.modelWarning("https://api.meta.ai", "muse-ember-1.1"))
        assertNull(MetaCacheOrigin.modelWarning("https://gateway.example.com", "muse-ember-1.0"))
    }


    @Test
    fun `broken tool pairing downgrades instead of sending unpaired blocks`() {
        val body = body(
            "https://api.meta.ai",
            messages = listOf(
                ChatMessage(role = Role.TOOL, text = "orphan result", toolCallId = "x"),
                ChatMessage(
                    role = Role.ASSISTANT, text = "checking",
                    toolCalls = listOf(com.androidharness.app.core.ToolCallData("a", "read_file", "{}")),
                ),
                ChatMessage(role = Role.USER, text = "next"),
            ),
        )
        val text = body["messages"].toString()
        assertFalse(text.contains("tool_result"))
        assertFalse(text.contains("tool_use"))
        assertTrue(text.contains("orphan result"))
    }

    @Test
    fun `native blocks replay only when tool use ids match the message`() {
        val cfg = config("https://api.anthropic.com", "claude-sonnet-4-6")
        fun assistantWithState(nativeId: String): ChatMessage {
            val message = ChatMessage(
                role = Role.ASSISTANT, text = "checking",
                toolCalls = listOf(com.androidharness.app.core.ToolCallData("a", "read_file", "{}")),
            )
            val state = com.androidharness.app.core.ProviderMessageState.of(
                cfg, "anthropic",
                listOf(buildJsonObject {
                    put("type", "tool_use"); put("id", nativeId); put("name", "read_file")
                    put("input", buildJsonObject {})
                }),
            ).boundTo(message)
            return message.copy(generation = com.androidharness.app.core.GenerationMetadata(state = state))
        }
        val matching = provider.serializeMessages(listOf(assistantWithState("a")), cfg).toString()
        assertTrue(matching.contains("\"id\":\"a\""))
        val stale = provider.serializeMessages(listOf(assistantWithState("stale")), cfg).toString()
        assertFalse(stale.contains("stale"))
        assertTrue(stale.contains("\"id\":\"a\""))
    }
}
