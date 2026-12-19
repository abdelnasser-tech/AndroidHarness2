package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Strict chat templates (Qwen3.5/3.6 on SGLang/vLLM) reject any request with a
 * role=system message after index 0. These tests pin the wire shape produced by
 * [OpenAiCompatProvider.buildRequestBody]: exactly one system message, at index 0,
 * byte-stable, with mid-history system notes serialized in place as labeled
 * user messages so they never rewrite the cached prefix.
 */
class OpenAiCompatSystemHoistTest {

    private val provider = OpenAiCompatProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
    private val config = ProviderConfig(
        id = "sglang",
        name = "SGLang",
        type = ProviderType.OPENAI_COMPAT,
        baseUrl = "http://100.118.164.28:8000/v1",
        model = "qwen3.6-35b-a3b",
    )

    private fun roles(body: JsonObject): List<String> =
        body["messages"]!!.jsonArray.map { it.jsonObject["role"]!!.jsonPrimitive.content }

    @Test
    fun `system notes stay in place and never rewrite the leading prompt`() {
        val body = provider.buildRequestBody(
            config,
            "You are a test assistant.",
            listOf(
                ChatMessage(role = Role.USER, text = "hi"),
                ChatMessage(role = Role.ASSISTANT, text = "hello"),
                ChatMessage(role = Role.SYSTEM, text = "Compacted earlier: discussed the reactor."),
                ChatMessage(role = Role.USER, text = "go"),
            ),
            emptyList(),
            RequestOptions(),
        )
        val roles = roles(body)
        assertEquals(1, roles.count { it == "system" })
        assertEquals("system", roles.first())
        assertEquals(listOf("user", "assistant", "user", "user"), roles.drop(1))
        val leading = body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertEquals("You are a test assistant.", leading)
        val note = body["messages"]!!.jsonArray[3].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(note.contains("Compacted earlier: discussed the reactor."))
        assertTrue(note.contains("Note recorded by the app"))
    }

    @Test
    fun `history without system notes is unchanged`() {
        val body = provider.buildRequestBody(
            config,
            "sys",
            listOf(
                ChatMessage(role = Role.USER, text = "hi"),
                ChatMessage(role = Role.ASSISTANT, text = "hello"),
            ),
            emptyList(),
            RequestOptions(),
        )
        assertEquals(listOf("system", "user", "assistant"), roles(body))
        assertEquals("sys", body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `blank system notes are dropped without a section header`() {
        val body = provider.buildRequestBody(
            config,
            "sys",
            listOf(
                ChatMessage(role = Role.SYSTEM, text = "   "),
                ChatMessage(role = Role.USER, text = "hi"),
            ),
            emptyList(),
            RequestOptions(),
        )
        assertEquals("sys", body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(listOf("system", "user"), roles(body))
    }

    @Test
    fun `adding a system note does not change earlier messages`() {
        val base = listOf(
            ChatMessage(role = Role.USER, text = "hi"),
            ChatMessage(role = Role.ASSISTANT, text = "hello"),
        )
        val before = provider.buildRequestBody(config, "sys", base, emptyList(), RequestOptions())
        val after = provider.buildRequestBody(config, "sys",
            base + ChatMessage(role = Role.SYSTEM, text = "Compacted earlier.") +
                ChatMessage(role = Role.USER, text = "go"),
            emptyList(), RequestOptions())
        val beforeMessages = before["messages"]!!.jsonArray
        val afterMessages = after["messages"]!!.jsonArray
        // Append-only: every earlier message is byte-identical, so the cached
        // prefix survives compaction notices and run notes.
        assertEquals(beforeMessages.toList(), afterMessages.take(beforeMessages.size))
    }
}
