package com.androidharness.app.llm

import com.androidharness.app.agent.ThinkingLevel
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class OpenAiResponsesProviderTest {

    private val json = ProviderFactory.json
    private val provider = OpenAiResponsesProvider(okhttp3.OkHttpClient(), json)
    private val config = ProviderConfig("p1", "OpenAI", ProviderType.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.6")

    private fun el(payload: String) = json.parseToJsonElement(payload)

    @Test
    fun `omitted cache count differs from explicit zero`() {
        fun usage(details: String): StreamEvent.Usage = provider.parseEvent(
            el("""{"type":"response.completed","response":{"usage":{"input_tokens":100,"output_tokens":5$details}}}"""),
            linkedMapOf(),
        ).filterIsInstance<StreamEvent.Usage>().single()
        assertFalse(usage("").cacheReported)
        assertTrue(usage(""", "input_tokens_details":{"cached_tokens":0}""").cacheReported)
    }

    @Test
    fun `request body is stateless with instructions and flattened tool schema`() {
        val body = provider.buildRequestBody(
            config = config,
            systemPrompt = "You are helpful.",
            messages = listOf(ChatMessage(role = Role.USER, text = "hi")),
            tools = listOf(
                ToolSchema(
                    name = "read_file",
                    description = "Read a file",
                    parametersJson = json.parseToJsonElement("""{"type":"object"}""").jsonObject,
                ),
            ),
            options = RequestOptions(thinking = ThinkingLevel.HIGH),
        )

        assertEquals("gpt-5.6", body["model"]!!.jsonPrimitive.content)
        assertEquals(false, body["store"]!!.jsonPrimitive.content.toBoolean())
        // Stateless by construction: full history resent, no server-side
        // continuation handle ever sent, so store:false cannot conflict
        // with an endpoint expecting stateful continuation.
        assertNull(body["previous_response_id"])
        assertEquals("You are helpful.", body["instructions"]!!.jsonPrimitive.content)
        // Static family table: gpt-5 → effort "high".
        assertEquals("high", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals("auto", body["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)

        val tool = body["tools"]!!.jsonArray.first().jsonObject
        assertEquals("function", tool["type"]!!.jsonPrimitive.content)
        assertEquals("read_file", tool["name"]!!.jsonPrimitive.content)
        assertFalse(tool["strict"]!!.jsonPrimitive.content.toBoolean())
        // Responses wants the FLATTENED shape, no nested "function" object.
        assertNull(tool["function"])

        val input = body["input"]!!.jsonArray
        assertEquals("user", input.first().jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(
            "input_text",
            input.first().jsonObject["content"]!!.jsonArray.first().jsonObject["type"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `tool calls and results serialize as replayable items`() {
        val body = provider.buildRequestBody(
            config = config,
            systemPrompt = "sys",
            messages = listOf(
                ChatMessage(
                    role = Role.ASSISTANT,
                    text = "let me check",
                    toolCalls = listOf(ToolCallData("call_1", "read_file", """{"path":"a.kt"}""")),
                ),
                ChatMessage(
                    role = Role.TOOL,
                    text = "file body",
                    toolCallId = "call_1",
                    imageData = listOf(com.androidharness.app.core.ImageData("image/png", "base64data")),
                ),
            ),
            tools = emptyList(),
            options = RequestOptions(),
        )
        val input = body["input"]!!.jsonArray.map { it.jsonObject }
        // assistant message + function_call item + function_call_output item +
        // user message carrying the image (bare input_image items 400 on
        // strict gateways: "did not match any supported type")
        assertEquals(4, input.size)
        with(input[1]) {
            assertEquals("function_call", this["type"]!!.jsonPrimitive.content)
            assertEquals("call_1", this["call_id"]!!.jsonPrimitive.content)
            assertEquals("""{"path":"a.kt"}""", this["arguments"]!!.jsonPrimitive.content)
        }
        with(input[2]) {
            assertEquals("function_call_output", this["type"]!!.jsonPrimitive.content)
            assertEquals("call_1", this["call_id"]!!.jsonPrimitive.content)
            assertEquals("file body", this["output"]!!.jsonPrimitive.content)
        }
        with(input[3]) {
            assertEquals("user", this["role"]!!.jsonPrimitive.content)
            val parts = this["content"]!!.jsonArray.map { it.jsonObject }
            assertEquals(2, parts.size)
            assertEquals("input_text", parts[0]["type"]!!.jsonPrimitive.content)
            assertTrue(parts[0]["text"]!!.jsonPrimitive.content.contains("tool_call_id=call_1"))
            assertEquals("input_image", parts[1]["type"]!!.jsonPrimitive.content)
            assertEquals("data:image/png;base64,base64data", parts[1]["image_url"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `streams text reasoning tool calls usage and done in order`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        fun types(payload: String) = provider.parseEvent(el(payload), acc)

        val text = types("""{"type":"response.output_text.delta","delta":"Hel"}""")
        assertEquals(listOf("Hel"), text.filterIsInstance<StreamEvent.TextDelta>().map { it.text })

        val think = types("""{"type":"response.reasoning_summary_text.delta","delta":"hmm"}""")
        assertEquals(listOf("hmm"), think.filterIsInstance<StreamEvent.ThinkingDelta>().map { it.text })

        types("""{"type":"response.output_item.added","item":{"type":"function_call","id":"fc_1","call_id":"call_9","name":"read_file","arguments":""}}""")
        types("""{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\"path\":"}""")
        // Server may never stream deltas; output_item.done carries the full body then.
        types("""{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"\"a.kt\"}"}""")
        types("""{"type":"response.output_item.done","item":{"type":"function_call","id":"fc_1","call_id":"call_9","name":"read_file","arguments":"{}"}}""")

        val end = types("""{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":100,"output_tokens":42,"input_tokens_details":{"cached_tokens":60}}}}""")

        val usage = end.filterIsInstance<StreamEvent.Usage>().single()
        assertEquals(100, usage.inputTokens)
        assertEquals(42, usage.outputTokens)
        assertEquals(60, usage.cachedInputTokens)
        assertTrue(usage.cacheReported)

        val callEvent = end.filterIsInstance<StreamEvent.ToolCallReady>().single()
        assertEquals("call_9", callEvent.call.id)
        assertEquals("read_file", callEvent.call.name)
        assertEquals("""{"path":"a.kt"}""", callEvent.call.argumentsJson)

        // Calls land BEFORE Done, so the engine never sees a bare termination.
        val doneIdx = end.indexOfFirst { it is StreamEvent.Done }
        val callIdx = end.indexOfFirst { it is StreamEvent.ToolCallReady }
        assertTrue(callIdx in 0 until doneIdx)
        assertEquals("stop", (end.last { it is StreamEvent.Done } as StreamEvent.Done).finishReason)
    }

    @Test
    fun `incomplete reports its reason and errors surface as failure`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val incomplete = provider.parseEvent(
            el("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"""),
            acc,
        )
        assertEquals("max_output_tokens", incomplete.filterIsInstance<StreamEvent.Done>().single().finishReason)

        val failed = provider.parseEvent(
            el("""{"type":"response.failed","response":{"error":{"message":"rate limited"}}}"""),
            acc,
        )
        assertEquals("rate limited", failed.filterIsInstance<StreamEvent.Failure>().single().message)
    }

    @Test
    fun `off thinking explicitly sends none when the model supports it`() {
        val body = provider.buildRequestBody(
            config, "sys", listOf(ChatMessage(role = Role.USER, text = "hi")), emptyList(),
            RequestOptions(thinking = ThinkingLevel.OFF),
        )
        assertEquals("none", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertNull(body["reasoning"]!!.jsonObject["summary"])
    }

    @Test
    fun `parallel tool images defer until after every output and broken pairing downgrades`() {
        val body = provider.buildRequestBody(
            config, "sys",
            listOf(
                ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(
                    ToolCallData("a", "shot", "{}"), ToolCallData("b", "read", "{}"))),
                ChatMessage(role = Role.TOOL, text = "img", toolCallId = "a", toolName = "shot",
                    imageData = listOf(com.androidharness.app.core.ImageData("image/png", "bytes-a"))),
                ChatMessage(role = Role.TOOL, text = "text", toolCallId = "b", toolName = "read"),
            ),
            emptyList(), RequestOptions(),
        )
        val input = body["input"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("function_call", "function_call", "function_call_output", "function_call_output", "user"),
            input.map { it["type"]?.jsonPrimitive?.content ?: it["role"]!!.jsonPrimitive.content },
        )
        // Orphan result and missing result never serialize as structured items.
        val broken = provider.buildRequestBody(
            config, "sys",
            listOf(
                ChatMessage(role = Role.TOOL, text = "orphan", toolCallId = "x"),
                ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(ToolCallData("a", "read", "{}"))),
                ChatMessage(role = Role.USER, text = "next"),
            ),
            emptyList(), RequestOptions(),
        )
        val brokenText = broken["input"].toString()
        assertFalse(brokenText.contains("function_call_output"))
        assertFalse(brokenText.contains("\"function_call\""))
        assertTrue(brokenText.contains("orphan"))
    }

    @Test
    fun `base url whitespace and trailing slash canonicalize in request url`() {
        val body = "{}".toRequestBodyForTest()
        val request = provider.buildRequest(
            config.copy(baseUrl = "  https://api.meta.ai/v1/  "), "k", body, RequestOptions())
        assertEquals("https://api.meta.ai/v1/responses", request.url.toString())
        val chat = OpenAiCompatProvider(okhttp3.OkHttpClient(), json).buildRequest(
            config.copy(type = ProviderType.OPENAI_COMPAT, baseUrl = " https://gateway.example.com/v1/ "),
            "k", "{}".toRequestBodyForTest(), RequestOptions())
        assertEquals("https://gateway.example.com/v1/chat/completions", chat.url.toString())
    }

    @Test
    fun `serializeImageSlots is static and maps exact input content slots`() {
        val userImage = com.androidharness.app.core.ImageData("image/png", "user-bytes")
        val toolImage = com.androidharness.app.core.ImageData("image/jpeg", "tool-bytes")
        val messages = listOf(
            ChatMessage(role = Role.USER, text = "look", imageData = listOf(userImage)),
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(
                ToolCallData("call_1", "shot", "{}"))),
            ChatMessage(role = Role.TOOL, text = "img", toolCallId = "call_1",
                toolName = "shot", imageData = listOf(toolImage)),
        )
        // Companion call: no provider instance, no OkHttpClient.
        val slots = OpenAiResponsesProvider.serializeImageSlots(messages, config)
        assertEquals(2, slots.size)
        assertEquals(0, slots[0].inputIndex)
        assertEquals(1, slots[0].contentIndex)
        assertEquals(
            com.androidharness.app.core.ImagePayloadValidator.payloadHash(userImage),
            slots[0].imageHash)
        // Tool images defer to a user item after the function output:
        // input 3, content 1 (after the attachment-order label).
        assertEquals(3, slots[1].inputIndex)
        assertEquals(1, slots[1].contentIndex)
        assertEquals(
            com.androidharness.app.core.ImagePayloadValidator.payloadHash(toolImage),
            slots[1].imageHash)
        // Static and instance serialization agree.
        assertEquals(provider.serializeMessages(messages, config),
            OpenAiResponsesProvider.serializeMessages(messages, config))
    }

    private fun String.toRequestBodyForTest() = toRequestBody("application/json".toMediaType())
}
