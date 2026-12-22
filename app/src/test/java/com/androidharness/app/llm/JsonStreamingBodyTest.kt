package com.androidharness.app.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class JsonStreamingBodyTest {
    @Test
    fun streamedBytesMatchWholeStringEncoding() {
        val body = buildJsonObject {
            put("model", "muse-ember-1.1")
            put("temperature", 0.7)
            put("stream", true)
            put("nothing", JsonNull)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "quote \" backslash \\ newline \n tab \t ctrl \u0001 unicode é😀 lone \uD800 end")
                })
                add(JsonPrimitive(1234567890123L))
                add(JsonArray(emptyList()))
            }
            putJsonObject("empty") {}
        }
        val streamed = Buffer().also { body.toStreamingRequestBody().writeTo(it) }.readByteArray()
        val expected = body.toString().toByteArray(Charsets.UTF_8)
        assertEquals(expected.toList(), streamed.toList())
        assertEquals(expected.size.toLong(), body.toStreamingRequestBody().contentLength())
        assertEquals(expected.size.toLong(), jsonByteLength(body))
    }

    @Test
    fun largeStringStreamsWithoutChangingBytes() {
        val large = "x".repeat(2_000_000) + "é".repeat(1000)
        val body = buildJsonObject { put("content", large) }
        val streamed = Buffer().also { body.toStreamingRequestBody().writeTo(it) }
        assertEquals(body.toString().toByteArray(Charsets.UTF_8).size.toLong(), streamed.size)
        assertEquals(streamed.size, body.toStreamingRequestBody().contentLength())
    }
}
