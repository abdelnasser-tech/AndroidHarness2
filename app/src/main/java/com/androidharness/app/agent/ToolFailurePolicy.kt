package com.androidharness.app.agent

import com.androidharness.app.tools.ToolResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Compatibility name; deterministic failures now allow two executions, then block. */
internal fun immutableToolFailureHint(result: ToolResult): String? = deterministicToolFailureHint(result)

/**
 * A model that keeps sending `{}` to a tool with required parameters copies that
 * from its own history. Prefixed to the tool's own failure so the model learns which
 * fields to send; some tools accept `{}` despite their schema, so this never blocks.
 */
internal fun emptyArgumentsHint(toolName: String, argumentsJson: String, schema: JsonObject): String? {
    val args = argumentsJson.trim()
    val empty = args.isEmpty() || runCatching { (Json.parseToJsonElement(args) as? JsonObject)?.isEmpty() }.getOrNull() == true
    if (!empty) return null
    val required = (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
    if (required.isNullOrEmpty()) return null
    return "$toolName received empty arguments ({}). " +
        "Put the values inside the call's arguments object, for example {\"${required.first()}\": ...}. " +
        "Required: ${required.joinToString(", ")}."
}

/** Stable, content-free class for diagnostics and deterministic-failure matching. */
internal fun toolErrorClass(result: ToolResult): String? {
    if (result.ok) return null
    val text = result.output.trimStart()
    return when {
        text.startsWith("Image file, not text:", true) -> "image_text_read"
        text.startsWith("Binary file, not text:", true) ||
            text.contains("binary file (not text)", true) -> "binary_text_read"
        text.startsWith("Missing required argument:", true) -> "missing_argument"
        text.startsWith("Invalid tool arguments:", true) -> "invalid_arguments"
        text.startsWith("Unknown tool:", true) -> "unknown_tool"
        text.startsWith("Blocked unchanged retry:", true) ||
            text.startsWith("Loop breaker:", true) -> "loop_breaker"
        text.contains("does not exist", true) -> "not_found"
        text.startsWith("Not a file:", true) -> "not_a_file"
        text.contains("permission denied", true) || text.contains("denied permission", true) -> "permission_denied"
        text.contains("timed out", true) || text.contains("timeout", true) -> "timeout"
        text.contains("dns", true) || text.contains("unknownhost", true) -> "dns"
        else -> "tool_error"
    }
}

internal fun deterministicToolFailureHint(result: ToolResult): String? {
    if (result.ok) return null
    val text = result.output.trimStart()
    return when (toolErrorClass(result)) {
        "image_text_read" ->
            "Use the attached image already in context, or call read_image for vision. Do not retry the text reader."
        "binary_text_read" ->
            "Use file_info or a format-specific tool. If it is an image, call read_image. Do not retry unchanged."
        "missing_argument", "invalid_arguments", "unknown_tool" ->
            "Fix the tool name or arguments before retrying."
        "not_a_file" -> "Choose a file path, or list the directory first. Do not retry unchanged."
        "not_found" -> "Verify the path or create the missing item first. Do not retry unchanged."
        else -> if (text.startsWith("Unsupported image format:", true))
            "Convert the image or use a supported image route. Do not retry unchanged." else null
    }
}

/**
 * Same tool, same canonical args, same deterministic error: two real
 * executions maximum, third blocked. A different error resets that call's
 * count. Any state-changing call clears the tracker, because a retry after
 * state changes is legitimate. Signatures stay in memory only.
 */
internal class DeterministicToolFailureLoop {
    data class State(val count: Int, val errorClass: String, val hint: String)
    private val lock = Any()
    private val states = mutableMapOf<String, State>()

    fun blocked(signature: String): State? = synchronized(lock) {
        states[signature]?.takeIf { it.count >= 2 }
    }

    fun record(signature: String, result: ToolResult): State? {
        val hint = deterministicToolFailureHint(result) ?: return null
        val errorClass = toolErrorClass(result) ?: return null
        return synchronized(lock) {
            val previous = states[signature]
            val next = if (previous?.errorClass == errorClass)
                previous.copy(count = previous.count + 1, hint = hint)
            else State(1, errorClass, hint)
            states[signature] = next
            next
        }
    }

    fun clear(signature: String) = synchronized(lock) { states.remove(signature) }
    fun invalidate() = synchronized(lock) { states.clear() }
    fun count(signature: String): Int = synchronized(lock) { states[signature]?.count ?: 0 }

    companion object {
        fun blockedResult(toolName: String, state: State): ToolResult = ToolResult(
            false,
            "Loop breaker: this exact $toolName call already failed ${state.count} times with the same deterministic error " +
                "(${state.errorClass}), so it was not run again. ${state.hint} " +
                "Change the tool, arguments, or state before retrying.",
        )
    }
}
