package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.GenerationMetadata
import com.androidharness.app.core.ProviderMessageState
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test

/**
 * Byte-stability regression tests for the cache-adoption
 * fieldOrder=changed / routingKey=changed audit (device report
 * 2026-12-24: app update + compaction, system/tools/history/tail
 * changed, wire/endpoint/model/headers same).
 *
 * Identical logical requests must serialize byte-for-byte identically
 * across a rebuild and across a simulated restart (fresh provider
 * instances, tool schemas re-parsed from persisted text in a
 * different key order, provider state round-tripped through its
 * persisted encoding, safety secret reinstalled). The routing key
 * must not move when only the system tail past the routing head
 * changes, and must move when the head itself changes.
 */
class CacheByteStabilityTest {
    private val client = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val system = "You are a careful agent. ".repeat(400)

    private fun messages() = listOf(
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

    // Same schema as persisted/reloaded with every object level in a
    // different key order, as a snapshot written by another build or
    // an MCP server could spell it.
    private val schemaPermuted =
        """{"required":["zeta"],"properties":{"alpha":{"type":"number"},"zeta":{"type":"string"}},"type":"object"}"""

    @Before fun installSafety() =
        PromptCachePolicy.installSafetySecret("a".repeat(64))

    @After fun clearSafety() = PromptCachePolicy.clearSafetySecretForTest()

    private fun streamedBytes(body: JsonObject): List<Byte> =
        Buffer().also { body.toStreamingRequestBody().writeTo(it) }
            .readByteArray().toList()

    private fun assertByteStable(first: JsonObject, second: JsonObject) {
        assertEquals(first.toString(), second.toString())
        assertEquals(first.keys.toList(), second.keys.toList())
        assertEquals(streamedBytes(first), streamedBytes(second))
        assertEquals(
            first.toString().toByteArray(Charsets.UTF_8).size.toLong(),
            second.toStreamingRequestBody().contentLength(),
        )
    }

    @Test fun `all wires byte identical across rebuild and simulated restart`() {
        val options = RequestOptions(cacheKey = "sess-1", temperature = 0.2)

        val metaChat = ProviderConfig(
            "p", "P", ProviderType.OPENAI_COMPAT, "https://api.meta.ai/v1", "muse-ember-1.1")
        assertByteStable(
            OpenAiCompatProvider(client, json).buildRequestBody(
                metaChat, system, messages(), tools(schemaA), options),
            // Simulated restart: fresh provider, schema re-parsed in
            // permuted key order, fresh options, secret reinstalled.
            OpenAiCompatProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
                .buildRequestBody(
                    metaChat, system, messages(), tools(schemaPermuted),
                    RequestOptions(cacheKey = "sess-1", temperature = 0.2)),
        )

        val metaResponses = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1")
        assertByteStable(
            OpenAiResponsesProvider(client, json).buildRequestBody(
                metaResponses, system, messages(), tools(schemaA), options),
            OpenAiResponsesProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
                .buildRequestBody(
                    metaResponses, system, messages(), tools(schemaPermuted), options),
        )

        val anthropic = ProviderConfig(
            "p", "P", ProviderType.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6")
        assertByteStable(
            AnthropicProvider(client, json).buildRequestBody(
                anthropic, system, messages(), tools(schemaA), options),
            AnthropicProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
                .buildRequestBody(
                    anthropic, system, messages(), tools(schemaPermuted), options),
        )

        val gemini = ProviderConfig(
            "p", "P", ProviderType.GEMINI,
            "https://generativelanguage.googleapis.com/v1beta", "gemini-3-pro")
        assertByteStable(
            GeminiProvider(client, json).buildRequestBody(
                gemini, system, messages(), tools(schemaA), options),
            GeminiProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
                .buildRequestBody(
                    gemini, system, messages(), tools(schemaPermuted), options),
        )
    }

    @Test fun `provider state replay byte identical after persisted round trip`() {
        val config = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1")
        val assistant = ChatMessage(
            Role.ASSISTANT, "", toolCalls = listOf(
                ToolCallData("c1", "shell", """{"cmd":"ls"}"""),
            ),
        )
        // Server-supplied reasoning item in non-alphabetical key order:
        // replay must preserve it exactly, in memory and after the
        // persisted encode/decode a restart performs.
        val item = JsonObject(linkedMapOf(
            "summary" to JsonArray(emptyList()),
            "type" to JsonPrimitive("reasoning"),
            "id" to JsonPrimitive("rs_1"),
            "encrypted_content" to JsonPrimitive("opaque"),
        ))
        val live = assistant.copy(
            generation = GenerationMetadata(
                ProviderMessageState.of(config, "responses", listOf(item)).boundTo(assistant)),
        )
        val restored = assistant.copy(
            generation = GenerationMetadata.decode(
                GenerationMetadata.encode(live.generation)),
        )
        fun history(turn: ChatMessage) = listOf(
            ChatMessage(Role.USER, "first question"),
            turn,
            ChatMessage(Role.TOOL, "output", toolCallId = "c1", toolName = "shell"),
            ChatMessage(Role.USER, "second question"),
        )
        val provider = OpenAiResponsesProvider(client, json)
        val before = provider.buildRequestBody(
            config, system, history(live), tools(schemaA), RequestOptions())
        val after = OpenAiResponsesProvider(OkHttpClient(), json).buildRequestBody(
            config, system, history(restored), tools(schemaA), RequestOptions())
        assertByteStable(before, after)
        val replayed = after["input"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["type"] == JsonPrimitive("reasoning") }
        assertEquals(
            listOf("summary", "type", "id", "encrypted_content"),
            replayed.keys.toList(),
        )
    }

    @Test fun `routing key stable when only system tail changes`() {
        val head = "h".repeat(PromptCachePolicy.ROUTING_HEAD_CHARS)
        val tailA = head + "catalog A, memory A, repo map A"
        val tailB = head + "catalog B, memory B, repo map B, longer tail"
        // Head identical: no spurious re-route across adoption,
        // compaction, or a tail rebuild.
        assertEquals(
            PromptCachePolicy.routingHeadHash(tailA),
            PromptCachePolicy.routingHeadHash(tailB),
        )
        assertEquals(
            PromptCachePolicy.metaKey(
                "muse-ember-1.1", "responses", "main",
                PromptCachePolicy.routingHeadHash(tailA)),
            PromptCachePolicy.metaKey(
                "muse-ember-1.1", "responses", "main",
                PromptCachePolicy.routingHeadHash(tailB)),
        )
        // A change at the last head char re-routes; a change at the
        // first tail char does not.
        val headChanged = head.dropLast(1) + "x" + "catalog A"
        assertNotEquals(
            PromptCachePolicy.routingHeadHash(tailA),
            PromptCachePolicy.routingHeadHash(headChanged),
        )
        // Class spelling is normalized, so case/whitespace from a
        // settings round trip cannot mint a new key.
        assertEquals(
            PromptCachePolicy.metaKey(
                "muse-ember-1.1", "chat", "main",
                PromptCachePolicy.routingHeadHash(tailA)),
            PromptCachePolicy.metaKey(
                "muse-ember-1.1", "chat", " Main ",
                PromptCachePolicy.routingHeadHash(tailA)),
        )
        // Diagnostic key hash agrees: tail-only change reads same,
        // head change reads changed.
        val config = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(cacheKey = "sess-1")
        assertEquals(
            PromptCachePolicy.diagnosticHashes(config, options, tailA).keyHash,
            PromptCachePolicy.diagnosticHashes(config, options, tailB).keyHash,
        )
        assertNotEquals(
            PromptCachePolicy.diagnosticHashes(config, options, tailA).keyHash,
            PromptCachePolicy.diagnosticHashes(config, options, headChanged).keyHash,
        )
        // Derived session identity (no supplied session id) follows
        // the same head rule across a simulated restart.
        val derived = PromptCachePolicy.derivedSessionIdentity(tailA, "muse-ember-1.1", "main")
        PromptCachePolicy.clearSafetySecretForTest()
        PromptCachePolicy.installSafetySecret("a".repeat(64))
        assertEquals(
            derived,
            PromptCachePolicy.derivedSessionIdentity(tailB, "muse-ember-1.1", "main"),
        )
        assertNotEquals(
            derived,
            PromptCachePolicy.derivedSessionIdentity(headChanged, "muse-ember-1.1", "main"),
        )
    }

    @Test fun `field order hash ignores shape while canonical order is unchanged`() {
        // Regression for the audited report: fieldOrderHash used to
        // sign the whole shape (each tool schema's key paths in tool
        // order), so a tool-set change during adoption/compaction
        // flipped fieldOrder=changed even though the canonical
        // top-level field order on the wire was unchanged. It now
        // signs the wire's ordering template only; shape changes
        // diff under their own identity components.
        val config = ProviderConfig(
            "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1")
        val options = RequestOptions(cacheKey = "sess-1", temperature = 0.2)
        val oneTool = tools(schemaA)
        val twoTools = oneTool + ToolSchema(
            "read_file", "Read a file",
            Json.parseToJsonElement(
                """{"type":"object","properties":{"path":{"type":"string"}}}""",
            ).jsonObject,
        )
        val first = PromptCachePolicy.diagnosticHashes(config, options, system, oneTool)
        assertEquals(
            PromptCachePolicy.FIELD_ORDER_HASH_HEX_CHARS, first.fieldOrderHash.length)
        // Schema key permutation, tool-set growth, tool removal,
        // temperature appearing, strip dropping cache fields, and a
        // blank system are shape, not order: same hash across
        // rebuild and simulated restart (fresh options each time).
        for (hashes in listOf(
            PromptCachePolicy.diagnosticHashes(
                config, options, system, tools(schemaPermuted)),
            PromptCachePolicy.diagnosticHashes(config, options, system, twoTools),
            PromptCachePolicy.diagnosticHashes(config, options, system, emptyList()),
            PromptCachePolicy.diagnosticHashes(
                config, RequestOptions(cacheKey = "sess-1"), system, oneTool),
            PromptCachePolicy.diagnosticHashes(
                config, options.copy(cacheStrip = 2), system, oneTool),
            PromptCachePolicy.diagnosticHashes(config, options, "", oneTool),
        )) {
            assertEquals(first.fieldOrderHash, hashes.fieldOrderHash)
        }
        // Identity stays honest: the shape changes above still move
        // the components that own them.
        assertNotEquals(
            first.paramsHash,
            PromptCachePolicy.diagnosticHashes(
                config, RequestOptions(cacheKey = "sess-1"), system, oneTool)
                .paramsHash,
        )
        assertNotEquals(
            first.stripHash,
            PromptCachePolicy.diagnosticHashes(
                config, options.copy(cacheStrip = 2), system, oneTool)
                .stripHash,
        )
        val provider = OpenAiResponsesProvider(client, json)
        assertEquals(
            provider.buildRequestBody(config, system, messages(), oneTool, options)
                .keys.toList(),
            provider.buildRequestBody(config, system, messages(), twoTools, options)
                .keys.toList(),
        )
    }

    @Test fun `cel mapping patch byte stable including objects inside arrays`() {
        // CEL map iteration order is not a contract; objects nested
        // inside a patch array bypass merge() key sorting, so the
        // evaluated patch itself must already be key-sorted at every
        // level for the merged request to be byte-stable.
        val expression =
            """{"zeta": 1, "extra": [{"zeta": 1, "alpha": 2}], "alpha": {"y": 1, "b": 2}}"""
        val first = ReasoningMapping.evaluate(expression, "max")
        val second = ReasoningMapping.evaluate(expression, "max")
        assertEquals(first.toString(), second.toString())
        assertEquals(listOf("alpha", "extra", "zeta"), first.keys.toList())
        assertEquals(
            listOf("alpha", "zeta"),
            first["extra"]!!.jsonArray[0].jsonObject.keys.toList(),
        )
        assertEquals(
            listOf("b", "y"),
            first["alpha"]!!.jsonObject.keys.toList(),
        )
        val body = Json.parseToJsonElement(
            """{"model":"m","prompt_cache_key":"keep","messages":[],"stream":true}""",
        ).jsonObject
        assertEquals(
            ReasoningMapping.mergeProtected(body, first).toString(),
            ReasoningMapping.mergeProtected(body, second).toString(),
        )
    }
}
