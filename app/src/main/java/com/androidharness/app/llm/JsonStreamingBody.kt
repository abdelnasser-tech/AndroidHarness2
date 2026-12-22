package com.androidharness.app.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink

/**
 * Streams a [JsonElement] request body straight to the socket sink.
 *
 * The previous path was `body.toString().toRequestBody(...)`: for a long
 * chat that materializes the whole history three times at once (the JSON
 * tree, one giant String, then its UTF-8 ByteArray inside OkHttp), and the
 * String/ByteArray growth reallocations are exactly the multi-megabyte
 * allocations that OOM a 256MB heap mid-turn. Here the tree's strings are
 * written in place, in segments, with no whole-body copy. Output is byte
 * identical to kotlinx `JsonElement.toString()` for the element shapes
 * providers build (objects, arrays, string/number/boolean/null
 * primitives), and [contentLength] is computed by traversal so the
 * request keeps a fixed Content-Length instead of chunked encoding.
 */
internal class JsonStreamingBody(private val root: JsonElement) : RequestBody() {
    override fun contentType(): MediaType = JSON_MEDIA_TYPE

    override fun contentLength(): Long = jsonByteLength(root)

    override fun writeTo(sink: BufferedSink) = writeJson(sink, root)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

internal fun JsonElement.toStreamingRequestBody(): RequestBody = JsonStreamingBody(this)

private fun writeJson(sink: BufferedSink, element: JsonElement) {
    when (element) {
        is JsonNull -> sink.writeUtf8("null")
        is JsonObject -> {
            sink.writeUtf8("{")
            var first = true
            for ((key, value) in element) {
                if (first) first = false else sink.writeUtf8(",")
                writeJsonString(sink, key)
                sink.writeUtf8(":")
                writeJson(sink, value)
            }
            sink.writeUtf8("}")
        }
        is JsonArray -> {
            sink.writeUtf8("[")
            var first = true
            for (value in element) {
                if (first) first = false else sink.writeUtf8(",")
                writeJson(sink, value)
            }
            sink.writeUtf8("]")
        }
        is JsonPrimitive -> if (element.isString) writeJsonString(sink, element.content)
            else sink.writeUtf8(element.content)
    }
}

/** Writes [value] as a JSON string, flushing unescaped runs in segments. */
private fun writeJsonString(sink: BufferedSink, value: String) {
    sink.writeUtf8("\"")
    var runStart = 0
    for (i in value.indices) {
        val escape = escapeFor(value[i]) ?: continue
        if (i > runStart) sink.writeUtf8(value, runStart, i)
        sink.writeUtf8(escape)
        runStart = i + 1
    }
    if (value.length > runStart) sink.writeUtf8(value, runStart, value.length)
    sink.writeUtf8("\"")
}

private fun escapeFor(c: Char): String? = when (c) {
    '"' -> "\\\""
    '\\' -> "\\\\"
    '\b' -> "\\b"
    '\u000C' -> "\\f"
    '\n' -> "\\n"
    '\r' -> "\\r"
    '\t' -> "\\t"
    else -> if (c < ' ') "\\u" + c.code.toString(16).padStart(4, '0') else null
}

internal fun jsonByteLength(element: JsonElement): Long = when (element) {
    is JsonNull -> 4L
    is JsonObject -> {
        var total = 2L
        var first = true
        for ((key, value) in element) {
            if (first) first = false else total += 1
            total += jsonStringByteLength(key) + 1 + jsonByteLength(value)
        }
        total
    }
    is JsonArray -> {
        var total = 2L
        var first = true
        for (value in element) {
            if (first) first = false else total += 1
            total += jsonByteLength(value)
        }
        total
    }
    is JsonPrimitive -> if (element.isString) jsonStringByteLength(element.content)
        else utf8ByteLength(element.content)
}

private fun jsonStringByteLength(value: String): Long {
    var total = 2L
    var i = 0
    while (i < value.length) {
        val c = value[i]
        total += when {
            escapeFor(c) != null -> if (c < ' ' && c !in "\b\u000C\n\r\t") 6L else 2L
            c.code < 0x80 -> 1L
            c.code < 0x800 -> 2L
            c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                i++
                4L
            }
            // Lone surrogates encode as a 1-byte '?' in okio's
            // writeUtf8, matching String.toByteArray(UTF_8).
            c.isSurrogate() -> 1L
            else -> 3L
        }
        i++
    }
    return total
}

private fun utf8ByteLength(value: String): Long {
    var total = 0L
    var i = 0
    while (i < value.length) {
        val c = value[i]
        total += when {
            c.code < 0x80 -> 1L
            c.code < 0x800 -> 2L
            c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                i++
                4L
            }
            c.isSurrogate() -> 1L
            else -> 3L
        }
        i++
    }
    return total
}
