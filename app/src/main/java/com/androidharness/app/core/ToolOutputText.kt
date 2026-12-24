package com.androidharness.app.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

/** Bound text layouts while keeping ordinary output lines together and every source character. */
internal object ToolOutputText {
    /**
     * Largest head end at or before [end] that does not split a
     * surrogate pair. Every truncation site (shell cap, spill cap,
     * stale hygiene, storage clamp) must cut here: a lone surrogate
     * is not a stable byte sequence — JSON encoders and providers
     * replace or reject it differently per wire, so the same history
     * can serialize differently on replay and break the cached
     * prefix the truncation was meant to protect.
     */
    fun safeHeadEnd(text: String, end: Int): Int {
        val bounded = end.coerceIn(0, text.length)
        return if (bounded in 1 until text.length &&
            text[bounded - 1].isHighSurrogate() && text[bounded].isLowSurrogate()
        ) bounded - 1 else bounded
    }

    /** Smallest tail start at or after [start] that does not split a surrogate pair. */
    fun safeTailStart(text: String, start: Int): Int {
        val bounded = start.coerceIn(0, text.length)
        return if (bounded in 1 until text.length &&
            text[bounded - 1].isHighSurrogate() && text[bounded].isLowSurrogate()
        ) bounded + 1 else bounded
    }

    fun chunks(text: String): List<String> = buildList {
        var start = 0
        while (start < text.length) {
            val target = (start + 2_048).coerceAtMost(text.length)
            var end = if (target == text.length) target else text.indexOf('\n', target)
                .takeIf { it in target until (target + 2_048).coerceAtMost(text.length) }?.plus(1) ?: target
            end = safeHeadEnd(text, end)
            add(text.substring(start, end))
            start = end
        }
    }

    // Tools whose stored result encodes each stream as a JSON string
    // literal on its own labelled line (ShellTool, DeviceOwnerShellTool).
    // The encoding is deliberate for the model/history: it keeps stream
    // boundaries and control characters unambiguous in the cached prefix.
    // It is only unreadable on screen, so unescaping is display-only.
    private val jsonStreamTools = setOf("shell", "device_owner_shell")
    private val jsonStreamLabels = listOf("stdout", "stderr")

    /**
     * Human-readable rendering of a stored tool result. Display-only:
     * callers must keep copying/exporting the stored [text] itself, and
     * nothing here feeds history or the request prefix, so cached bytes
     * stay identical.
     *
     * For the shell tools, each `stdout (JSON string): "..."` /
     * `stderr (JSON string): "..."` line is decoded to real newlines,
     * quotes and tabs under a plain `stdout:` / `stderr:` label. For any
     * other tool only a whole result that is one JSON string literal
     * containing escapes is decoded; labelled lines inside e.g. grep or
     * read_file output are content, not encoding, and stay verbatim, as
     * does a bare quoted string with no escapes. A malformed or partial
     * (unterminated, bad escape, trailing junk) literal falls back to
     * the raw line instead of guessing.
     *
     * Callers must apply this before any display truncation: cutting
     * the encoded text first can sever an escape or the closing quote
     * and force the raw fallback on exactly the long outputs that need
     * decoding most.
     */
    fun displayText(toolName: String, text: String): String {
        if (toolName in jsonStreamTools) {
            if (!text.contains("(JSON string): ")) return text
            var decodedAny = false
            val rendered = text.lines().joinToString("\n") { line ->
                val label = jsonStreamLabels.firstOrNull { line.startsWith("$it (JSON string): ") }
                    ?: return@joinToString line
                val decoded = decodeJsonString(line.substring(label.length + " (JSON string): ".length))
                    ?: return@joinToString line
                decodedAny = true
                val body = decoded.trimEnd('\n', '\r')
                when {
                    body.isEmpty() -> "$label: (empty)"
                    '\n' in body -> "$label:\n$body"
                    else -> "$label: $body"
                }
            }
            return if (decodedAny) rendered else text
        }
        val trimmed = text.trim()
        if (trimmed.length < 2 || !trimmed.startsWith('"') || '\\' !in trimmed) return text
        return decodeJsonString(trimmed) ?: text
    }

    /** Strict JSON string literal decode; null on anything malformed. */
    private fun decodeJsonString(encoded: String): String? {
        val literal = encoded.trim()
        if (literal.length < 2 || !literal.startsWith('"') || !literal.endsWith('"')) return null
        // The closing quote must be the last character: `"a" "b"` is two
        // literals, not one string, whatever the parser does with trailing
        // content.
        var i = 1
        while (i < literal.length) {
            when (literal[i]) {
                '\\' -> i++
                '"' -> if (i != literal.lastIndex) return null
            }
            i++
        }
        return runCatching {
            Json.parseToJsonElement(literal).jsonPrimitive
                .takeIf { it.isString }?.content
        }.getOrNull()
    }
}
