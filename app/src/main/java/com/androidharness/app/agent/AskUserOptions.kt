package com.androidharness.app.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Reads the `options` and `recommended` arguments of ask_user.
 *
 * Models deliver them in every shape imaginable: ["a","b"], [{"label":"a"}],
 * {"1":"a","2":"b"}, "a | b", "a, b, c", or JSON double-encoded as a string.
 * Nothing here throws; odd input is salvaged or dropped.
 *
 * One rule matters most: an item of a real list is already one option and is
 * never split again. Only a bare string that stands for the whole list is
 * split, because that is the one place the model had no way to separate items.
 * Otherwise an option such as "Pizza, with cheese, and basil" turns into three.
 */
data class AskUserOption(
    val label: String,
    val description: String? = null,
    val recommended: Boolean = false,
)

internal object AskUserOptions {
    private const val MAX_SPLIT_OPTIONS = 12
    private val json = Json { ignoreUnknownKeys = true }

    /** Rich options: strings stay labels; objects carry label, description, recommended. */
    fun parseRich(element: JsonElement?): List<AskUserOption> {
        if (element == null || element is JsonNull) return emptyList()
        val array = element as? JsonArray ?: return parse(element).map { AskUserOption(it) }
        return array.flatMap { item ->
            val obj = item as? JsonObject
            if (obj == null) {
                read(item, depth = 1, wholeList = false).map { AskUserOption(it) }
            } else {
                val label = listOf("label", "option", "text", "value", "title", "name", "answer", "choice")
                    .firstNotNullOfOrNull { key ->
                        (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    }?.trim()
                if (label == null) {
                    read(item, depth = 1, wholeList = false).map { AskUserOption(it) }
                } else {
                    val description = listOf("description", "detail", "details", "summary")
                        .firstNotNullOfOrNull { key ->
                            (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                        }?.trim()?.takeIf { it != label }
                    val recommended = (obj["recommended"] as? JsonPrimitive)
                        ?.contentOrNull?.equals("true", ignoreCase = true) == true
                    listOf(AskUserOption(label, description, recommended))
                }
            }
        }.distinctBy { it.label.lowercase() }
    }

    fun parse(element: JsonElement?): List<String> {
        if (element == null || element is JsonNull) return emptyList()
        return runCatching { read(element, depth = 0, wholeList = true) }.getOrDefault(emptyList())
    }

    /** [wholeList] is true while [element] stands for the entire list rather than one item of it. */
    private fun read(element: JsonElement, depth: Int, wholeList: Boolean): List<String> {
        if (depth > 3) return emptyList()
        return when (element) {
            is JsonNull -> emptyList()
            is JsonArray -> element.flatMap { read(it, depth + 1, wholeList = false) }
            is JsonPrimitive -> {
                val content = element.contentOrNull?.trim().orEmpty()
                when {
                    content.isEmpty() -> emptyList()
                    // JSON or string-encoded JSON: reparse, fall back to raw text.
                    content.startsWith("[") || content.startsWith("{") -> {
                        val nested = runCatching { json.parseToJsonElement(content) }.getOrNull()
                        if (nested != null) read(nested, depth + 1, wholeList) else listOf(content)
                    }
                    wholeList -> splitText(content)
                    else -> listOf(content)
                }
            }

            is JsonObject -> {
                // One option described as an object: take its display text.
                val label = listOf(
                    "option", "label", "text", "value", "title", "name",
                    "answer", "choice", "description",
                ).firstNotNullOfOrNull { key ->
                    (element[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                if (label != null) return listOf(label.trim())
                // Wrapper objects: {"options": [...]} / {"choices": [...]}
                val wrapper = element["options"] ?: element["choices"] ?: element["items"]
                if (wrapper != null) return read(wrapper, depth + 1, wholeList)
                // Map form: {"1": "a", "2": "b"}, the values are the options.
                val values = element.values.mapNotNull { v ->
                    (v as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (values.size >= 2) values else emptyList()
            }
        }
    }

    /**
     * Splits a bare string that holds the whole list. A pipe or a line break is a
     * deliberate separator, so commas inside the pieces stay. Commas separate
     * options only when nothing else does, and only for three or more pieces, so
     * "Yes, definitely" stays one option.
     */
    private fun splitText(text: String): List<String> {
        val parts = if (text.contains('|') || text.contains('\n')) {
            text.split('|', '\n')
        } else {
            text.split(", ").takeIf { it.size >= 3 } ?: listOf(text)
        }
        return parts.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_SPLIT_OPTIONS)
    }
}


/**
 * Conservative detector for a final answer that presents bounded choices
 * as a numbered or bulleted list and asks the user to reply with a choice.
 * Ordinary lists, instructions, study questions, code, and quoted text do
 * not match: an explicit choose/reply instruction plus 2 to 8 sequential
 * options is required.
 */
internal object BoundedChoiceGuard {
    data class Parsed(val question: String, val options: List<AskUserOption>, val multiSelect: Boolean)

    private val optionLine = Regex("""^\s*(?:(\d{1,2})[.)]|[-*•])\s+(.+)$""")
    private val chooseCue = Regex(
        """(?i)(reply with|respond with|answer with|choose|pick|select|which (one|option|scope|approach)|let me know which)""",
    )
    private val recommendedMarker = Regex("""(?i)[(\[]\s*recommended\s*[)\]]|^\s*recommended\s*[:\-]\s*""")

    fun parse(text: String): Parsed? {
        if (text.contains("```") || text.lines().any { it.trimStart().startsWith(">") }) return null
        if (!chooseCue.containsMatchIn(text)) return null
        val lines = text.lines()
        val options = mutableListOf<AskUserOption>()
        var firstOptionLine = -1
        var expected = 1
        var numbered = false
        for ((index, line) in lines.withIndex()) {
            val match = optionLine.matchEntire(line) ?: continue
            val number = match.groupValues[1].toIntOrNull()
            if (number != null) {
                if (number != expected) {
                    if (options.isNotEmpty()) break else continue
                }
                numbered = true
                expected++
            }
            if (firstOptionLine < 0) firstOptionLine = index
            var body = match.groupValues[2].trim()
                .removePrefix("**").removeSuffix("**").trim()
            val recommended = recommendedMarker.containsMatchIn(body)
            body = recommendedMarker.replace(body, " ").replace(Regex("\\s+"), " ").trim()
            // Label and description split on a bold label, colon, or dash.
            val bold = Regex("""^\*\*(.+?)\*\*\s*(?:[:\-–—]\s*)?(.*)$""").matchEntire(body)
            val split = when {
                bold != null -> bold.groupValues[1].trim() to bold.groupValues[2].trim()
                body.contains(": ") && body.substringBefore(": ").length <= 80 ->
                    body.substringBefore(": ").trim() to body.substringAfter(": ").trim()
                body.contains(" - ") && body.substringBefore(" - ").length <= 80 ->
                    body.substringBefore(" - ").trim() to body.substringAfter(" - ").trim()
                else -> body to ""
            }
            if (split.first.isBlank()) return null
            options += AskUserOption(
                label = split.first.removeSurrounding("**").trim(),
                description = split.second.takeIf { it.isNotBlank() },
                recommended = recommended,
            )
            if (options.size > 8) return null
        }
        if (options.size !in 2..8 || firstOptionLine < 0) return null
        // Short bare options are as likely a study question as a decision.
        // Guard only explained choices: most options carry a description,
        // or the option text is long enough to be scope descriptions.
        val explained = options.count { !it.description.isNullOrBlank() }
        val optionChars = options.sumOf { it.label.length + (it.description?.length ?: 0) }
        if (explained < 2 && optionChars < 120) return null
        if (!numbered && !Regex("""(?i)reply with|choose|pick|select""").containsMatchIn(text)) return null
        val question = lines.take(firstOptionLine).joinToString("\n").trim()
            .ifBlank { "Which option should I use?" }
        val multi = Regex("""(?i)all that apply|multiple|select all""").containsMatchIn(text)
        return Parsed(question.take(600), options, multi)
    }

    /** Tail instruction for the one reprompt; append-only, prefix safe. */
    fun reprompt(parsed: Parsed): String = buildString {
        append("\n\nYour previous draft presented bounded choices as a text list. Do not send that list. ")
        append("Call ask_user now with this question and these exact options, preserving descriptions and the recommended marker. ")
        append("Question: ").append(parsed.question).append("\nOptions:")
        parsed.options.forEachIndexed { index, option ->
            append("\n").append(index + 1).append(". ").append(option.label)
            option.description?.let { append(" - ").append(it) }
            if (option.recommended) append(" (Recommended)")
        }
        if (parsed.multiSelect) append("\nSet multi_select=true.")
    }
}
