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
                val label = fieldText(obj, "label", "option", "text", "value", "title", "name", "answer", "choice")
                if (label == null) {
                    read(item, depth = 1, wholeList = false).map { AskUserOption(it) }
                } else {
                    val description = fieldText(obj, "description", "detail", "details", "summary")
                        ?.takeIf { it != label }
                    val recommended = fieldFlag(obj, "recommended")
                    listOf(AskUserOption(label, description, recommended))
                }
            }
        }.distinctBy { it.label.lowercase() }
    }

    /**
     * Malformed model field names repaired before the original card:
     * descriptiondelta, recommended*, recommended_options and similar
     * variants normalize to the canonical field. Original UI unchanged.
     */
    private fun normalizedKey(key: String): String = key.lowercase().filter { it.isLetterOrDigit() }

    private fun field(obj: JsonObject, vararg names: String): JsonElement? {
        val wanted = names.map { normalizedKey(it) }
        return obj.entries.firstOrNull { (key, _) ->
            val normalized = normalizedKey(key)
            wanted.any { normalized == it || normalized.startsWith(it) }
        }?.value
    }

    private fun fieldText(obj: JsonObject, vararg names: String): String? =
        (field(obj, *names) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }

    private fun fieldFlag(obj: JsonObject, name: String): Boolean =
        when (val value = field(obj, name)) {
            is JsonPrimitive -> value.contentOrNull?.trim()?.lowercase() in
                setOf("true", "yes", "recommended", "1")
            is JsonArray -> value.isNotEmpty()
            else -> false
        }

    /** Top-level recommended, recommended*, or recommended_options. */
    fun parseRecommended(args: JsonObject): List<String> =
        parse(field(args, "recommended"))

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
 * Vanilla ask_user has no quality gate. One minimal exception, from the
 * device report-card loop (4.1-78): a heading with no question cue whose
 * options are report paragraphs is not a choice. Reject so the model
 * reports in text or asks a real question. Everything else cards as-is.
 */
internal fun askUserReportDumpRejection(
    question: String,
    options: List<AskUserOption>,
    priorRejections: Int = 0,
): String? {
    val q = question.trim().trim('*', '#', ' ')
    val asksSomething = '?' in q || Regex(
        "\\b(choose|pick|select|which|should|want|prefer|approve|confirm|decide|decision)\\b|your call",
        RegexOption.IGNORE_CASE,
    ).containsMatchIn(q)
    val paragraph = options.any { (it.label.length + (it.description?.length ?: 0)) > 200 }
    if (asksSomething || !paragraph) return null
    // A second consecutive dump gets a hard stop, so a rejection loop
    // ends in plain text instead of re-carding. A corrected genuine
    // question never reaches here: it passes the check above and cards.
    if (priorRejections >= 1) return "ask_user rejected again: that is still a report, not a question. " +
        "Do not call ask_user again this turn; finish in plain text."
    return "ask_user rejected: that is a report, not a question. Report it in text " +
        "and continue, or ask one short question with short options."
}

/**
 * Conservative detector for a final answer that presents bounded choices
 * as a numbered or bulleted list and asks the user to reply with a choice.
 * Ordinary lists, instructions, study questions, code, and quoted text do
 * not match: an explicit choose/reply instruction plus 2 to 8 sequential
 * options is required.
 *
 * A confident parse is converted by the harness directly into an
 * ask_user card. It never depends on the model obeying a reprompt, and
 * it never requires an ask_user schema to be attached in an existing
 * chat, so converting the draft cannot rewrite the frozen tool prefix.
 */
internal object BoundedChoiceGuard {
    /**
     * [preamble] is report text before the choice section. It is kept as
     * the assistant text beside the card, never discarded with the list.
     */
    data class Parsed(
        val question: String,
        val options: List<AskUserOption>,
        val multiSelect: Boolean,
        val preamble: String = "",
    )

    private data class Segment(
        val firstLine: Int,
        val lastLine: Int,
        val rawOptions: List<String>,
        val numbered: Boolean,
    )

    private val optionLine = Regex("""^\s*(?:(\d{1,2})[.)]|[-*•])\s+(.+)$""")
    private val chooseCue = Regex(
        """(?i)(reply with|respond with|answer with|choose|pick|select|which (one|option|scope|approach)|let me know which)""",
    )
    private val replyFooter = Regex(
        """(?i)^\s*(reply|respond|answer) with (a |the )?(number|option|choice)""",
    )
    private val recommendedMarker = Regex("""(?i)[(\[]\s*recommended\s*[)\]]|^\s*recommended\s*[:\-]\s*""")
    private val studyCue = Regex("""(?i)\b(quiz|exam|test question|which is correct|correct answer)\b""")

    fun parse(text: String): Parsed? = parseInternal(text, relaxed = false)

    /**
     * Whether a confident choice may card beside this round's tool
     * calls, given each call's name and per-call read-only verdict.
     * A final todo_write never bypasses the card. Read-only calls
     * cannot enact any of the options, so the question the model
     * posed is still genuinely pending and the synthetic ask_user,
     * appended after them, executes after they finish. Any mutating
     * call means the model is already acting: narration beside it is
     * plan or preamble, and carding would ask after the fact, so the
     * guard skips. Unknown tools are not read-only.
     */
    fun eligibleBesideCalls(calls: List<Pair<String, Boolean>>): Boolean =
        calls.all { (name, readOnly) -> name == "todo_write" || readOnly }

    /**
     * Second-pass parse after one reprompt. The model repeating a bounded
     * list is itself the confidence signal, so short explained options
     * card here even when the first pass was too conservative. Code,
     * quotes, and study questions still never card.
     */
    fun parseRelaxed(text: String): Parsed? = parseInternal(text, relaxed = true)

    /** Bounded list plus cue, but first-pass confidence too low to card. */
    fun isUncertain(text: String): Boolean =
        parse(text) == null && parseRelaxed(text) != null

    /**
     * The choice must be the trailing section of the message: a question
     * paragraph, the option list, and an optional reply footer. Code
     * fences, quotes, and study cues reject only inside that section;
     * a preceding work report containing them does not block a clean
     * trailing choice, and the report is preserved as [Parsed.preamble].
     * Options inside a fence or quote never form a segment, and text
     * after the list (other than the footer) means the list was not the
     * final ask, so nothing is carded and nothing is discarded.
     */
    private fun parseInternal(text: String, relaxed: Boolean): Parsed? {
        val lines = text.lines()
        fun isFence(line: String): Boolean {
            val trimmed = line.trimStart()
            return trimmed.startsWith("```") || trimmed.startsWith("~~~")
        }
        fun isQuote(line: String): Boolean = line.trimStart().startsWith(">")
        fun paragraphContinuesSequence(
            all: List<String>, start: Int, expectedNumber: Int,
        ): Boolean {
            var j = start
            var paragraphLines = 0
            // Multiple blank-line paragraphs may belong to one
            // option; every paragraph line re-checks fence, quote,
            // heading, footer, and study cues (4.1-172 minor), and
            // the look-ahead still must end at the exact next
            // numbered option, so a report section never joins.
            while (j < all.size) {
                val l = all[j]
                if (l.isBlank()) { j++; continue }
                // The next option line terminates the paragraph
                // (no blank line required before it).
                if (optionLine.matchEntire(l) != null) break
                if (isFence(l) || isQuote(l) ||
                    l.trimStart().startsWith("#") ||
                    replyFooter.containsMatchIn(l) ||
                    studyCue.containsMatchIn(l)
                ) return false
                paragraphLines++
                if (paragraphLines > 16) return false
                j++
            }
            if (j >= all.size) return false
            val next = optionLine.matchEntire(all[j]) ?: return false
            return next.groupValues[1].toIntOrNull() == expectedNumber
        }

        // Segment the message into candidate option lists. Fenced and
        // quoted lines never join a segment.
        val segments = mutableListOf<Segment>()
        var rawOptions = mutableListOf<String>()
        var firstLine = -1
        var lastLine = -1
        var expected = 1
        var numbered = false
        var pendingBlank = false
        var inFence = false
        // Blank-line paragraph tentatively inside the current numbered
        // option (Dec 31, 2026 screenshot: option 1, blank line,
        // explanation paragraph, then options 2-4). It only joins the
        // option if the next numbered line continues the sequence;
        // otherwise the segment closes exactly as before and the
        // paragraph stays trailing content the card must not discard.
        val bufferedContinuation = mutableListOf<String>()
        fun closeSegment() {
            if (rawOptions.isNotEmpty()) {
                segments += Segment(firstLine, lastLine, rawOptions.toList(), numbered)
            }
            rawOptions = mutableListOf()
            firstLine = -1
            lastLine = -1
            expected = 1
            numbered = false
            pendingBlank = false
            bufferedContinuation.clear()
        }
        fun startSegment(index: Int, body: String, isNumbered: Boolean) {
            firstLine = index
            lastLine = index
            numbered = isNumbered
            expected = 2
            rawOptions += body
            pendingBlank = false
        }
        for ((index, line) in lines.withIndex()) {
            if (isFence(line)) {
                inFence = !inFence
                closeSegment()
                continue
            }
            if (inFence || isQuote(line) || replyFooter.containsMatchIn(line)) {
                closeSegment()
                continue
            }
            val match = optionLine.matchEntire(line)
            if (match == null) {
                when {
                    line.isBlank() -> if (rawOptions.isNotEmpty()) pendingBlank = true
                    // Wrapped continuation of the current option.
                    rawOptions.isNotEmpty() && !pendingBlank &&
                        bufferedContinuation.isEmpty() &&
                        index == lastLine + 1 && !line.trimStart().startsWith("#") -> {
                        rawOptions[rawOptions.lastIndex] =
                            rawOptions.last() + " " + line.trim()
                        lastLine = index
                    }
                    // Blank-line paragraph inside a numbered option:
                    // buffer it only when bounded look-ahead proves it
                    // belongs to this option: the paragraph (at most 8
                    // lines, no fence, quote, heading, reply footer, or
                    // study cue) is followed, after optional blanks, by
                    // the next numbered line continuing the exact
                    // sequence. Otherwise the segment closes as before.
                    rawOptions.isNotEmpty() && numbered &&
                        !line.trimStart().startsWith("#") &&
                        paragraphContinuesSequence(lines, index, expected) -> {
                        bufferedContinuation += line.trim()
                    }
                    else -> closeSegment()
                }
                continue
            }
            val number = match.groupValues[1].toIntOrNull()
            val body = match.groupValues[2].trim()
            if (number != null) {
                when {
                    rawOptions.isEmpty() -> if (number == 1) startSegment(index, body, true)
                    number == expected -> {
                        if (bufferedContinuation.isNotEmpty()) {
                            rawOptions[rawOptions.lastIndex] =
                                rawOptions.last() + " " +
                                    bufferedContinuation.joinToString(" ")
                            bufferedContinuation.clear()
                        }
                        rawOptions += body
                        lastLine = index
                        expected++
                        pendingBlank = false
                    }
                    else -> {
                        closeSegment()
                        if (number == 1) startSegment(index, body, true)
                    }
                }
            } else if (rawOptions.isEmpty()) {
                startSegment(index, body, false)
            } else {
                rawOptions += body
                lastLine = index
                pendingBlank = false
            }
        }
        closeSegment()

        // Only the last list can be the final ask.
        val segment = segments.lastOrNull() ?: return null
        if (segment.rawOptions.size !in 2..8) return null

        // After the list: only blank lines and one reply-footer / choose
        // paragraph may follow. Anything else is content the card would
        // discard, so the list is not carded.
        val trailing = (segment.lastLine + 1 until lines.size)
            .filter { lines[it].isNotBlank() }
        var trailingText = ""
        if (trailing.isNotEmpty()) {
            val oneParagraph = trailing.zipWithNext().all { (a, b) -> b == a + 1 }
            trailingText = trailing.joinToString("\n") { lines[it] }
            val isFooter = replyFooter.containsMatchIn(lines[trailing.first()]) ||
                chooseCue.containsMatchIn(trailingText)
            if (!oneParagraph || !isFooter || trailing.any { isFence(lines[it]) || isQuote(lines[it]) }) {
                return null
            }
        }

        // Question: the paragraph immediately above the list. Report
        // text above that paragraph is preamble, preserved beside the
        // card. A fence, quote, or earlier list directly above the
        // options means there is no question paragraph.
        var questionEnd = segment.firstLine - 1
        while (questionEnd >= 0 && lines[questionEnd].isBlank()) questionEnd--
        var questionStart = questionEnd
        var preambleEnd = segment.firstLine - 1
        var question = ""
        if (questionEnd >= 0 && !isFence(lines[questionEnd]) && !isQuote(lines[questionEnd]) &&
            optionLine.matchEntire(lines[questionEnd]) == null &&
            !replyFooter.containsMatchIn(lines[questionEnd])
        ) {
            while (questionStart - 1 >= 0) {
                val above = lines[questionStart - 1]
                if (above.isBlank() || isFence(above) || isQuote(above) ||
                    optionLine.matchEntire(above) != null ||
                    replyFooter.containsMatchIn(above)
                ) break
                questionStart--
                if (above.trimStart().startsWith("#")) break
            }
            question = lines.subList(questionStart, questionEnd + 1)
                .joinToString("\n") { it.trim().removePrefix("#").trim() }.trim()
            preambleEnd = questionStart - 1
            // A long report paragraph ending in the question line: the
            // card asks the last line, the rest stays in the preamble.
            if (question.length > 600 && questionEnd > questionStart) {
                question = lines[questionEnd].trim()
                preambleEnd = questionEnd - 1
            }
        }
        val preamble = if (preambleEnd >= 0) {
            lines.subList(0, preambleEnd + 1).joinToString("\n").trimEnd()
        } else ""

        // Protections scoped to the choice section itself.
        val sectionText = listOf(question, segment.rawOptions.joinToString("\n"), trailingText)
            .joinToString("\n")
        if (sectionText.contains("```") || sectionText.contains("~~~")) return null
        if (studyCue.containsMatchIn(sectionText)) return null
        if (!chooseCue.containsMatchIn(sectionText)) return null

        // A trailing "Your own answer" option duplicates the card's
        // built-in free-form answer; drop it when real options remain.
        val rawOptionTexts = segment.rawOptions.let { raws ->
            val last = raws.lastOrNull()?.trim()?.trimEnd('.', ':')?.lowercase()
            if (raws.size >= 3 && last in setOf("your own answer", "other")
            ) raws.dropLast(1) else raws
        }
        val options = rawOptionTexts.map { raw ->
            val recommended = recommendedMarker.containsMatchIn(raw)
            val body = recommendedMarker.replace(raw, " ")
                .replace(Regex("\\s+"), " ").trim()
            option(body, recommended)
        }
        if (options.any { it.label.isBlank() }) return null
        // Short bare options are as likely a study question as a decision.
        // Guard only explained choices on the first pass: most options
        // carry a description, or the option text is long enough to be
        // scope descriptions, or the footer explicitly asks for a number
        // for a scope or approach decision.
        val explained = options.count { !it.description.isNullOrBlank() }
        val optionChars = options.sumOf { it.label.length + (it.description?.length ?: 0) }
        val explicitScope = Regex("""(?i)which (scope|approach|option)""").containsMatchIn(sectionText) &&
            replyFooter.containsMatchIn(sectionText)
        if (!relaxed && explained < 2 && optionChars < 120 && !explicitScope) return null
        if (!segment.numbered && !Regex("""(?i)reply with|choose|pick|select""").containsMatchIn(sectionText)) return null
        // A report checklist that merely contains a choose cue ("reply
        // with", "select", ...) is still a report, not a choice: the
        // same minimal dump check the model-called path uses applies
        // here, so synthetic cards cannot bypass it (Gemini line
        // review, 4.1-79). Genuine choices ask something and pass.
        val effectiveQuestion = question.ifBlank { "Which option should I use?" }
        if (askUserReportDumpRejection(effectiveQuestion, options) != null) return null
        val multi = Regex("""(?i)all that apply|multiple|select all""").containsMatchIn(sectionText)
        return Parsed(
            question.ifBlank { "Which option should I use?" }.take(600),
            options,
            multi,
            preamble,
        )
    }

    private fun option(body: String, recommended: Boolean): AskUserOption {
        val bold = Regex("""^\*\*(.+?)\*\*\s*(?:[:\-–—]\s*)?(.*)$""").matchEntire(body)
        val split = when {
            bold != null -> bold.groupValues[1].trim() to bold.groupValues[2].trim()
            body.contains(": ") && body.substringBefore(": ").length <= 80 &&
                !body.substringBefore(": ").contains(". ") ->
                body.substringBefore(": ").trim() to body.substringAfter(": ").trim()
            body.contains(" - ") && body.substringBefore(" - ").length <= 80 &&
                !body.substringBefore(" - ").contains(". ") ->
                body.substringBefore(" - ").trim() to body.substringAfter(" - ").trim()
            body.length > 80 -> shortLabel(body) to body
            else -> body to ""
        }
        return AskUserOption(
            label = split.first.removeSurrounding("**").trim(),
            description = split.second.takeIf { it.isNotBlank() },
            recommended = recommended,
        )
    }

    /** First clause or sentence, bounded, without losing the full text. */
    private fun shortLabel(body: String): String {
        // A short first sentence is the title even under 12 chars
        // ("Kill it now. Reversible in practice: ..." labels as the
        // title, never the explanation).
        val sentence = body.indexOf(". ").takeIf { it in 4..80 }
            ?.let { body.take(it) }
        val clause = sentence ?: listOf("; ", ", ")
            .mapNotNull { sep ->
                body.indexOf(sep).takeIf { it in 12..80 }?.let { body.take(it) }
            }
            .minByOrNull { it.length }
        if (clause != null) return clause.trim()
        val cut = body.take(80).substringBeforeLast(' ').trimEnd(',', ';', ':')
        return if (cut.length >= 12) cut else body.take(80).trim()
    }

    /**
     * Synthetic ask_user call for a confident parse. The harness executes
     * it by name through the existing question UI; no attached schema is
     * required, so existing chats keep their frozen tool list exactly.
     * Options are vanilla short strings, matching the restored vanilla
     * schema: emitting legacy rich {label, description, recommended}
     * objects here kept rich-object calls in conversation history,
     * teaching the model to keep generating them (Gemini line review,
     * 4.1-79). A description that carries essential info folds into
     * the string as "label — description"; the recommended marking
     * rides the vanilla top-level recommended field below.
     */
    fun syntheticCall(parsed: Parsed, id: String): com.androidharness.app.core.ToolCallData {
        val args = kotlinx.serialization.json.buildJsonObject {
            put("question", kotlinx.serialization.json.JsonPrimitive(parsed.question))
            put("options", kotlinx.serialization.json.buildJsonArray {
                parsed.options.forEach { option ->
                    val text = option.description?.takeIf { it.isNotBlank() }
                        ?.let { "${option.label} — $it" } ?: option.label
                    add(kotlinx.serialization.json.JsonPrimitive(text))
                }
            })
            if (parsed.multiSelect) {
                put("multi_select", kotlinx.serialization.json.JsonPrimitive(true))
            }
            val recommended = parsed.options.withIndex()
                .filter { it.value.recommended }.map { (it.index + 1).toString() }
            if (recommended.isNotEmpty()) {
                put("recommended", kotlinx.serialization.json.buildJsonArray {
                    recommended.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                })
            }
        }
        return com.androidharness.app.core.ToolCallData(id, "ask_user", args.toString())
    }

    /** Tail instruction for the one uncertain-case reprompt; append-only. */
    fun reprompt(parsed: Parsed): String = buildString {
        append("\n\nYour previous draft presented bounded choices as a text list. Do not send that list. ")
        append("Call ask_user now with this question and these exact options as plain strings, preserving descriptions and the recommended marker. ")
        append("Question: ").append(parsed.question).append("\nOptions:")
        parsed.options.forEachIndexed { index, option ->
            append("\n").append(index + 1).append(". ").append(option.label)
            option.description?.let { append(" - ").append(it) }
            if (option.recommended) append(" (Recommended)")
        }
        if (parsed.multiSelect) append("\nSet multi_select=true.")
    }
}
