package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptCacheCompatibilityTest {
    private val protocols = listOf(ProviderType.OPENAI_COMPAT, ProviderType.OPENAI_RESPONSES)

    @Test fun `strict gateways accept requests with a session cache key`() = runBlocking {
        for (type in protocols) {
            for (baseUrl in listOf(
                "https://api.unorouter.com/v1",
                "https://integrate.api.nvidia.com/v1",
                "https://gateway.example.com/v1",
                "http://localhost:1234/v1",
                "http://192.168.1.2:8080/v1",
            )) {
                // Plain-http URL: production refuses a real key to
                // non-local hosts, so send none; hints are what's pinned.
                request(baseUrl, type, "chat-session", rejectCacheFields = true,
                    apiKey = if (baseUrl.startsWith("http://")) "" else "fixture-key").also { body ->
                    assertFalse(baseUrl, body.containsKey("prompt_cache_key"))
                    assertFalse(baseUrl, body.containsKey("prompt_cache_retention"))
                    assertFalse(baseUrl, body.containsKey("user"))
                    assertFalse(baseUrl, body.containsKey("prompt_cache_retention"))
                }
            }
        }
    }

    @Test fun `documented endpoints retain bounded session cache hints`() = runBlocking {
        for (type in protocols) {
            for (baseUrl in listOf("https://api.openai.com/v1", "https://openrouter.ai/api/v1")) {
                for (key in listOf("chat-session", "session-".repeat(20))) {
                    val body = request(baseUrl, type, key)
                    assertEquals(key.take(64), body["prompt_cache_key"]?.jsonPrimitive?.content)
                    assertEquals("pc_${key.take(64)}", body["user"]?.jsonPrimitive?.content)
                    assertFalse(baseUrl, body.containsKey("prompt_cache_retention"))
                }
            }
        }
    }

    @Test fun `meta endpoint gets constant app model key without legacy user and retention on both wires`() = runBlocking {
        for (type in protocols) {
            // Identical key regardless of session key, including auxiliary
            // calls that carry none, so all Meta traffic routes together.
            for (key in listOf("chat-session", "another-session", null)) {
                val body = request("https://api.meta.ai/v1", type, key)
                assertTrue(body["prompt_cache_key"]!!.jsonPrimitive.content.startsWith("ah2:test-model-"))
                assertFalse(body.containsKey("user"))
                assertEquals("24h", body["prompt_cache_retention"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test fun `host names in paths credentials or suffixes do not enable cache hints`() = runBlocking {
        for (type in protocols) {
            for (baseUrl in listOf(
                "https://api.openai.com.example.com/v1",
                "https://openrouter.ai.example.com/api/v1",
                "https://api.meta.ai.example.com/v1",
                "https://api.meta.ai@gateway.example.com/v1",
                "https://gateway.example.com/api.openai.com/v1",
                "https://openrouter.ai@gateway.example.com/v1",
                "https://api.meta.ai.example.com/v1",
                "https://sub.api.meta.ai/v1",
                "http://api.meta.ai/v1",
                "https://api.meta.ai:8443/v1",
                "https://api.meta.ai/v2",
                "https://api.meta.ai/",
                "https://gateway.example.com/api.meta.ai/v1",
                "https://api.meta.ai@gateway.example.com/v1",
            )) {
                // Plain-http remote URL: production refuses a real key
                // there, so send none; cache-hint absence is what's pinned.
                request(baseUrl, type, "chat-session", rejectCacheFields = true,
                    apiKey = if (baseUrl.startsWith("http://")) "" else "fixture-key")
            }
        }
    }

    @Test fun `meta endpoint sends stable app and model cache key on both protocols`() = runBlocking {
        for (type in protocols) {
            // The Meta key identifies the shared prefix, not the session, so it
            // must not vary with the session cache key, and auxiliary calls
            // without one must still get sticky routing.
            val keys = listOf<String?>(null, "chat-session", "another-session", "session-".repeat(20))
                .map { cacheKey ->
                    val body = request("https://api.meta.ai/v1", type, cacheKey)
                    assertFalse(body.containsKey("user"))
                    assertEquals("24h", body["prompt_cache_retention"]?.jsonPrimitive?.content)
                    body["prompt_cache_key"]?.jsonPrimitive?.content
                }
            assertTrue(keys.all { it != null })
            assertEquals(1, keys.toSet().size)
            val key = keys.first()!!
            assertTrue(key, key.startsWith("ah2:"))
            assertTrue(key, key.contains("test-model"))
            assertTrue(key, key.length <= 64)
        }
    }

    @Test fun `meta cache key is scoped to the model`() = runBlocking {
        for (type in protocols) {
            val first = request("https://api.meta.ai/v1", type, null, model = "muse-spark-1.3")
            val second = request("https://api.meta.ai/v1", type, null, model = "muse-spark-1.2")
            val firstKey = first["prompt_cache_key"]?.jsonPrimitive?.content
            val secondKey = second["prompt_cache_key"]?.jsonPrimitive?.content
            assertTrue(firstKey, firstKey!!.contains("muse-spark-1.3"))
            assertTrue(secondKey, secondKey!!.contains("muse-spark-1.2"))
            assertFalse(firstKey == secondKey)
        }
    }

    @Test fun `meta cache key stays bounded and stable for long or awkward model names`() = runBlocking {
        for (type in protocols) {
            for (model in listOf("muse-spark-".repeat(20), "meta/muse spark:1.3")) {
                val keys = listOf<String?>(null, "chat-session").map { cacheKey ->
                    val body = request("https://api.meta.ai/v1", type, cacheKey, model = model)
                    assertFalse(body.containsKey("user"))
                    body["prompt_cache_key"]?.jsonPrimitive?.content
                }
                assertEquals(1, keys.toSet().size)
                val key = keys.first()!!
                assertTrue(key, key.startsWith("ah2:"))
                assertTrue(key, key.length <= 64)
                assertTrue(key, key.none { it.isWhitespace() })
            }
        }
    }

    @Test fun `requests without a session key derive a stable cache identity on documented endpoints`() = runBlocking {
        // OpenAI and OpenRouter document prompt_cache_key, so a missing
        // session id derives a stable identity from the frozen system
        // instead of minting a fresh route per request. Strict gateways
        // still omit every cache hint, covered above.
        for (type in protocols) {
            for (baseUrl in listOf("https://api.openai.com/v1", "https://openrouter.ai/api/v1")) {
                val first = request(baseUrl, type, null)
                val second = request(baseUrl, type, null)
                val key = first["prompt_cache_key"]?.jsonPrimitive?.content
                assertTrue(baseUrl, key.orEmpty().startsWith("ah2:main:"))
                assertEquals(key, second["prompt_cache_key"]?.jsonPrimitive?.content)
                assertEquals("pc_$key", first["user"]?.jsonPrimitive?.content)
                assertFalse(baseUrl, first.containsKey("prompt_cache_retention"))
            }
        }
    }

    private suspend fun request(
        baseUrl: String,
        type: ProviderType,
        cacheKey: String?,
        rejectCacheFields: Boolean = false,
        model: String = "test-model",
        cacheClass: String = "main",
        metaCacheRetention24h: Boolean = true,
        apiKey: String = "fixture-key",
    ): JsonObject {
        val json = ProviderFactory.json
        var sentBody: JsonObject? = null
        var attempts = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            attempts++
            val body = json.parseToJsonElement(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()).jsonObject
            sentBody = body
            val rejected = rejectCacheFields &&
                ("prompt_cache_key" in body || "prompt_cache_retention" in body || "user" in body)
            val payload = if (rejected) {
                """{"error":{"message":"Validation: Unsupported parameter(s): `prompt_cache_key`","type":"Bad Request","code":400}}"""
            } else if (type == ProviderType.OPENAI_COMPAT) {
                """data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":100,"completion_tokens":2,"prompt_tokens_details":{"cached_tokens":80}}}""" + "\n\ndata: [DONE]\n\n"
            } else {
                """data: {"type":"response.output_text.delta","delta":"ok"}""" + "\n\n" +
                    """data: {"type":"response.completed","response":{"usage":{"input_tokens":100,"output_tokens":2,"input_tokens_details":{"cached_tokens":80}}}}""" + "\n\n"
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (rejected) 400 else 200).message(if (rejected) "Bad Request" else "OK")
                .body(payload.toResponseBody((if (rejected) "application/json" else "text/event-stream").toMediaType()))
                .build()
        }.build()
        val provider: LlmProvider = when (type) {
            ProviderType.OPENAI_COMPAT -> OpenAiCompatProvider(client, json)
            ProviderType.OPENAI_RESPONSES -> OpenAiResponsesProvider(client, json)
            else -> error("Unexpected test protocol")
        }
        val events = provider.streamChat(
            ProviderConfig("test", "Test", type, baseUrl, model), apiKey, "Help with coding.",
            listOf(ChatMessage(Role.USER, "Hello")), emptyList(), RequestOptions(cacheKey = cacheKey, cacheClass = cacheClass, metaCacheRetention24h = metaCacheRetention24h),
        ).toList()
        assertEquals("$type $baseUrl", 1, attempts)
        assertEquals(listOf(StreamEvent.TextDelta("ok")), events.filterIsInstance<StreamEvent.TextDelta>())
        assertTrue(events.any { it is StreamEvent.Done })
        assertFalse(events.any { it is StreamEvent.Failure })
        // Omitting an optional routing hint must not disable provider-reported cache telemetry.
        assertEquals(StreamEvent.Usage(100, 2, cachedInputTokens = 80, cacheReported = true),
            events.filterIsInstance<StreamEvent.Usage>().single())
        return checkNotNull(sentBody)
    }

    @Test fun `meta prefix class separates functions and small aux omits retention`() = runBlocking {
        val main = request("https://api.meta.ai/v1", ProviderType.OPENAI_COMPAT, null)
        val compaction = request("https://api.meta.ai/v1", ProviderType.OPENAI_COMPAT, null, cacheClass = "compaction")
        val title = request("https://api.meta.ai/v1", ProviderType.OPENAI_COMPAT, null, cacheClass = "title")
        val mainKey = main["prompt_cache_key"]!!.jsonPrimitive.content
        assertTrue(mainKey.contains(":chat:main:"))
        assertTrue(compaction["prompt_cache_key"]!!.jsonPrimitive.content.contains(":chat:compaction:"))
        assertTrue(mainKey != compaction["prompt_cache_key"]!!.jsonPrimitive.content)
        assertEquals("24h", main["prompt_cache_retention"]?.jsonPrimitive?.content)
        assertFalse(title.containsKey("prompt_cache_retention"))
        assertTrue(main["safety_identifier"]!!.jsonPrimitive.content.length == 32)
        assertEquals(main["safety_identifier"], title["safety_identifier"])
    }

    @Test fun `retention toggle off omits 24h on both wires but keeps cache key`() = runBlocking {
        for (type in protocols) {
            val off = request("https://api.meta.ai/v1", type, null, metaCacheRetention24h = false)
            assertFalse(off.containsKey("prompt_cache_retention"))
            assertTrue(off["prompt_cache_key"]!!.jsonPrimitive.content.startsWith("ah2:"))
            val on = request("https://api.meta.ai/v1", type, null, metaCacheRetention24h = true)
            assertEquals("24h", on["prompt_cache_retention"]?.jsonPrimitive?.content)
            // Same routing key either way: toggling retention must not split the cache.
            assertEquals(on["prompt_cache_key"], off["prompt_cache_key"])
        }
        assertFalse(PromptCachePolicy.wantsRetention("main", enabled = false))
        assertTrue(PromptCachePolicy.wantsRetention("main", enabled = true))
        assertFalse(PromptCachePolicy.wantsRetention("title", enabled = true))
    }

    @Test fun `meta 400 naming retention strips it once and remembers downgrade`() = runBlocking {
        var attempts = 0
        val delegate = object : LlmProvider {
            override fun streamChat(
                config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
            ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                attempts++
                if (options.cacheStrip < 1) {
                    emit(StreamEvent.Failure("Unsupported parameter: prompt_cache_retention", 400))
                } else {
                    emit(StreamEvent.TextDelta("ok"))
                    emit(StreamEvent.Done())
                }
            }
        }
        val config = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", "fallback-test-model")
        val events = MetaCacheFallbackProvider(delegate).streamChat(
            config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(2, attempts)
        assertTrue(events.any { it is StreamEvent.TextDelta })
        assertEquals(1, PromptCachePolicy.downgradeLevel("fallback-test-model", "chat"))
    }

    @Test fun `meta rotation suppressed only above one enabled key`() {
        assertTrue(MetaCacheOrigin.rotationSuppressed("https://api.meta.ai/v1", 2))
        assertFalse(MetaCacheOrigin.rotationSuppressed("https://api.meta.ai/v1", 1))
        assertFalse(MetaCacheOrigin.rotationSuppressed("https://gateway.example.com/v1", 5))
    }

    @Test fun `subagent cache class separates from main and keeps retention`() = runBlocking {
        val main = request("https://api.meta.ai/v1", ProviderType.OPENAI_COMPAT, "session-1", cacheClass = "main")
        val sub = request("https://api.meta.ai/v1", ProviderType.OPENAI_COMPAT, "session-1:subagent", cacheClass = "subagent")
        val sub2 = request("https://api.meta.ai/v1", ProviderType.OPENAI_COMPAT, "session-1:subagent", cacheClass = "subagent")
        fun key(body: kotlinx.serialization.json.JsonObject) =
            (body["prompt_cache_key"] as kotlinx.serialization.json.JsonPrimitive).content
        assertTrue(key(main) != key(sub))
        assertTrue(":subagent:" in key(sub))
        // Parallel subagents share one class key for their shared head, no shard.
        assertEquals(key(sub), key(sub2))
        assertEquals("24h", (sub["prompt_cache_retention"] as kotlinx.serialization.json.JsonPrimitive).content)
    }


    @Test fun `exact https host only for openai and openrouter session hints`() {
        for (url in listOf(
            "https://api.openai.com/v1", "https://openrouter.ai/api/v1",
            "  https://API.OPENAI.COM/v1  ",
        )) {
            assertTrue(url, PromptCachePolicy.supportsKey(url))
            assertTrue(url, PromptCachePolicy.supportsLegacyUserField(url))
        }
        for (url in listOf(
            "http://api.openai.com/v1",
            "http://openrouter.ai/api/v1",
            "https://api.openai.com.example.com/v1",
            "https://openrouter.ai.example.com/api/v1",
            "https://api.openai.com@gateway.example.com/v1",
            "https://gateway.example.com/api.openai.com/v1",
            "https://gateway.example.com/openrouter.ai/api/v1",
            "https://sub.openrouter.ai/api/v1",
        )) {
            assertFalse(url, PromptCachePolicy.supportsKey(url))
            assertFalse(url, PromptCachePolicy.supportsLegacyUserField(url))
            assertFalse(url, PromptCachePolicy.isOpenAi(url))
            assertFalse(url, PromptCachePolicy.isOpenRouter(url))
        }
        assertFalse(OpenAiCompatProvider.usesMaxCompletionTokens(
            "https://gateway.example.com/api.openai.com/v1", "gpt-4o"))
        assertFalse(OpenAiCompatProvider.usesMaxCompletionTokens(
            "http://api.openai.com/v1", "gpt-4o"))
    }

    @Test fun `retention excluded classes and toggle`() {
        for (cls in listOf("title", "improve", "aside", "automation")) {
            assertFalse(cls, PromptCachePolicy.wantsRetention(cls, enabled = true))
        }
        assertTrue(PromptCachePolicy.wantsRetention("main", enabled = true))
        assertTrue(PromptCachePolicy.wantsRetention("subagent", enabled = true))
        assertFalse(PromptCachePolicy.wantsRetention("main", enabled = false))
    }

    private fun generic400Delegate(
        succeedAtStrip: Int,
        strips: MutableList<Int>,
        outputFirst: Boolean = false,
    ) = object : LlmProvider {
        override fun streamChat(
            config: ProviderConfig, apiKey: String, systemPrompt: String,
            messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
        ) = kotlinx.coroutines.flow.flow<StreamEvent> {
            strips += options.cacheStrip
            if (outputFirst) emit(StreamEvent.TextDelta("partial"))
            if (options.cacheStrip < succeedAtStrip) {
                emit(StreamEvent.Failure(
                    "HTTP 400: {\"error\":{\"code\":null,\"message\":\"The request contains invalid parameters. Check the request body for missing or invalid fields.\",\"param\":null,\"type\":\"invalid_request_error\"}}",
                    400, errorCode = "invalid_request_error"))
            } else {
                emit(StreamEvent.TextDelta("ok"))
                emit(StreamEvent.Done())
            }
        }
    }

    @Test fun `generic meta 400 strips progressively until success and remembers`() = runBlocking {
        for (succeedAt in 1..3) {
            val strips = mutableListOf<Int>()
            val model = "generic-strip-model-$succeedAt-${System.nanoTime()}"
            val config = ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES,
                "https://api.meta.ai/v1", model)
            val events = MetaCacheFallbackProvider(generic400Delegate(succeedAt, strips)).streamChat(
                config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
            ).toList()
            assertEquals((0..succeedAt).toList(), strips)
            assertTrue(events.any { it is StreamEvent.TextDelta && it.text == "ok" })
            assertFalse(events.any { it is StreamEvent.Failure })
            assertEquals(succeedAt, PromptCachePolicy.downgradeLevel(model, "responses"))
        }
    }

    @Test fun `generic meta 400 exhausting strips surfaces stripped fields and does not remember`() = runBlocking {
        val strips = mutableListOf<Int>()
        val model = "generic-exhaust-model-${System.nanoTime()}"
        val config = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", model)
        val events = MetaCacheFallbackProvider(generic400Delegate(99, strips)).streamChat(
            config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0, 1, 2, 3), strips)
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals(400, failure.code)
        for (field in listOf("prompt_cache_retention", "prompt_cache_key",
            "safety_identifier", "reasoning summary")) {
            assertTrue(field, field in failure.message)
        }
        assertTrue("Retried without" in failure.message)
        // No strip fixed it, so cache routing is not downgraded for hours.
        assertEquals(0, PromptCachePolicy.downgradeLevel(model, "chat"))
    }

    @Test fun `content policy 400 never strip-retries and surfaces plain language`() = runBlocking {
        // The exact Meta shape: code content_policy_violation, param prompt.
        val raw = "HTTP 400: {\"error\":{\"code\":\"content_policy_violation\"," +
            "\"message\":\"The response was filtered due to the prompt triggering " +
            "our content management policy.\",\"param\":\"prompt\"," +
            "\"type\":\"invalid_request_error\"}}"
        for ((type, baseUrl, api) in listOf(
            Triple(ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "responses"),
            Triple(ProviderType.OPENAI_COMPAT, "https://api.openai.com/v1", "chat"),
        )) {
            val strips = mutableListOf<Int>()
            val model = "content-policy-model-${System.nanoTime()}"
            val delegate = object : LlmProvider {
                override fun streamChat(
                    config: ProviderConfig, apiKey: String, systemPrompt: String,
                    messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
                ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                    strips += options.cacheStrip
                    emit(StreamEvent.Failure(raw, 400, errorCode = "content_policy_violation"))
                }
            }
            val events = CacheFieldFallbackProvider(delegate).streamChat(
                ProviderConfig("t", "T", type, baseUrl, model),
                "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
            ).toList()
            // One attempt only: stripping cache fields cannot un-filter a prompt.
            assertEquals(listOf(0), strips)
            val failure = events.filterIsInstance<StreamEvent.Failure>().single()
            assertEquals(400, failure.code)
            assertEquals("content_policy_violation", failure.errorCode)
            assertEquals(false, failure.retryable)
            assertTrue("filtered this prompt" in failure.message)
            assertTrue("content_policy_violation" in failure.message)
            assertTrue("recent tool output" in failure.message)
            assertTrue("compact the chat" in failure.message)
            assertTrue("switch model/provider" in failure.message)
            assertFalse("Retried without" in failure.message)
            assertFalse("{\"error\"" in failure.message)
            assertEquals(0, PromptCachePolicy.downgradeLevel(model, api, baseUrl))
        }
    }

    @Test fun `content policy detection by message and thrown ApiException`() = runBlocking {
        // Message-only detection: generic type, but param names the prompt.
        assertTrue(isContentPolicyRejection(StreamEvent.Failure(
            "HTTP 400: {\"error\":{\"code\":null,\"message\":\"invalid\"," +
                "\"param\":\"prompt\",\"type\":\"invalid_request_error\"}}",
            400, errorCode = "invalid_request_error")))
        assertTrue(isContentPolicyRejection(StreamEvent.Failure(
            "The response was filtered due to the prompt triggering our " +
                "content management policy.", 400)))
        // The generic field rejection the strip loop exists for is untouched.
        assertFalse(isContentPolicyRejection(StreamEvent.Failure(
            "HTTP 400: {\"error\":{\"code\":null,\"message\":\"The request " +
                "contains invalid parameters.\",\"param\":null," +
                "\"type\":\"invalid_request_error\"}}",
            400, errorCode = "invalid_request_error")))
        assertFalse(isContentPolicyRejection(StreamEvent.Failure(
            "Unsupported parameter: prompt_cache_retention", 400)))
        // Non-400s are never reclassified.
        assertFalse(isContentPolicyRejection(StreamEvent.Failure(
            "content_policy_violation", 403, errorCode = "content_policy_violation")))

        // Thrown ApiException path: errorCode is parsed from the body and
        // the strip loop still makes exactly one attempt.
        val strips = mutableListOf<Int>()
        val delegate = object : LlmProvider {
            override fun streamChat(
                config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
            ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                strips += options.cacheStrip
                throw ApiException(400,
                    "{\"error\":{\"code\":\"content_policy_violation\"," +
                        "\"message\":\"filtered\",\"param\":\"prompt\"," +
                        "\"type\":\"invalid_request_error\"}}")
            }
        }
        val events = CacheFieldFallbackProvider(delegate).streamChat(
            ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES,
                "https://api.meta.ai/v1", "content-policy-thrown-${System.nanoTime()}"),
            "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0), strips)
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals("content_policy_violation", failure.errorCode)
        assertTrue("filtered this prompt" in failure.message)
    }

    @Test fun `named level then generic 400s persists only the named level`() = runBlocking {
        // Level-1 named evidence, then unrelated generic 400s exhaust the
        // strip loop: the persisted downgrade must stay at 1, not latch
        // the level-3 strip the loop happened to reach.
        for ((named, expected) in listOf(
            "Unsupported parameter: prompt_cache_retention" to 1,
            "Unsupported parameter: prompt_cache_key" to 2,
        )) {
            val strips = mutableListOf<Int>()
            val model = "named-then-generic-$expected-${System.nanoTime()}"
            val delegate = object : LlmProvider {
                override fun streamChat(
                    config: ProviderConfig, apiKey: String, systemPrompt: String,
                    messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
                ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                    strips += options.cacheStrip
                    if (options.cacheStrip == 0) {
                        emit(StreamEvent.Failure(named, 400))
                    } else {
                        emit(StreamEvent.Failure("The request contains invalid parameters.", 400))
                    }
                }
            }
            val config = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
                "https://api.meta.ai/v1", model)
            val events = MetaCacheFallbackProvider(delegate).streamChat(
                config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
            ).toList()
            assertEquals(if (expected == 1) listOf(0, 1, 2, 3) else listOf(0, 2, 3), strips)
            assertEquals(1, events.filterIsInstance<StreamEvent.Failure>().size)
            assertEquals(expected, PromptCachePolicy.downgradeLevel(model, "chat"))
        }
    }

    @Test fun `generic 400 never retries after output or off exact meta origin`() = runBlocking {
        val strips = mutableListOf<Int>()
        val meta = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", "generic-output-model-${System.nanoTime()}")
        val events = MetaCacheFallbackProvider(
            generic400Delegate(99, strips, outputFirst = true)).streamChat(
            meta, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0), strips)
        assertEquals(1, events.filterIsInstance<StreamEvent.Failure>().size)

        val offOriginStrips = mutableListOf<Int>()
        val gateway = meta.copy(baseUrl = "https://gateway.example.com/v1")
        MetaCacheFallbackProvider(generic400Delegate(99, offOriginStrips)).streamChat(
            gateway, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0), offOriginStrips)

        val messagesStrips = mutableListOf<Int>()
        val messages = meta.copy(type = ProviderType.ANTHROPIC, baseUrl = "https://api.meta.ai")
        MetaCacheFallbackProvider(generic400Delegate(99, messagesStrips)).streamChat(
            messages, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0), messagesStrips)
    }


    @Test fun `batch wrapped generic 400 still strips and retries`() = runBlocking {
        val strips = mutableListOf<Int>()
        val delegate = object : LlmProvider {
            override fun streamChat(
                config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
            ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                strips += options.cacheStrip
                if (options.cacheStrip < 1) {
                    emit(StreamEvent.Batch(listOf(StreamEvent.Failure("invalid parameters", 400))))
                } else {
                    emit(StreamEvent.TextDelta("ok"))
                    emit(StreamEvent.Done())
                }
            }
        }
        val config = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", "generic-batch-model-${System.nanoTime()}")
        val events = MetaCacheFallbackProvider(delegate).streamChat(
            config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0, 1), strips)
        assertTrue(events.any { it is StreamEvent.TextDelta })
        assertFalse(events.any { it is StreamEvent.Failure })
    }

    @Test fun `strip levels remove safety and reasoning summary from bodies`() {
        val chat = OpenAiCompatProvider(OkHttpClient(), ProviderFactory.json)
        val responses = OpenAiResponsesProvider(OkHttpClient(), ProviderFactory.json)
        val chatConfig = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val responsesConfig = chatConfig.copy(type = ProviderType.OPENAI_RESPONSES)
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        for (strip in 0..3) {
            val options = RequestOptions(cacheStrip = strip, thinking = com.androidharness.app.agent.ThinkingLevel.MAX)
            val chatBody = chat.buildRequestBody(chatConfig, "sys", messages, emptyList(), options)
            val responsesBody = responses.buildRequestBody(responsesConfig, "sys", messages, emptyList(), options)
            assertEquals("chat strip $strip", strip < 1, chatBody.containsKey("prompt_cache_retention"))
            assertEquals("responses strip $strip", strip < 1, responsesBody.containsKey("prompt_cache_retention"))
            assertEquals("chat strip $strip", strip < 2, chatBody.containsKey("prompt_cache_key"))
            assertEquals("responses strip $strip", strip < 2, responsesBody.containsKey("prompt_cache_key"))
            assertEquals("chat strip $strip", strip < 2, chatBody.containsKey("safety_identifier"))
            assertEquals("responses strip $strip", strip < 2, responsesBody.containsKey("safety_identifier"))
            val reasoning = responsesBody["reasoning"]?.jsonObject
            if (strip < 3) {
                assertTrue("responses strip $strip", reasoning?.containsKey("summary") == true)
            } else {
                assertFalse("responses strip $strip", reasoning?.containsKey("summary") == true)
            }
        }
    }


    @Test fun `blank system prompt sends no empty system block on any wire`() {
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        val chat = OpenAiCompatProvider(OkHttpClient(), ProviderFactory.json).buildRequestBody(
            ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1"),
            "", messages, emptyList(), RequestOptions())
        assertEquals("user", chat["messages"]!!.let {
            (it as kotlinx.serialization.json.JsonArray).first().jsonObject["role"]!!.jsonPrimitive.content
        })
        val anthropic = AnthropicProvider(OkHttpClient(), ProviderFactory.json).buildRequestBody(
            ProviderConfig("t", "T", ProviderType.ANTHROPIC, "https://api.meta.ai", "muse-ember-1.1"),
            "  ", messages, emptyList(), RequestOptions())
        assertFalse(anthropic.containsKey("system"))
        val gemini = GeminiProvider(OkHttpClient(), ProviderFactory.json).buildRequestBody(
            ProviderConfig("t", "T", ProviderType.GEMINI,
                "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-pro"),
            "", messages, emptyList(), RequestOptions())
        assertFalse(gemini.containsKey("systemInstruction"))
    }

    @Test fun `openai retention only on exact host documented pre-5-6 models both wires`() {
        val chat = OpenAiCompatProvider(OkHttpClient(), ProviderFactory.json)
        val responses = OpenAiResponsesProvider(OkHttpClient(), ProviderFactory.json)
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        fun bodies(baseUrl: String, model: String, options: RequestOptions = RequestOptions()): List<JsonObject> = listOf(
            chat.buildRequestBody(
                ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT, baseUrl, model),
                "sys", messages, emptyList(), options),
            responses.buildRequestBody(
                ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES, baseUrl, model),
                "sys", messages, emptyList(), options),
        )
        for (model in listOf("gpt-5.5", "gpt-5.5-pro", "gpt-5.4", "gpt-5.2", "gpt-5.1-codex-max",
            "gpt-5.1", "gpt-5.1-codex", "gpt-5.1-codex-mini", "gpt-5.1-chat-latest",
            "gpt-5", "gpt-5-codex", "gpt-4.1", "gpt-5.4-2026-03-05")) {
            bodies("https://api.openai.com/v1", model).forEach { body ->
                assertEquals(model, "24h", body["prompt_cache_retention"]?.jsonPrimitive?.content)
                assertFalse(model, body.containsKey("prompt_cache_options"))
            }
        }
        // Undocumented models and variants get no lifetime field at all.
        for (model in listOf("gpt-4o", "gpt-5-mini", "gpt-4.1-mini", "gpt-5.3-codex", "test-model")) {
            bodies("https://api.openai.com/v1", model).forEach { body ->
                assertFalse(model, body.containsKey("prompt_cache_retention"))
                assertFalse(model, body.containsKey("prompt_cache_options"))
            }
        }
        // GPT-5.6 and later: prompt_cache_options ttl, never the legacy field.
        for (model in listOf("gpt-5.6", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-6-sol", "gpt-6.1-sol")) {
            bodies("https://api.openai.com/v1", model).forEach { body ->
                assertFalse(model, body.containsKey("prompt_cache_retention"))
                assertEquals(model, "30m",
                    body["prompt_cache_options"]?.jsonObject?.get("ttl")?.jsonPrimitive?.content)
            }
        }
        // Strict gateways and OpenRouter never receive either field,
        // even for a documented model id.
        for (baseUrl in listOf("https://openrouter.ai/api/v1", "https://gateway.example.com/v1",
            "http://api.openai.com/v1", "https://api.openai.com.example.com/v1")) {
            for (model in listOf("gpt-5.4", "gpt-5.6-sol")) {
                bodies(baseUrl, model).forEach { body ->
                    assertFalse(baseUrl, body.containsKey("prompt_cache_retention"))
                    assertFalse(baseUrl, body.containsKey("prompt_cache_options"))
                }
            }
        }
        // Strip level 1 and retention-off / one-off classes omit it;
        // the cache key survives strip level 1.
        bodies("https://api.openai.com/v1", "gpt-5.4", RequestOptions(cacheStrip = 1)).forEach { body ->
            assertFalse(body.containsKey("prompt_cache_retention"))
            assertTrue(body.containsKey("prompt_cache_key"))
        }
        bodies("https://api.openai.com/v1", "gpt-5.6-sol", RequestOptions(cacheStrip = 1)).forEach { body ->
            assertFalse(body.containsKey("prompt_cache_options"))
            assertTrue(body.containsKey("prompt_cache_key"))
        }
        bodies("https://api.openai.com/v1", "gpt-5.4",
            RequestOptions(metaCacheRetention24h = false)).forEach { body ->
            assertFalse(body.containsKey("prompt_cache_retention"))
        }
        bodies("https://api.openai.com/v1", "gpt-5.4",
            RequestOptions(cacheClass = "title")).forEach { body ->
            assertFalse(body.containsKey("prompt_cache_retention"))
        }
    }

    @Test fun `openai 400 naming retention strips once remembers per baseUrl and re-probes after ttl`() = runBlocking {
        val model = "gpt-5.4"
        val config = ProviderConfig("t-${System.nanoTime()}", "T", ProviderType.OPENAI_COMPAT,
            "https://api.openai.com/v1", model)
        PromptCachePolicy.clearDowngradesForTest()
        assertEquals(0, PromptCachePolicy.downgradeLevel(model, "chat", config.baseUrl))
        val strips = mutableListOf<Int>()
        val delegate = object : LlmProvider {
            override fun streamChat(
                config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
            ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                strips += options.cacheStrip
                if (options.cacheStrip < 1) {
                    emit(StreamEvent.Failure("Unsupported parameter: prompt_cache_retention", 400))
                } else {
                    emit(StreamEvent.TextDelta("ok"))
                    emit(StreamEvent.Done())
                }
            }
        }
        val events = CacheFieldFallbackProvider(delegate).streamChat(
            config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0, 1), strips)
        assertTrue(events.any { it is StreamEvent.TextDelta })
        assertEquals(1, PromptCachePolicy.downgradeLevel(model, "chat", config.baseUrl))
        // Per baseUrl: another endpoint for the same model is untouched.
        assertEquals(0, PromptCachePolicy.downgradeLevel(model, "chat", "https://gateway.example.com/v1"))
        assertEquals(0, PromptCachePolicy.downgradeLevel(model, "responses", config.baseUrl))
        // Next request starts stripped from the registry, one attempt.
        strips.clear()
        CacheFieldFallbackProvider(delegate).streamChat(
            config, "k", "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(1), strips)
    }

    @Test fun `openai generic 400 strips lifetime only when sent and never on strict gateways`() = runBlocking {
        fun delegate(strips: MutableList<Int>) = object : LlmProvider {
            override fun streamChat(
                config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
            ) = kotlinx.coroutines.flow.flow<StreamEvent> {
                strips += options.cacheStrip
                if (options.cacheStrip < 1) {
                    emit(StreamEvent.Failure("The request contains invalid parameters.", 400))
                } else {
                    emit(StreamEvent.TextDelta("ok"))
                    emit(StreamEvent.Done())
                }
            }
        }
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        // Documented model: lifetime field was sent, generic 400 strips it once.
        val documentedStrips = mutableListOf<Int>()
        CacheFieldFallbackProvider(delegate(documentedStrips)).streamChat(
            ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES,
                "https://api.openai.com/v1", "gpt-5.2"),
            "k", "sys", messages, emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0, 1), documentedStrips)
        // Undocumented model: no lifetime field was sent, no blind retry.
        val undocumentedStrips = mutableListOf<Int>()
        val undocumented = CacheFieldFallbackProvider(delegate(undocumentedStrips)).streamChat(
            ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES,
                "https://api.openai.com/v1", "gpt-4o"),
            "k", "sys", messages, emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0), undocumentedStrips)
        assertEquals(1, undocumented.filterIsInstance<StreamEvent.Failure>().size)
        // Strict gateway: wrapper is inert even if the error names the field.
        val gatewayStrips = mutableListOf<Int>()
        CacheFieldFallbackProvider(delegate(gatewayStrips)).streamChat(
            ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
                "https://gateway.example.com/v1", "gpt-5.4"),
            "k", "sys", messages, emptyList(), RequestOptions(),
        ).toList()
        assertEquals(listOf(0), gatewayStrips)
    }

    @Test fun `downgrade registry persists per model api baseUrl and expires for re-probe`() {
        val file = java.io.File.createTempFile("cache-state", ".tsv")
        val model = "persist-downgrade-model-${System.nanoTime()}"
        try {
            CacheStateStore.installFile(file)
            val now = System.currentTimeMillis()
            PromptCachePolicy.recordDowngrade(model, "chat", "https://api.meta.ai/v1", 2, nowMs = now)
            PromptCachePolicy.recordDowngrade(model, "chat", "https://api.openai.com/v1", 1, nowMs = now)
            // Simulate process death and reload from disk.
            CacheStateStore.clearForTest()
            CacheStateStore.installFile(file)
            assertEquals(2, PromptCachePolicy.downgradeLevel(model, "chat", "https://api.meta.ai/v1", nowMs = now + 1))
            assertEquals(1, PromptCachePolicy.downgradeLevel(model, "chat", "https://api.openai.com/v1", nowMs = now + 1))
            assertEquals(0, PromptCachePolicy.downgradeLevel(model, "responses", "https://api.meta.ai/v1", nowMs = now + 1))
            // Equivalent endpoint spelling hits the same entry.
            assertEquals(2, PromptCachePolicy.downgradeLevel(model, "chat", "HTTPS://API.META.AI:443/v1/", nowMs = now + 1))
            // Keepalive/diagnostic reads pin allowReprobe=false:
            // expired entry stays and reads stripped, twice.
            val afterTtl = now + PromptCachePolicy.DOWNGRADE_TTL_MS
            assertEquals(2, PromptCachePolicy.downgradeLevel(model, "chat",
                "https://api.meta.ai/v1", afterTtl, allowReprobe = false))
            assertEquals(2, PromptCachePolicy.downgradeLevel(model, "chat",
                "https://api.meta.ai/v1", afterTtl + 1, allowReprobe = false))
            // After the TTL the first allowing read re-probes.
            assertEquals(0, PromptCachePolicy.downgradeLevel(model, "chat", "https://api.meta.ai/v1", nowMs = afterTtl))
            assertEquals(0, PromptCachePolicy.downgradeLevel(model, "chat", "https://api.meta.ai/v1", nowMs = afterTtl + 1))
        } finally {
            CacheStateStore.clearForTest()
            file.delete()
        }
    }

    @Test fun `downgrade on one endpoint never strips another endpoint`() {
        PromptCachePolicy.clearDowngradesForTest()
        try {
            val model = "cross-endpoint-model-${System.nanoTime()}"
            fun config(baseUrl: String) = ProviderConfig(
                "t", "T", ProviderType.OPENAI_RESPONSES, baseUrl, model)
            // An OpenAI rejection strips OpenAI only; Meta keeps full fields.
            PromptCachePolicy.recordDowngrade(model, "responses", "https://api.openai.com/v1", 2)
            assertEquals(2, PromptCachePolicy.effectiveCacheStrip(
                config("https://api.openai.com/v1"), RequestOptions()))
            assertEquals(0, PromptCachePolicy.effectiveCacheStrip(
                config("https://api.meta.ai/v1"), RequestOptions()))
            // And a Meta downgrade does not deepen the OpenAI strip or
            // leak onto the same model on a different wire.
            PromptCachePolicy.recordDowngrade(model, "responses", "https://api.meta.ai/v1", 3)
            assertEquals(3, PromptCachePolicy.effectiveCacheStrip(
                config("https://api.meta.ai/v1"), RequestOptions()))
            assertEquals(2, PromptCachePolicy.effectiveCacheStrip(
                config("https://api.openai.com/v1"), RequestOptions()))
            assertEquals(0, PromptCachePolicy.downgradeLevel(
                model, "chat", "https://api.meta.ai/v1"))
        } finally {
            PromptCachePolicy.clearDowngradesForTest()
        }
    }

    @Test fun `active downgrades surface level and reset clears them`() {
        PromptCachePolicy.clearDowngradesForTest()
        try {
            val model = "strip-status-model-${System.nanoTime()}"
            val now = System.currentTimeMillis()
            PromptCachePolicy.recordDowngrade(model, "responses",
                "https://api.meta.ai/v1", 2, nowMs = now)
            val active = PromptCachePolicy.activeDowngrades(now + 1)
                .filter { it.model == model }
            assertEquals(1, active.size)
            assertEquals(2, active.single().level)
            assertEquals(now + PromptCachePolicy.DOWNGRADE_TTL_MS,
                active.single().expiresAtMs)
            // Expired entries do not surface.
            assertTrue(PromptCachePolicy.activeDowngrades(
                now + PromptCachePolicy.DOWNGRADE_TTL_MS)
                .none { it.model == model })
            PromptCachePolicy.resetDowngrades()
            assertTrue(PromptCachePolicy.activeDowngrades(now + 1)
                .none { it.model == model })
            assertEquals(0, PromptCachePolicy.downgradeLevel(
                model, "responses", "https://api.meta.ai/v1", nowMs = now + 1))
        } finally {
            PromptCachePolicy.clearDowngradesForTest()
        }
    }

    @Test fun `diagnostic hashes meta key never derives from the session`() {
        PromptCachePolicy.clearDowngradesForTest()
        try {
            val config = ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES,
                "https://api.meta.ai/v1", "muse-spark-1.3")
            fun hashes(options: RequestOptions, system: String = "sys") =
                PromptCachePolicy.diagnosticHashes(config, options, system)
            val first = hashes(RequestOptions(cacheKey = "session-a"))
            // Session identity, present or absent, cannot move a Meta key.
            assertEquals(first, hashes(RequestOptions(cacheKey = "session-b")))
            assertEquals(first, hashes(RequestOptions(cacheKey = null)))
            assertEquals(16, first.keyHash.length)
            assertTrue(first.keyHash.all { it in '0'..'9' || it in 'a'..'f' })
            val sessionHash = java.security.MessageDigest.getInstance("SHA-256")
                .digest("session-a".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(16)
            assertNotEquals(sessionHash, first.keyHash)
            // System and routing class are the key's real inputs.
            assertNotEquals(first.keyHash, hashes(RequestOptions(), "sys v2").keyHash)
            val subagent = hashes(RequestOptions(cacheClass = "subagent"))
            assertNotEquals(first.keyHash, subagent.keyHash)
            assertNotEquals(first.paramsHash, subagent.paramsHash)
            // A warm aside pinned to main routing keys and hashes as main.
            assertEquals(first, hashes(RequestOptions(
                cacheClass = "aside", cacheRoutingClass = "main")))
            // Strip 2 removes the key: key and strip hashes move, the
            // intended parameters do not.
            val stripped = hashes(RequestOptions(cacheStrip = 2))
            assertNotEquals(first.keyHash, stripped.keyHash)
            assertNotEquals(first.stripHash, stripped.stripHash)
            assertEquals(first.paramsHash, stripped.paramsHash)
            assertEquals(2, PromptCachePolicy.effectiveCacheStrip(
                config, RequestOptions(cacheStrip = 2)))
        } finally {
            PromptCachePolicy.clearDowngradesForTest()
        }
    }

    @Test fun `diagnostic hashes openai key and registry strip are effective`() {
        PromptCachePolicy.clearDowngradesForTest()
        try {
            val model = "gpt-5.4-diagnostic-${System.nanoTime()}"
            val config = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
                "https://api.openai.com/v1", model)
            fun hashes(options: RequestOptions) =
                PromptCachePolicy.diagnosticHashes(config, options, "sys")
            val first = hashes(RequestOptions(cacheKey = "session-a"))
            assertNotEquals(first.keyHash, hashes(RequestOptions(cacheKey = "session-b")).keyHash)
            // No session id derives a stable identity, never a fresh one.
            assertEquals(hashes(RequestOptions()).keyHash, hashes(RequestOptions()).keyHash)
            assertNotEquals(first.keyHash, hashes(RequestOptions()).keyHash)
            assertEquals(0, PromptCachePolicy.effectiveCacheStrip(config, RequestOptions()))
            // A remembered OpenAI rejection strips exactly like a caller
            // strip, in the effective level and in both hashes.
            PromptCachePolicy.recordDowngrade(model, "chat", config.baseUrl, 2)
            assertEquals(2, PromptCachePolicy.effectiveCacheStrip(config, RequestOptions()))
            val remembered = hashes(RequestOptions(cacheKey = "session-a"))
            val callerStripped = hashes(RequestOptions(cacheKey = "session-a", cacheStrip = 2))
            assertEquals(callerStripped.stripHash, remembered.stripHash)
            assertEquals(callerStripped.keyHash, remembered.keyHash)
            assertEquals(first.paramsHash, remembered.paramsHash)
            // The registry is per wire: Responses is untouched.
            assertEquals(0, PromptCachePolicy.effectiveCacheStrip(
                config.copy(type = ProviderType.OPENAI_RESPONSES), RequestOptions()))
            // OpenRouter keys on the session but has no registry strip;
            // a strict gateway sends no key and no strip at all.
            val openRouter = config.copy(baseUrl = "https://openrouter.ai/api/v1")
            assertNotEquals(
                PromptCachePolicy.diagnosticHashes(
                    openRouter, RequestOptions(cacheKey = "session-a"), "sys").keyHash,
                PromptCachePolicy.diagnosticHashes(
                    openRouter, RequestOptions(cacheKey = "session-b"), "sys").keyHash)
            PromptCachePolicy.recordDowngrade(model, "chat", openRouter.baseUrl, 2)
            assertEquals(0, PromptCachePolicy.effectiveCacheStrip(openRouter, RequestOptions()))
            // Level 1 removes nothing OpenRouter sends, so it reads as 0.
            assertEquals(0, PromptCachePolicy.effectiveCacheStrip(
                openRouter, RequestOptions(cacheStrip = 1)))
            assertEquals(2, PromptCachePolicy.effectiveCacheStrip(
                openRouter, RequestOptions(cacheStrip = 2)))
            val gateway = config.copy(baseUrl = "https://gateway.example.com/v1")
            PromptCachePolicy.recordDowngrade(model, "chat", gateway.baseUrl, 2)
            assertEquals(0, PromptCachePolicy.effectiveCacheStrip(
                gateway, RequestOptions(cacheStrip = 2)))
            assertEquals(
                PromptCachePolicy.diagnosticHashes(
                    gateway, RequestOptions(cacheKey = "session-a", cacheStrip = 2), "sys").keyHash,
                PromptCachePolicy.diagnosticHashes(
                    gateway, RequestOptions(cacheKey = "session-b"), "sys").keyHash)
        } finally {
            PromptCachePolicy.clearDowngradesForTest()
        }
    }

    @Test fun `diagnostic params hash covers resolved thinking and request fields`() {
        PromptCachePolicy.clearDowngradesForTest()
        try {
            val config = ProviderConfig("t", "T", ProviderType.OPENAI_RESPONSES,
                "https://api.meta.ai/v1", "muse-spark-1.3")
            val base = RequestOptions(
                thinking = com.androidharness.app.agent.ThinkingLevel.HIGH,
                temperature = 0.2, maxOutputTokens = 4_096)
            fun params(options: RequestOptions, cfg: ProviderConfig = config) =
                PromptCachePolicy.diagnosticHashes(cfg, options, "sys").paramsHash
            val baseParams = params(base)
            assertNotEquals(baseParams, params(base.copy(
                thinking = com.androidharness.app.agent.ThinkingLevel.LOW)))
            // Requested levels that resolve to the same wire dial hash
            // alike: Spark cannot turn thinking off, Off resolves to
            // the minimal default exactly like an explicit Minimal.
            assertEquals(
                params(base.copy(thinking = com.androidharness.app.agent.ThinkingLevel.OFF)),
                params(base.copy(thinking = com.androidharness.app.agent.ThinkingLevel.MINIMAL)))
            assertNotEquals(baseParams, params(base.copy(temperature = null)))
            assertNotEquals(baseParams, params(base.copy(temperature = 0.3)))
            // -0.0 and 0.0 serialize to different wire bytes, so
            // they must not hash alike.
            assertNotEquals(params(base.copy(temperature = -0.0)),
                params(base.copy(temperature = 0.0)))
            assertNotEquals(baseParams, params(base.copy(maxOutputTokens = 8_192)))
            assertNotEquals(baseParams, params(base.copy(
                metaReasoningSummary = com.androidharness.app.data.MetaReasoningSummary.CONCISE)))
            // The summary setting is inert on the Chat Completions wire.
            val chat = config.copy(type = ProviderType.OPENAI_COMPAT)
            assertEquals(params(base, chat), params(base.copy(
                metaReasoningSummary = com.androidharness.app.data.MetaReasoningSummary.CONCISE), chat))
            assertNotEquals(baseParams, params(base.copy(cacheClass = "subagent")))
            assertNotEquals(baseParams, params(base.copy(metaCacheRetention24h = false)))
            // Retention only diffs where a retention field is sent:
            // documented OpenAI model yes, undocumented model no.
            val openAi = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
                "https://api.openai.com/v1", "gpt-5.4")
            assertNotEquals(params(RequestOptions(), openAi),
                params(RequestOptions(metaCacheRetention24h = false), openAi))
            val undocumented = openAi.copy(model = "gpt-4o")
            assertEquals(params(RequestOptions(), undocumented),
                params(RequestOptions(metaCacheRetention24h = false), undocumented))
        } finally {
            PromptCachePolicy.clearDowngradesForTest()
        }
    }

    @Test fun `burst tracker counts rolling sixty second window per key`() {
        val key = "burst-test-model-${System.nanoTime()}:subagent"
        assertEquals(1, PromptCachePolicy.recordBurst(key, 1_000))
        assertEquals(2, PromptCachePolicy.recordBurst(key, 2_000))
        assertEquals(3, PromptCachePolicy.recordBurst(key, 30_000))
        // The 1s entry falls out; 2s, 30s and 61.5s remain in the window.
        assertEquals(3, PromptCachePolicy.recordBurst(key, 61_500))
        assertEquals(1, PromptCachePolicy.recordBurst(key.replace(":subagent", ":main"), 61_500))
    }
    @Test fun `named cache field rejection strips exactly that field level`() {
        val meta = ProviderConfig("t", "T", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(metaCacheRetention24h = true)
        // Structured param wins and maps to its exact strip level.
        assertEquals(1, PromptCachePolicy.namedCacheStripLevel(
            "{\"param\":\"prompt_cache_retention\"}", meta, options))
        assertEquals(2, PromptCachePolicy.namedCacheStripLevel(
            "{\"param\":\"body.prompt_cache_key\"}", meta, options))
        // A different named param is not cache evidence, even when
        // the message mentions a cache field in prose.
        assertEquals(0, PromptCachePolicy.namedCacheStripLevel(
            "{\"param\":\"temperature\"} prompt_cache_key unsupported",
            meta, options))
        // Bare mention without an invalid-parameter phrase: no strip.
        assertEquals(0, PromptCachePolicy.namedCacheStripLevel(
            "prompt_cache_key was present in the request", meta, options))
        // Anchored phrase without structured param still counts.
        assertEquals(1, PromptCachePolicy.namedCacheStripLevel(
            "Unknown parameter: prompt_cache_retention", meta, options))
        // Already-stripped field is no longer sent: no new evidence.
        assertEquals(0, PromptCachePolicy.namedCacheStripLevel(
            "{\"param\":\"prompt_cache_retention\"}", meta,
            options.copy(cacheStrip = 1)))
    }

}
