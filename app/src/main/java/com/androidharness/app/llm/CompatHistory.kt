package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Repair only the request view of interrupted/legacy tool exchanges, leaving saved history intact.
 *
 * Every wire runs history through here before serialization. A tool
 * exchange that cannot pair exactly (missing, duplicate, reused, or
 * malformed call ids, blank names, non-object arguments, orphan results)
 * is downgraded to recorded text instead of being sent as structured
 * tool calls, which strict endpoints reject with a generic HTTP 400
 * invalid parameters error that names no field. Downgrading also strips
 * the provider-native generation state, so a serializer cannot resurrect
 * the broken tool_use or reasoning items from the saved state, and tool
 * result images are preserved in a following user message instead of
 * being dropped with the structured exchange.
 *
 * Blank system notes and blank user or assistant placeholders with no
 * tool calls, images, thinking, or native state are dropped: several
 * wires reject empty content blocks, and a compaction placeholder must
 * not turn into a second system message or an empty turn.
 */
internal object CompatHistory {
    fun normalize(rawMessages: List<ChatMessage>): List<ChatMessage> {
        // Image delivery envelopes must agree with the bytes actually
        // attached on every wire, not only Chat Completions: a tool result
        // saying image_attached=false while the image rides along (or the
        // reverse after eviction) is a request-body inconsistency.
        val messages = rawMessages.map {
            com.androidharness.app.tools.ImageInspectionDelivery.update(it, it.imageData)
        }
        val out = mutableListOf<ChatMessage>()
        val seen = mutableSetOf<String>()
        var i = 0
        while (i < messages.size) {
            val m = messages[i++]
            if (m.role == Role.ASSISTANT && m.toolCalls.isNotEmpty()) {
                val results = mutableListOf<ChatMessage>()
                while (i < messages.size && messages[i].role == Role.TOOL) results += messages[i++]
                val ids = m.toolCalls.map { it.id }
                val valid = ids.all { it.isNotBlank() && it !in seen } && ids.distinct().size == ids.size &&
                    m.toolCalls.all { it.name.isNotBlank() && runCatching { Json.parseToJsonElement(it.argumentsJson) is JsonObject }.getOrDefault(false) } &&
                    results.size == ids.size && results.map { it.toolCallId }.toSet() == ids.toSet()
                // Only a structured exchange consumes its ids. A downgraded
                // exchange sends no tool_use blocks, so a later valid
                // exchange reusing an id from it must stay structured
                // instead of flipping to recorded text as a "duplicate".
                if (valid) seen += ids
                if (valid) {
                    out += m
                    // Results in call order, whatever order they finished in:
                    // strict endpoints pair positionally and a shuffled
                    // result set is one more generic 400 cause.
                    val byId = results.associateBy { it.toolCallId }
                    ids.forEach { id -> byId[id]?.let { out += it } }
                } else {
                    out += m.copy(
                        toolCalls = emptyList(),
                        generation = m.generation.copy(state = null),
                        text = buildString {
                            append(m.text)
                            append("\n[Earlier tool activity; recorded outcomes only, do not repeat automatically]\n")
                            m.toolCalls.forEach { append(it.name).append(": ").append(it.argumentsJson).append('\n') }
                            results.forEach { append(it.toolName ?: "tool").append(": ").append(it.text).append('\n') }
                            if (results.size < ids.size) append("Some outcomes are unknown; inspect current state before acting.\n")
                        },
                    )
                    val images = results.flatMap { it.imageData }
                    if (images.isNotEmpty()) {
                        out += ChatMessage(
                            role = Role.USER,
                            text = "[Images returned by the earlier tool activity above]",
                            imageData = images,
                        )
                    }
                }
            } else if (m.role == Role.TOOL) {
                out += m.copy(role = Role.USER, toolCallId = null, toolName = null,
                    generation = m.generation.copy(state = null),
                    text = "[Recorded ${m.toolName ?: "tool"} result from earlier activity]\n${m.text}")
            } else if (isBlankPlaceholder(m)) {
                // Dropped, see class doc. A blank ephemeral tail goes too:
                // it would serialize as an empty final user turn.
                continue
            } else out += m
        }
        return out
    }

    private fun isBlankPlaceholder(m: ChatMessage): Boolean =
        m.text.isBlank() && m.toolCalls.isEmpty() && m.imageData.isEmpty() &&
            m.thinking.isBlank() && m.generation.state == null && m.artifact == null &&
            m.role != Role.TOOL
}
