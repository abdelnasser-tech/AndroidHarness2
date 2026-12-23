package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.GenerationMetadata
import com.androidharness.app.core.ProviderMessageState
import com.androidharness.app.core.Role
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesInputDedupeTest {
    private val provider = OpenAiResponsesProvider(okhttp3.OkHttpClient(), ProviderFactory.json)
    private val config = ProviderConfig(
        "p1", "Meta", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1")

    private fun reasoning(id: String, summary: String = "s"): JsonObject = buildJsonObject {
        put("type", "reasoning"); put("id", id); put("summary", summary)
    }

    private fun assistant(text: String, vararg items: JsonObject): ChatMessage {
        val base = ChatMessage(role = Role.ASSISTANT, text = text)
        val state = ProviderMessageState.of(config, "responses", items.toList()).boundTo(base)
        return base.copy(generation = GenerationMetadata(state = state))
    }

    @Test
    fun `duplicate reasoning id dedupes in main send keeping first`() {
        val body = provider.buildRequestBody(
            config, "sys",
            listOf(
                ChatMessage(role = Role.USER, text = "hi"),
                assistant("one", reasoning("rs_dup", "first")),
                assistant("two", reasoning("rs_dup", "second")),
            ),
            emptyList(), RequestOptions(),
        )
        val input = body["input"]!!.jsonArray.map { it.jsonObject }
        val reasoningItems = input.filter {
            it["type"]?.jsonPrimitive?.content == "reasoning"
        }
        assertEquals(1, reasoningItems.size)
        assertEquals("first", reasoningItems.single()["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun `differing duplicate content keeps first and counts differing`() {
        val result = ResponsesInputDedupe.dedupe(
            listOf(reasoning("rs_a", "first"), reasoning("rs_a", "changed")))
        assertEquals(1, result.items.size)
        assertEquals("first", result.items.single()["summary"]!!.jsonPrimitive.content)
        assertEquals(1, result.duplicateCount)
        assertEquals(1, result.firstDuplicateIndex)
        assertEquals(1, result.differingCount)
        assertEquals(listOf("reasoning"), result.duplicateTypes)
        assertEquals("responsesDedupe(1,1)", result.label)
    }

    @Test
    fun `no duplicate leaves exact prefix unchanged`() {
        val items = listOf(
            reasoning("rs_a"),
            buildJsonObject {
                put("type", "function_call"); put("call_id", "call_1")
                put("name", "read_file"); put("arguments", "{}")
            },
            buildJsonObject {
                put("type", "function_call_output"); put("call_id", "call_1")
                put("output", "body")
            },
            reasoning("rs_b"),
        )
        val result = ResponsesInputDedupe.dedupe(items)
        assertEquals(items, result.items)
        assertEquals(0, result.duplicateCount)
        assertEquals(null, result.label)
    }

    @Test
    fun `duplicate tool call and output ids dedupe within each side`() {
        fun call() = buildJsonObject {
            put("type", "function_call"); put("call_id", "call_1")
            put("name", "read_file"); put("arguments", "{}")
        }
        fun output() = buildJsonObject {
            put("type", "function_call_output"); put("call_id", "call_1"); put("output", "x")
        }
        val result = ResponsesInputDedupe.dedupe(listOf(call(), call(), output(), output()))
        assertEquals(2, result.items.size)
        assertEquals(2, result.duplicateCount)
    }

    @Test
    fun `message sanitize strips later duplicate state and persistence repair`() {
        val messages = listOf(
            assistant("one", reasoning("rs_dup")),
            assistant("two", reasoning("rs_dup")),
        )
        val cleaned = ResponsesInputDedupe.sanitizeMessages(messages)
        assertEquals(1, cleaned.duplicateCount)
        assertEquals(1, cleaned.firstDuplicateMessageIndex)
        assertEquals(1, cleaned.messages[0].generation.state!!.items.size)
        assertEquals(0, cleaned.messages[1].generation.state!!.items.size)
        // ProviderMessageState.of never stores duplicates again.
        val state = ProviderMessageState.of(
            config, "responses", listOf(reasoning("rs_x"), reasoning("rs_x")))
        assertEquals(1, state.items.size)
        // Stored duplicate state repairs on decode.
        val stored = GenerationMetadata(state = state.copy(
            items = listOf(reasoning("rs_y"), reasoning("rs_y"))))
        val repaired = GenerationMetadata.decode(GenerationMetadata.encode(stored))
        assertEquals(1, repaired.state!!.items.size)
    }

    @Test
    fun `error sanitization redacts raw item ids`() {
        val raw = "HTTP 400 Duplicate item found with id rs_abc123XYZ. " +
            "Remove duplicate items from your input and try again"
        assertTrue(ResponsesInputDedupe.isDuplicateItemError(raw))
        val clean = ResponsesInputDedupe.sanitizeError(raw)
        assertFalse(clean.contains("rs_abc123XYZ"))
        assertTrue(clean.contains("[item id]"))
    }

    @Test
    fun `cache diagnostics keep dedupe label and identity field`() {
        assertEquals(
            "append(+1)+responsesDedupe(2,5)",
            CacheDiagnostics.sanitizeFirstDiff("append(+1)+responsesDedupe(2,5)"))
        assertEquals(
            "responsesDedupe=2->5",
            CacheDiagnostics.sanitizeIdentityDetail("responsesDedupe=2->5"))
    }
}
