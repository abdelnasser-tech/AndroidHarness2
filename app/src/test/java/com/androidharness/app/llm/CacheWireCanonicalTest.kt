package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-level cache canonicalization: fixed top-level field order on
 * every provider, stable session identity, OpenRouter sticky routing
 * with Claude breakpoints, warm retention, and one-off breakpoint
 * suppression.
 */
class CacheWireCanonicalTest {
    private val client = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val system = "You are a careful agent. ".repeat(80)
    private val messages = listOf(
        ChatMessage(Role.USER, "first question"),
        ChatMessage(Role.ASSISTANT, "answer"),
        ChatMessage(Role.USER, "second question"),
    )
    private val tools = listOf(
        ToolSchema(
            "read_file", "Read a file",
            Json.parseToJsonElement(
                """{"type":"object","properties":{"zeta":{"type":"string"},"alpha":{"type":"string"}}}""",
            ).jsonObject,
        ),
    )

    private fun headOrder(body: JsonObject, vararg head: String) {
        val keys = body.keys.toList()
        assertEquals(head.toList(), keys.take(head.size))
    }

    @Test
    fun `canonical field order on chat responses anthropic and gemini wires`() {
        val chat = OpenAiCompatProvider(client, json).buildRequestBody(
            ProviderConfig("p", "P", ProviderType.OPENAI_COMPAT, "https://api.openai.com/v1", "gpt-5.5"),
            system, messages, tools, RequestOptions(cacheKey = "sess-1", temperature = 0.2),
        )
        headOrder(chat, "model", "prompt_cache_key", "tools", "messages")
        // Generation scalars come after messages, alphabetically.
        val chatKeys = chat.keys.toList()
        assertTrue(chatKeys.indexOf("temperature") > chatKeys.indexOf("messages"))
        assertTrue(chatKeys.indexOf("stream") > chatKeys.indexOf("messages"))
        // Tool schema keys deep-sorted for deterministic bytes.
        val properties = chat["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["parameters"]!!
            .jsonObject["properties"]!!.jsonObject
        assertEquals(listOf("alpha", "zeta"), properties.keys.toList())

        val responses = OpenAiResponsesProvider(client, json).buildRequestBody(
            ProviderConfig("p", "P", ProviderType.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.5"),
            system, messages, tools, RequestOptions(cacheKey = "sess-1"),
        )
        headOrder(responses, "model", "prompt_cache_key", "instructions", "tools", "input")

        val anthropic = AnthropicProvider(client, json).buildRequestBody(
            ProviderConfig("p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6"),
            system, messages, tools, RequestOptions(cacheKey = "sess-1"),
        )
        headOrder(anthropic, "model", "system", "tools", "messages")

        val gemini = GeminiProvider(client, json).buildRequestBody(
            ProviderConfig("p", "P", ProviderType.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-3-pro"),
            system, messages, tools, RequestOptions(cacheKey = "sess-1"),
        )
        headOrder(gemini, "systemInstruction", "tools", "contents")
        assertEquals("generationConfig", gemini.keys.last())
    }

    @Test
    fun `stable derived session identity and cold one-off suffix`() {
        val provider = OpenAiCompatProvider(client, json)
        val config = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.openai.com/v1", "gpt-5.5",
        )
        // No session id: same system and class derive the same key twice.
        val first = provider.buildRequestBody(config, system, messages, tools, RequestOptions())
        val second = provider.buildRequestBody(config, system, messages, tools, RequestOptions())
        val derived = first["prompt_cache_key"]!!.jsonPrimitive.content
        assertEquals(derived, second["prompt_cache_key"]!!.jsonPrimitive.content)
        assertTrue(derived.startsWith("ah2:main:"))
        // A different system derives a different identity.
        val other = provider.buildRequestBody(config, system + "x", messages, tools, RequestOptions())
        assertFalse(derived == other["prompt_cache_key"]!!.jsonPrimitive.content)
        // Cold aside borrowing the chat session id gets a distinct suffix.
        val coldAside = provider.buildRequestBody(
            config, system, messages, tools,
            RequestOptions(cacheKey = "sess-1", cacheClass = "aside"),
        )
        assertEquals("sess-1:aside", coldAside["prompt_cache_key"]!!.jsonPrimitive.content)
        // Warm aside pinned to main routing keeps the main key exactly.
        val warmAside = provider.buildRequestBody(
            config, system, messages, tools,
            RequestOptions(cacheKey = "sess-1", cacheClass = "aside", cacheRoutingClass = "main"),
        )
        assertEquals("sess-1", warmAside["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `openrouter session id sticky claude breakpoints and no provider order`() {
        val provider = OpenAiCompatProvider(client, json)
        val config = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT,
            "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4.6",
        )
        val body = provider.buildRequestBody(
            config, system, messages, tools, RequestOptions(cacheKey = "sess-1"),
        )
        assertEquals("sess-1", body["session_id"]!!.jsonPrimitive.content)
        assertEquals("sess-1", body["prompt_cache_key"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("provider"))
        // System and tools carry the 1h stable-head marker.
        val wireMessages = body["messages"]!!.jsonArray
        val systemBlock = wireMessages[0].jsonObject["content"]!!.jsonArray[0].jsonObject
        assertEquals("1h", systemBlock["cache_control"]!!.jsonObject["ttl"]!!.jsonPrimitive.content)
        val tool = body["tools"]!!.jsonArray[0].jsonObject
        assertEquals("1h", tool["cache_control"]!!.jsonObject["ttl"]!!.jsonPrimitive.content)
        // Rolling breakpoint on the last message at the default TTL.
        val lastBlock = wireMessages.last().jsonObject["content"]!!.jsonArray[0].jsonObject
        assertEquals("second question", lastBlock["text"]!!.jsonPrimitive.content)
        assertEquals("ephemeral", lastBlock["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(lastBlock["cache_control"]!!.jsonObject.containsKey("ttl"))
        // Cold one-off writes no breakpoints but keeps sticky identity.
        val title = provider.buildRequestBody(
            config, system, messages, tools,
            RequestOptions(cacheKey = "sess-1", cacheClass = "title"),
        )
        assertFalse(title.toString().contains("cache_control"))
        assertEquals("sess-1:title", title["session_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `warm aside keeps meta retention and cold aside does not`() {
        val provider = OpenAiCompatProvider(client, json)
        val config = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1",
        )
        val warm = provider.buildRequestBody(
            config, system, messages, tools,
            RequestOptions(cacheClass = "aside", cacheRoutingClass = "main", metaCacheRetention24h = true),
        )
        assertEquals("24h", warm["prompt_cache_retention"]!!.jsonPrimitive.content)
        val cold = provider.buildRequestBody(
            config, system, messages, tools,
            RequestOptions(cacheClass = "aside", metaCacheRetention24h = true),
        )
        assertFalse(cold.containsKey("prompt_cache_retention"))
    }

    @Test
    fun `warm compaction keeps main routing key and 24h retention on both meta wires`() {
        val mainOptions = RequestOptions(
            cacheKey = "sess-1", cacheClass = "main",
            thinking = com.androidharness.app.agent.ThinkingLevel.MAX,
            metaReasoningSummary = com.androidharness.app.data.MetaReasoningSummary.DETAILED,
            metaCacheRetention24h = true,
        )
        val warmOptions = com.androidharness.app.agent.HistoryCompactor.warmOptions(mainOptions)
        assertEquals("compaction", warmOptions.cacheClass)
        assertEquals("main", warmOptions.cacheRoutingClass)
        assertTrue(warmOptions.metaCacheRetention24h)
        // Routine summary: thinking forced off like the transcript path.
        // Params are not prefix bytes, so the key/retention/safety
        // assertions below must still match the main turn exactly.
        assertEquals(com.androidharness.app.agent.ThinkingLevel.OFF, warmOptions.thinking)
        assertTrue(warmOptions.forceThinkingOff)

        val chatConfig = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1",
        )
        val chat = OpenAiCompatProvider(client, json)
        val mainChat = chat.buildRequestBody(chatConfig, system, messages, tools, mainOptions)
        val warmChat = chat.buildRequestBody(chatConfig, system, messages, tools, warmOptions)
        assertEquals(mainChat["prompt_cache_key"], warmChat["prompt_cache_key"])
        assertEquals("24h", warmChat["prompt_cache_retention"]!!.jsonPrimitive.content)
        assertEquals(mainChat["safety_identifier"], warmChat["safety_identifier"])

        val responsesConfig = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1",
        )
        val responses = OpenAiResponsesProvider(client, json)
        val mainResponses = responses.buildRequestBody(
            responsesConfig, system, messages, tools, mainOptions)
        val warmResponses = responses.buildRequestBody(
            responsesConfig, system, messages, tools, warmOptions)
        assertEquals(mainResponses["prompt_cache_key"], warmResponses["prompt_cache_key"])
        assertEquals("24h", warmResponses["prompt_cache_retention"]!!.jsonPrimitive.content)
        assertEquals("detailed",
            warmResponses["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun `anthropic cold one-off writes no breakpoints and tail merge keeps shape`() {
        val provider = AnthropicProvider(client, json)
        val config = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6",
        )
        val title = provider.buildRequestBody(
            config, system, messages, tools, RequestOptions(cacheClass = "title"),
        )
        assertFalse(title.toString().contains("cache_control"))
        // Main needs a prefix above the Anthropic cache minimum, or no
        // breakpoint is written for size reasons alone.
        val main = provider.buildRequestBody(config, system.repeat(10), messages, tools, RequestOptions())
        assertTrue(main.toString().contains("cache_control"))
        // Previous user message is a content array with or without the
        // ephemeral tail merged after it; its first block is unchanged.
        val withoutTail = provider.serializeMessages(messages)
        val withTail = provider.serializeMessages(
            messages + ChatMessage(Role.USER, "volatile", ephemeral = true),
        )
        val plainBlock = withoutTail.last()["content"]!!.jsonArray[0]
        val mergedBlocks = withTail.last()["content"]!!.jsonArray
        assertEquals(2, mergedBlocks.size)
        assertEquals(plainBlock.toString(), mergedBlocks[0].toString())
    }

    @Test
    fun `cel patch keys sorted and protected keys restored at original index`() {
        val body = Json.parseToJsonElement(
            """{"model":"m","prompt_cache_key":"keep","messages":[],"stream":true}""",
        ).jsonObject
        val patch = Json.parseToJsonElement(
            """{"zeta":1,"prompt_cache_key":null,"alpha":2,"messages":[{"role":"user"}]}""",
        ).jsonObject
        val merged = ReasoningMapping.mergeProtected(body, patch)
        assertEquals(
            listOf("model", "prompt_cache_key", "messages", "stream", "alpha", "zeta"),
            merged.keys.toList(),
        )
        assertEquals("keep", merged["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals(0, merged["messages"]!!.jsonArray.size)
    }

    @Test
    fun `canonical endpoint folds case default port and trailing slash`() {
        assertEquals(
            "https://api.example.com/v1",
            canonicalEndpoint("HTTPS://API.Example.com:443/v1/"),
        )
        assertEquals(
            "http://localhost:8080/v1",
            canonicalEndpoint("http://LOCALHOST:8080/v1///"),
        )
        assertEquals(
            "https://api.example.com/V1",
            canonicalEndpoint("https://api.example.com/V1/"),
        )
    }

    @Test
    fun `compat history downgraded exchange does not consume tool call ids`() {
        val call = ToolCallData("a", "shell", "{}")
        val missing = listOf(
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(call)),
            ChatMessage(Role.USER, "next"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, "ok", toolCallId = "a", toolName = "shell"),
        )
        val out = CompatHistory.normalize(missing)
        // First exchange downgraded to text, second stays structured.
        assertEquals(1, out.count { it.toolCalls.isNotEmpty() })
        assertEquals(Role.TOOL, out.last().role)
    }
}
