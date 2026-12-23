package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    @Test fun `field order hash covers top level nested and schema order`() {
        val meta = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(cacheKey = "sess-1", temperature = 0.2)
        val first = PromptCachePolicy.diagnosticHashes(
            meta, options, system, tools(schemaA))
        assertFalse(first.fieldOrderHash.isBlank())
        // Schema key permutation is deep-sorted on the wire, so the
        // field-order shape must not move either.
        assertEquals(
            first.fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                meta, options, system, tools(schemaPermuted)).fieldOrderHash,
        )
        // A field appearing (temperature) or disappearing (strip 2
        // drops key/retention/safety) is a different order shape.
        assertNotEquals(
            first.fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                meta, options.copy(temperature = null), system,
                tools(schemaA)).fieldOrderHash,
        )
        assertNotEquals(
            first.fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                meta, options.copy(cacheStrip = 2), system,
                tools(schemaA)).fieldOrderHash,
        )
        // Tools appearing changes the shape; wire type changes it.
        assertNotEquals(
            first.fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                meta, options, system, emptyList()).fieldOrderHash,
        )
        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC,
            "https://api.anthropic.com", "claude-sonnet-4-6")
        assertNotEquals(
            first.fieldOrderHash,
            PromptCachePolicy.diagnosticHashes(
                anthropic, options, system, tools(schemaA)).fieldOrderHash,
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
