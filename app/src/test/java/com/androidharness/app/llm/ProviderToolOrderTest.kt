package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Providers must preserve caller tool order. DeferredTools appends loaded schemas
 * after a stable head; re-sorting by name inserts a loaded schema mid-list and
 * breaks the provider prompt-cache prefix for everything after it.
 */
class ProviderToolOrderTest {
    private val json = ProviderFactory.json
    private val client = okhttp3.OkHttpClient()
    private val messages = listOf(ChatMessage(role = Role.USER, text = "hi"))
    // Head in name order, then loaded tools appended in first-use order (not name order).
    private val head = listOf("edit_file", "read_file", "shell", "tool_search")
    private val loaded = listOf("read_logcat", "alarm_set")
    private fun schemas(names: List<String>) = names.map { ToolSchema(it, "Does $it.", JsonObject(emptyMap())) }
    private fun config(type: ProviderType) = ProviderConfig("p", "P", type, "https://api.meta.ai/v1", "muse-ember-1.1")

    private fun names(body: JsonObject, nested: Boolean = false): List<String> {
        val tools = body["tools"]!!.jsonArray
        return if (nested) tools.first().jsonObject["functionDeclarations"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        else tools.map {
            val o = it.jsonObject
            (o["name"] ?: o["function"]!!.jsonObject["name"])!!.jsonPrimitive.content
        }
    }

    @Test fun `every wire preserves append-only tool order and prefix bytes`() {
        val before = schemas(head)
        val after = schemas(head + loaded)
        val bodies = listOf(
            OpenAiCompatProvider(client, json).buildRequestBody(config(ProviderType.OPENAI_COMPAT), "sys", messages, before, RequestOptions()) to
                OpenAiCompatProvider(client, json).buildRequestBody(config(ProviderType.OPENAI_COMPAT), "sys", messages, after, RequestOptions()),
            OpenAiResponsesProvider(client, json).buildRequestBody(config(ProviderType.OPENAI_RESPONSES), "sys", messages, before, RequestOptions()) to
                OpenAiResponsesProvider(client, json).buildRequestBody(config(ProviderType.OPENAI_RESPONSES), "sys", messages, after, RequestOptions()),
            AnthropicProvider(client, json).buildRequestBody(config(ProviderType.ANTHROPIC), "sys", messages, before, RequestOptions()) to
                AnthropicProvider(client, json).buildRequestBody(config(ProviderType.ANTHROPIC), "sys", messages, after, RequestOptions()),
        )
        bodies.forEach { (b, a) ->
            assertEquals(head, names(b))
            assertEquals(head + loaded, names(a))
            // Earlier tool entries are byte-identical entries at the head of the later list.
            val bTools = b["tools"]!!.jsonArray.map { it.toString() }
            val aTools = a["tools"]!!.jsonArray.map { it.toString() }
            assertEquals(bTools, aTools.take(bTools.size))
        }
        val gBefore = GeminiProvider(client, json).buildRequestBody(config(ProviderType.GEMINI), "sys", messages, before, RequestOptions())
        val gAfter = GeminiProvider(client, json).buildRequestBody(config(ProviderType.GEMINI), "sys", messages, after, RequestOptions())
        assertEquals(head, names(gBefore, nested = true))
        assertEquals(head + loaded, names(gAfter, nested = true))
    }

    @Test fun `anthropic tools breakpoint stays anchored on tool_search after a load`() {
        val body = AnthropicProvider(client, json).buildRequestBody(
            config(ProviderType.ANTHROPIC), "sys", messages, schemas(head + loaded), RequestOptions())
        val tools = body["tools"]!!.jsonArray.map { it.jsonObject }
        val marked = tools.filter { it.containsKey("cache_control") }.map { it["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("tool_search"), marked)
        assertTrue(tools.last()["name"]!!.jsonPrimitive.content == "alarm_set")
    }
}
