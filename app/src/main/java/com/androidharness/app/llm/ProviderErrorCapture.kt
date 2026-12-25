package com.androidharness.app.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Full sanitized capture of a provider HTTP error, for durable
 * diagnostics. The keepalive ping failure used to persist the raw
 * error JSON and identity diagnostics camelized it truncated at 48
 * chars ("pingFailedNotRetriedHttp400ErrorCodeNullMessageM"), so the
 * actual provider reason was unrecoverable after the idle period
 * ended cold. This parses the usual error shapes (error.code/type/
 * param/message, error as string, RFC 7807 detail/title, gateway
 * metadata.raw nesting) into structured fields and renders one
 * bounded line, [MAX_RENDER_CHARS] chars, with secrets redacted.
 * The rendered line is what gets persisted in the keepalive record
 * detail/priorDetail, so it survives process death and app update;
 * [parseRendered] reads it back for identity diagnostics.
 */
object ProviderErrorCapture {
    const val MAX_RENDER_CHARS = 500

    data class Captured(
        val httpCode: Int? = null,
        val type: String? = null,
        /** Provider error code; null when absent or explicitly JSON null. */
        val code: String? = null,
        /** True when the provider sent an explicit `"code": null`. */
        val codeWasNull: Boolean = false,
        val param: String? = null,
        val message: String = "",
    ) {
        /** One bounded line; message is truncated only at the cap. */
        fun render(maxChars: Int = MAX_RENDER_CHARS): String {
            val head = buildList {
                httpCode?.let { add("HTTP $it") }
                type?.let { add("type=$it") }
                when {
                    code != null -> add("code=$code")
                    codeWasNull -> add("code=null")
                }
                param?.let { add("param=$it") }
            }.joinToString(" ")
            val clean = sanitize(message)
            if (head.isEmpty()) return clean.take(maxChars)
            val prefix = "$head message="
            val room = (maxChars - prefix.length).coerceAtLeast(0)
            val body = if (clean.length > room && room > 1) {
                clean.take(room - 1).trimEnd() + "…"
            } else clean.take(room)
            return prefix + body
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val httpPrefix = Regex("""^HTTP (\d{3}):?\s*""")

    fun capture(raw: String): Captured {
        val http = httpPrefix.find(raw.trimStart())
        val httpCode = http?.groupValues?.get(1)?.toIntOrNull()
        val body = raw.trimStart().removePrefix(http?.value.orEmpty()).trim()
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        if (root == null) {
            return Captured(httpCode = httpCode, message = body.ifBlank { raw.trim() })
        }
        val error = findErrorObject(root, depth = 0)
        fun field(name: String): String? =
            (error?.get(name) as? JsonPrimitive)?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        val message = field("message")
            ?: ProviderErrorText.reason(body)
            ?: field("detail") ?: field("title")
            ?: (root["error"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: body
        return Captured(
            httpCode = httpCode,
            type = field("type")?.let { sanitize(it).replace(" ", "_") },
            code = field("code")?.let { sanitize(it).replace(" ", "_") },
            codeWasNull = error?.get("code") is JsonNull,
            param = field("param")?.let { sanitize(it).replace(" ", "_") },
            message = message,
        )
    }

    /**
     * The innermost error object: root.error, error.error, or the
     * gateway metadata.raw payload (object or JSON string) wrapping
     * the upstream error. Falls back to root for flat shapes.
     */
    private fun findErrorObject(node: JsonObject, depth: Int): JsonObject {
        if (depth > 4) return node
        val error = node["error"] as? JsonObject
        if (error != null) {
            val raw = (error["metadata"] as? JsonObject)?.get("raw")
            val inner = when (raw) {
                is JsonObject -> raw
                is JsonPrimitive -> raw.contentOrNull?.let {
                    runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull()
                }
                else -> null
            }
            if (inner != null) return findErrorObject(inner, depth + 1)
            if (error["error"] is JsonObject) return findErrorObject(error, depth + 1)
            return error
        }
        return node
    }

    /**
     * Read back a [Captured.render] line embedded in a persisted
     * detail (e.g. "ping failed, not retried: HTTP 400 type=...").
     * Null when the detail carries no captured provider error.
     */
    fun parseRendered(detail: String): Captured? {
        val http = Regex("""HTTP (\d{3})\b""").find(detail) ?: return null
        val rest = detail.substring(http.range.first)
        fun field(name: String): String? =
            Regex("""\b$name=(\S+)""").find(rest.substringBefore(" message="))
                ?.groupValues?.get(1)
        val message = rest.substringAfter(" message=", "")
            .replace(Regex("""\s*\(deduped \d+ duplicate item\(s\)\)$"""), "")
            .trim()
        val code = field("code")
        return Captured(
            httpCode = http.groupValues[1].toIntOrNull(),
            type = field("type"),
            code = code?.takeIf { it != "null" },
            codeWasNull = code == "null",
            param = field("param"),
            message = message,
        )
    }

    /**
     * Redact anything that must never persist: bearer/API keys,
     * key/token assignments, URL query strings, raw provider item
     * ids, and long opaque blobs (a provider message echoing prompt
     * or credential material). Collapses to one line and replaces
     * ';' so the detail can never break identity field parsing.
     */
    fun sanitize(text: String): String = ResponsesInputDedupe.sanitizeError(text)
        .replace(Regex("""(?i)\bbearer\s+\S+"""), "Bearer [redacted]")
        .replace(Regex("""(?i)\b(api[_-]?key|access[_-]?token|auth[_-]?token|password|secret)\b\s*[:=]\s*\S+"""), "$1=[redacted]")
        .replace(Regex("""\b(sk|pk|rk)-[A-Za-z0-9_-]{8,}\b"""), "[redacted key]")
        .replace(Regex("""(https?://[^\s?]+)\?\S+"""), "$1?[redacted]")
        .replace(Regex("""\b(?=[A-Za-z0-9_-]*\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{32,}\b"""), "[redacted]")
        .replace(';', ',')
        .replace(Regex("""\s+"""), " ")
        .trim()
}
