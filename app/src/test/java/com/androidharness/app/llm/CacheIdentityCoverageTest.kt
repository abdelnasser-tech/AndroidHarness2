package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Stress coverage for cache identity: every wire-visible field must
 * either move an identity hash or be provably byte-stable for the
 * same chat state. A field that changes on the wire while identity
 * reads all-same is how a cold row becomes unexplainable.
 */
class CacheIdentityCoverageTest {
    private val client = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val system = "You are a careful agent. ".repeat(80)
    private val messages = listOf(
        ChatMessage(Role.USER, "first question"),
        ChatMessage(
            Role.ASSISTANT, "", toolCalls = listOf(
                ToolCallData("c1", "shell", """{"cmd":"ls","timeout":30}"""),
            ),
        ),
        ChatMessage(Role.TOOL, "output", toolCallId = "c1", toolName = "shell"),
        ChatMessage(Role.USER, "second question"),
    )
    private fun tools(schema: String) = listOf(
        ToolSchema("shell", "Run a command", Json.parseToJsonElement(schema).jsonObject),
    )
    private val schemaA =
        """{"type":"object","properties":{"zeta":{"type":"string"},"alpha":{"type":"number"}},"required":["zeta"]}"""
    private val schemaPermuted =
        """{"required":["zeta"],"properties":{"alpha":{"type":"number"},"zeta":{"type":"string"}},"type":"object"}"""

    @After fun clearSafety() = PromptCachePolicy.clearSafetySecretForTest()

    @Test fun `request bodies byte identical across rebuild and schema key permutation`() {
        val options = RequestOptions(cacheKey = "sess-1", temperature = 0.2)
        val chat = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1")
        val chatProvider = OpenAiCompatProvider(client, json)
        val first = chatProvider.buildRequestBody(chat, system, messages, tools(schemaA), options)
        val rebuilt = chatProvider.buildRequestBody(chat, system, messages, tools(schemaA), options)
        val permuted = chatProvider.buildRequestBody(
            chat, system, messages, tools(schemaPermuted), options)
        assertEquals(first.toString(), rebuilt.toString())
        assertEquals(first.toString(), permuted.toString())

        val responses = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1")
        val responsesProvider = OpenAiResponsesProvider(client, json)
        assertEquals(
            responsesProvider.buildRequestBody(responses, system, messages, tools(schemaA), options)
                .toString(),
            responsesProvider.buildRequestBody(
                responses, system, messages, tools(schemaPermuted), options).toString(),
        )

        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6")
        val anthropicProvider = AnthropicProvider(client, json)
        assertEquals(
            anthropicProvider.buildRequestBody(anthropic, system, messages, tools(schemaA), options)
                .toString(),
            anthropicProvider.buildRequestBody(
                anthropic, system, messages, tools(schemaPermuted), options).toString(),
        )
    }

    @Test fun `safety identity moves its hash and only where the wire sends it`() {
        val meta = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(cacheKey = "sess-1")
        PromptCachePolicy.installSafetySecret("a".repeat(64))
        val first = PromptCachePolicy.diagnosticHashes(meta, options, system)
        assertEquals(
            first.safetyHash,
            PromptCachePolicy.diagnosticHashes(meta, options, system).safetyHash,
        )
        // A new install secret (keystore reset, migration failure,
        // per-process fallback) is a different wire identity.
        PromptCachePolicy.installSafetySecret("b".repeat(64))
        val rotated = PromptCachePolicy.diagnosticHashes(meta, options, system)
        assertNotEquals(first.safetyHash, rotated.safetyHash)
        assertEquals(first.keyHash, rotated.keyHash)
        // Strip 2 removes safety_identifier from the wire: absent
        // sentinel, independent of the installed secret.
        val stripped = PromptCachePolicy.diagnosticHashes(
            meta, options.copy(cacheStrip = 2), system)
        PromptCachePolicy.installSafetySecret("c".repeat(64))
        assertEquals(
            stripped.safetyHash,
            PromptCachePolicy.diagnosticHashes(meta, options.copy(cacheStrip = 2), system)
                .safetyHash,
        )
        // Anthropic metadata.user_id is the same identity, hashed.
        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6")
        val anthropicHash = PromptCachePolicy.diagnosticHashes(anthropic, options, system)
        PromptCachePolicy.installSafetySecret("d".repeat(64))
        assertNotEquals(
            anthropicHash.safetyHash,
            PromptCachePolicy.diagnosticHashes(anthropic, options, system).safetyHash,
        )
        // A gateway that never receives it hashes the absent sentinel
        // regardless of secret.
        val gateway = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://gateway.example/v1", "some-model")
        val gatewayHash = PromptCachePolicy.diagnosticHashes(gateway, options, system)
        PromptCachePolicy.installSafetySecret("e".repeat(64))
        assertEquals(
            gatewayHash.safetyHash,
            PromptCachePolicy.diagnosticHashes(gateway, options, system).safetyHash,
        )
        assertFalse(gatewayHash.safetyHash.isBlank())
    }

    @Test fun `temperature spellings that differ on the wire differ in params hash`() {
        val meta = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1")
        val positive = PromptCachePolicy.diagnosticHashes(
            meta, RequestOptions(temperature = 0.0), system)
        val negative = PromptCachePolicy.diagnosticHashes(
            meta, RequestOptions(temperature = -0.0), system)
        val absent = PromptCachePolicy.diagnosticHashes(meta, RequestOptions(), system)
        assertNotEquals(positive.paramsHash, negative.paramsHash)
        assertNotEquals(positive.paramsHash, absent.paramsHash)
        assertEquals(
            positive.paramsHash,
            PromptCachePolicy.diagnosticHashes(meta, RequestOptions(temperature = 0.0), system)
                .paramsHash,
        )
    }

    @Test fun `built in headers are part of header identity`() {
        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6")
        val compat = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.anthropic.com", "claude-sonnet-4-6")
        assertNotEquals(
            PromptCachePolicy.headersHash(anthropic),
            PromptCachePolicy.headersHash(compat),
        )
        val openRouter = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://openrouter.ai/api/v1", "some-model")
        val plain = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://gateway.example/v1", "some-model")
        assertNotEquals(
            PromptCachePolicy.headersHash(openRouter),
            PromptCachePolicy.headersHash(plain),
        )
        // Custom header order does not move the hash; values do.
        val ordered = plain.copy(headers = listOf(
            ProviderHeader("X-One", "1"), ProviderHeader("X-Two", "2")))
        val permuted = plain.copy(headers = listOf(
            ProviderHeader("x-two", "2"), ProviderHeader("x-one", "1")))
        assertEquals(
            PromptCachePolicy.headersHash(ordered),
            PromptCachePolicy.headersHash(permuted),
        )
        assertNotEquals(
            PromptCachePolicy.headersHash(ordered),
            PromptCachePolicy.headersHash(
                plain.copy(headers = listOf(ProviderHeader("X-One", "changed")))),
        )
    }

    @Test fun `field order hash signs ordering template not request shape`() {
        val meta = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(cacheKey = "sess-1", temperature = 0.2)
        val first = PromptCachePolicy.diagnosticHashes(
            meta, options, system, tools(schemaA))
        assertFalse(first.fieldOrderHash.isBlank())
        assertEquals(
            PromptCachePolicy.FIELD_ORDER_HASH_HEX_CHARS,
            first.fieldOrderHash.length)
        // Shape is not order: schema permutation or property change,
        // tools appearing/disappearing, temperature appearing, and
        // strip 2 dropping key/retention/safety all serialize in the
        // same field order, so none of them move this hash. Params
        // and strip identity still name those changes (asserted in
        // CacheByteStabilityTest).
        for (hashes in listOf(
            PromptCachePolicy.diagnosticHashes(
                meta, options, system, tools(schemaPermuted)),
            PromptCachePolicy.diagnosticHashes(
                meta, options.copy(temperature = null), system,
                tools(schemaA)),
            PromptCachePolicy.diagnosticHashes(
                meta, options.copy(cacheStrip = 2), system,
                tools(schemaA)),
            PromptCachePolicy.diagnosticHashes(
                meta, options, system, emptyList()),
            PromptCachePolicy.diagnosticHashes(meta, options, "", tools(schemaA)),
        )) {
            assertEquals(first.fieldOrderHash, hashes.fieldOrderHash)
        }
        // A different wire is a different ordering template.
        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC,
            "https://api.anthropic.com", "claude-sonnet-4-6")
        assertNotEquals(
            first.fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                anthropic, options, system, tools(schemaA)).fieldOrderHash,
        )
        // GPT-6 with tools reroutes Chat to Responses inside the
        // provider, so its diagnostic must sign the Responses
        // template; without tools it stays on the Chat template.
        val gpt6Chat = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT,
            "https://api.openai.com/v1", "gpt-6.1-sol")
        val gpt6Responses = gpt6Chat.copy(type = ProviderType.OPENAI_RESPONSES)
        assertEquals(
            PromptCachePolicy.diagnosticHashes(
                gpt6Responses, options, system, tools(schemaA)).fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                gpt6Chat, options, system, tools(schemaA)).fieldOrderHash,
        )
        assertNotEquals(
            PromptCachePolicy.diagnosticHashes(
                gpt6Responses, options, system, emptyList()).fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                gpt6Chat, options, system, emptyList()).fieldOrderHash,
        )

        // Template alignment: every real body's top-level keys are a
        // subsequence of its wire template, across endpoint variants
        // whose optional fields differ (Meta cache fields, OpenAI
        // max_completion_tokens, local host without stream_options,
        // OpenRouter-Claude cache_control, ChatGPT namespace
        // wrapper, Anthropic metadata, Gemini thinkingConfig). A
        // builder field the template does not model, or a reorder,
        // fails here instead of silently diverging.
        fun assertTemplateOrder(wire: ProviderType, body: JsonObject) {
            val templateKeys =
                PromptCachePolicy.fieldOrderTemplate(wire).keys.toList()
            assertEquals(
                body.keys.toList(),
                templateKeys.filter { it in body.keys },
            )
        }
        val high = options.copy(
            thinking = com.androidharness.app.agent.ThinkingLevel.HIGH)
        assertTemplateOrder(
            ProviderType.OPENAI_RESPONSES,
            OpenAiResponsesProvider(client, json).buildRequestBody(
                meta, system, messages, tools(schemaA), high))
        assertTemplateOrder(
            ProviderType.OPENAI_RESPONSES,
            com.androidharness.app.chatgpt.ChatGptProvider(
                { _, _ -> "fixture" }, client).body(
                ProviderConfig(
                    "chatgpt:fixture", "ChatGPT",
                    ProviderType.OPENAI_RESPONSES,
                    "https://untrusted.invalid/v1", "account-model"),
                system, messages, tools(schemaA), high))
        val compat = OpenAiCompatProvider(client, json)
        for (config in listOf(
            ProviderConfig(
                "p", "P", ProviderType.OPENAI_COMPAT,
                "https://api.meta.ai/v1", "muse-ember-1.1"),
            ProviderConfig(
                "p", "P", ProviderType.OPENAI_COMPAT,
                "https://api.openai.com/v1", "gpt-5.5"),
            ProviderConfig(
                "p", "P", ProviderType.OPENAI_COMPAT,
                "http://127.0.0.1:8080/v1", "qwen3-32b"),
            ProviderConfig(
                "p", "P", ProviderType.OPENAI_COMPAT,
                "https://openrouter.ai/api/v1",
                "anthropic/claude-sonnet-4.6"),
            ProviderConfig(
                "p", "P", ProviderType.OPENAI_COMPAT,
                "https://api.deepseek.com/v1", "deepseek-v4-flash"),
        )) {
            assertTemplateOrder(
                ProviderType.OPENAI_COMPAT,
                compat.buildRequestBody(
                    config, system, messages, tools(schemaA),
                    high.copy(forceThinkingOff = true)))
        }
        assertTemplateOrder(
            ProviderType.ANTHROPIC,
            AnthropicProvider(client, json).buildRequestBody(
                anthropic, system, messages, tools(schemaA), high))
        val gemini = ProviderConfig(
            "p", "P", ProviderType.GEMINI,
            "https://generativelanguage.googleapis.com/v1beta",
            "gemini-3-pro")
        assertTemplateOrder(
            ProviderType.GEMINI,
            GeminiProvider(client, json).buildRequestBody(
                gemini, system, messages, tools(schemaA), high))

        // Nested templates match construction order, and the schema
        // placeholder proves the deep-sort rule is in the signature:
        // written zeta,alpha, signed alpha,zeta on every wire.
        val compatTemplate =
            PromptCachePolicy.fieldOrderTemplate(ProviderType.OPENAI_COMPAT)
        assertEquals(
            listOf("alpha", "zeta"),
            compatTemplate["tools"]!!.jsonArray[0].jsonObject["function"]!!
                .jsonObject["parameters"]!!.jsonObject.keys.toList(),
        )
        assertEquals(
            listOf("type", "function", "cache_control"),
            compatTemplate["tools"]!!.jsonArray[0].jsonObject.keys.toList(),
        )
        assertEquals(
            listOf("effort", "enabled", "max_tokens"),
            compatTemplate["reasoning"]!!.jsonObject.keys.toList(),
        )
        val anthropicTemplate =
            PromptCachePolicy.fieldOrderTemplate(ProviderType.ANTHROPIC)
        assertEquals(
            listOf("alpha", "zeta"),
            anthropicTemplate["tools"]!!.jsonArray[0].jsonObject["input_schema"]!!
                .jsonObject.keys.toList(),
        )
        assertEquals(
            listOf("name", "description", "input_schema", "cache_control"),
            anthropicTemplate["tools"]!!.jsonArray[0].jsonObject.keys.toList(),
        )
        val geminiTemplate =
            PromptCachePolicy.fieldOrderTemplate(ProviderType.GEMINI)
        assertEquals(
            listOf("maxOutputTokens", "temperature", "thinkingConfig"),
            geminiTemplate["generationConfig"]!!.jsonObject.keys.toList(),
        )
        assertEquals(
            listOf("thinkingLevel", "thinkingBudget", "includeThoughts"),
            geminiTemplate["generationConfig"]!!.jsonObject["thinkingConfig"]!!
                .jsonObject.keys.toList(),
        )

        // Actual-body signature: canonical ordering makes top-level
        // and schema permutations identical; a nested non-schema
        // reorder is a different signature.
        val body = OpenAiResponsesProvider(client, json).buildRequestBody(
            meta, system, messages, tools(schemaA), options)
        val permutedBody = OpenAiResponsesProvider(client, json).buildRequestBody(
            meta, system, messages, tools(schemaPermuted), options)
        assertEquals(
            CanonicalRequestOrder.orderSignature(body),
            CanonicalRequestOrder.orderSignature(permutedBody),
        )
        val nestedA = JsonObject(linkedMapOf(
            "metadata" to JsonObject(linkedMapOf(
                "user_id" to JsonPrimitive("x"), "other" to JsonPrimitive(1))),
            "model" to JsonPrimitive("m"),
        ))
        val nestedB = JsonObject(linkedMapOf(
            "model" to JsonPrimitive("m"),
            "metadata" to JsonObject(linkedMapOf(
                "other" to JsonPrimitive(1), "user_id" to JsonPrimitive("x"))),
        ))
        assertNotEquals(
            CanonicalRequestOrder.orderSignature(nestedA),
            CanonicalRequestOrder.orderSignature(nestedB),
        )
        // Canonical top-level ordering does not hide the nested
        // reorder: signatures still differ after apply().
        assertNotEquals(
            CanonicalRequestOrder.orderSignature(CanonicalRequestOrder.apply(nestedA)),
            CanonicalRequestOrder.orderSignature(CanonicalRequestOrder.apply(nestedB)),
        )
    }

    @Test fun `metadata user id hash named and only where sent`() {
        val options = RequestOptions(cacheKey = "sess-1")
        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC,
            "https://api.anthropic.com", "claude-sonnet-4-6")
        PromptCachePolicy.installSafetySecret("a".repeat(64))
        val first = PromptCachePolicy.diagnosticHashes(anthropic, options, system)
        assertFalse(first.metadataUserIdHash.isBlank())
        // Rotation moves metadataUserId (and safety, same value).
        PromptCachePolicy.installSafetySecret("b".repeat(64))
        val rotated = PromptCachePolicy.diagnosticHashes(anthropic, options, system)
        assertNotEquals(first.metadataUserIdHash, rotated.metadataUserIdHash)
        assertNotEquals(first.safetyHash, rotated.safetyHash)
        // Meta OpenAI wires send safety_identifier, not
        // metadata.user_id: absent sentinel, secret-independent.
        val meta = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val metaHash = PromptCachePolicy.diagnosticHashes(meta, options, system)
        PromptCachePolicy.installSafetySecret("c".repeat(64))
        assertEquals(
            metaHash.metadataUserIdHash,
            PromptCachePolicy.diagnosticHashes(meta, options, system)
                .metadataUserIdHash,
        )
        assertNotEquals(
            metaHash.safetyHash,
            PromptCachePolicy.diagnosticHashes(meta, options, system).safetyHash,
        )
        // Anthropic-wire gateway never receives it: absent sentinel.
        val gateway = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC,
            "https://gateway.example/v1", "claude-sonnet-4-6")
        val gatewayHash = PromptCachePolicy.diagnosticHashes(gateway, options, system)
        PromptCachePolicy.installSafetySecret("d".repeat(64))
        assertEquals(
            gatewayHash.metadataUserIdHash,
            PromptCachePolicy.diagnosticHashes(gateway, options, system)
                .metadataUserIdHash,
        )
    }
}
