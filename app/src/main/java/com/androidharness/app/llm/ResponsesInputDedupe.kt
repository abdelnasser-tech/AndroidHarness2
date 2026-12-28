package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Responses input item ids must be unique. Duplicate reasoning items can
 * enter history when a stall retry, compaction replay, restart restore, or
 * keepalive snapshot carries the same provider state on two messages, and
 * the provider then rejects the whole request with HTTP 400 "Duplicate
 * item found". A valid request beats exact replay of an invalid one: keep
 * the first occurrence and order, drop later duplicates, and report only
 * bounded counts, types, and indexes. Item ids and contents never log.
 */
object ResponsesInputDedupe {
    data class Result(
        val items: List<JsonObject>,
        val duplicateCount: Int = 0,
        val firstDuplicateIndex: Int = -1,
        val duplicateTypes: List<String> = emptyList(),
        val differingCount: Int = 0,
        val keptIndexes: List<Int> = emptyList(),
    ) {
        val label: String? get() = if (duplicateCount > 0)
            "responsesDedupe($duplicateCount,$firstDuplicateIndex)" else null
    }

    data class MessageResult(
        val messages: List<ChatMessage>,
        val duplicateCount: Int = 0,
        val firstDuplicateMessageIndex: Int = -1,
        val duplicateTypes: List<String> = emptyList(),
    )

    private fun itemKey(item: JsonObject): String? {
        val type = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val id = item["id"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        if (id != null) return "id:$id"
        val callId = item["call_id"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: return null
        // A function_call and its function_call_output share a call_id and
        // both must stay; duplicates are within each side of the pair.
        return when (type) {
            "function_call" -> "call:$callId"
            "function_call_output" -> "output:$callId"
            else -> null
        }
    }

    fun dedupe(items: List<JsonObject>): Result {
        val seen = linkedMapOf<String, JsonObject>()
        val kept = mutableListOf<JsonObject>()
        val keptIndexes = mutableListOf<Int>()
        var duplicates = 0
        var firstIndex = -1
        var differing = 0
        val types = linkedSetOf<String>()
        items.forEachIndexed { index, item ->
            val key = itemKey(item)
            val prior = key?.let { seen[it] }
            if (key != null && prior != null) {
                duplicates++
                if (firstIndex < 0) firstIndex = index
                types += item["type"]?.jsonPrimitive?.contentOrNull ?: "item"
                if (prior != item) differing++
            } else {
                if (key != null) seen[key] = item
                kept += item
                keptIndexes += index
            }
        }
        return Result(kept, duplicates, firstIndex, types.toList(), differing, keptIndexes)
    }

    /** Dedupe provider state items before they are persisted again. */
    fun dedupeStateItems(items: List<JsonObject>): List<JsonObject> = dedupe(items).items

    /**
     * Strip duplicate provider state items from later messages, keeping the
     * first occurrence in history order. Text and tool calls are untouched;
     * the wire serializer dedupes those item ids as a backstop.
     */
    fun sanitizeMessages(messages: List<ChatMessage>): MessageResult {
        val seen = mutableSetOf<String>()
        var duplicates = 0
        var firstMessage = -1
        val types = linkedSetOf<String>()
        val cleaned = messages.mapIndexed { index, message ->
            val state = message.generation.state ?: return@mapIndexed message
            val kept = state.items.filter { item ->
                val key = itemKey(item) ?: return@filter true
                if (seen.add(key)) true else {
                    duplicates++
                    if (firstMessage < 0) firstMessage = index
                    types += item["type"]?.jsonPrimitive?.contentOrNull ?: "item"
                    false
                }
            }
            if (kept.size == state.items.size) message
            else message.copy(generation = message.generation.copy(
                state = state.copy(items = kept)))
        }
        return MessageResult(cleaned, duplicates, firstMessage, types.toList())
    }

    /** Bounded diagnostic over stored history, for cache identity proof. */
    fun diagnostic(messages: List<ChatMessage>): MessageResult = sanitizeMessages(messages)

    fun isDuplicateItemError(message: String?): Boolean =
        message?.contains("Duplicate item found", ignoreCase = true) == true

    /** Remove raw provider item ids from an error before it is shown or stored. */
    fun sanitizeError(message: String): String = message
        .replace(Regex("""\b(rs|msg|fc|call)_[A-Za-z0-9_-]{6,}\b"""), "[item id]")
        .replace(Regex("""(?i)(duplicate item found with id)\s+\S+"""), "$1 [item id]")
}
