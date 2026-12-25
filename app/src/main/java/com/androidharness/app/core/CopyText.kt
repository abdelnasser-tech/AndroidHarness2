package com.androidharness.app.core

/** Clean-room copy payload formatting for chat, code, thoughts, and tool activity. */
object CopyText {
    const val MAX_CLIPBOARD_CHARS = 400_000

    fun clipboard(text: String): String = text.take(MAX_CLIPBOARD_CHARS)

    /** Over the clipboard binder cap the full text must travel as a file, never truncated silently. */
    fun needsFile(text: String): Boolean = text.length > MAX_CLIPBOARD_CHARS

    /** Readable plain text from Markdown source. Code contents stay verbatim. */
    fun plainMarkdown(markdown: String): String {
        val out = mutableListOf<String>()
        var inFence = false
        markdown.lines().forEach { raw ->
            val line = raw.trimEnd()
            if (line.trimStart().startsWith("```") || line.trimStart().startsWith("~~~")) {
                inFence = !inFence
                return@forEach
            }
            if (inFence) { out += line; return@forEach }
            var text = line
                .replace(Regex("^\\s{0,3}#{1,6}\\s+"), "")
                .replace(Regex("^\\s*>\\s?"), "")
                .replace(Regex("^\\s*[-*+]\\s+"), "- ")
                .replace(Regex("^\\s*(\\d+)[.)]\\s+"), "$1. ")
                .replace(Regex("!\\[([^]]*)]\\([^)]*\\)"), "$1")
                .replace(Regex("\\[([^]]+)]\\(([^)]+)\\)"), "$1 ($2)")
                .replace(Regex("(\\*\\*|__)(.+?)\\1"), "$2")
                .replace(Regex("(?<!\\w)(\\*|_)(.+?)\\1(?!\\w)"), "$2")
                .replace(Regex("~~(.+?)~~"), "$1")
                .replace(Regex("`([^`]+)`"), "$1")
            if (text.matches(Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$"))) text = ""
            out += text
        }
        return out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
    }

    fun xmlSource(role: String, text: String): String {
        fun esc(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")
        return "<message role=\"${esc(role)}\">\n${esc(text.trim())}\n</message>"
    }

    fun codeMarkdown(code: String, language: String): String {
        val longestRun = Regex("`+").findAll(code).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longestRun + 1))
        val lang = language.trim().takeWhile { !it.isWhitespace() }
        return "$fence$lang\n${code.trimEnd('\n')}\n$fence"
    }

    fun tableMarkdown(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val width = rows.maxOf { it.size }.coerceAtLeast(1)
        fun line(row: List<String>) = (0 until width).joinToString(" | ", prefix = "| ", postfix = " |") { index ->
            row.getOrElse(index) { "" }.replace("\\", "\\\\").replace("|", "\\|").replace("\n", "<br>")
        }
        return buildList {
            add(line(rows.first()))
            add((0 until width).joinToString(" | ", prefix = "| ", postfix = " |") { "---" })
            rows.drop(1).forEach { add(line(it)) }
        }.joinToString("\n")
    }

    fun toolCall(name: String, argumentsJson: String): String =
        "Tool call: $name\n${codeMarkdown(argumentsJson.ifBlank { "{}" }, "json")}"

    fun toolResult(name: String, result: String, isError: Boolean = false): String =
        "Tool ${if (isError) "error" else "result"}: $name\n${result.ifBlank { "(empty)" }}"

    fun toolBoth(name: String, argumentsJson: String, result: String?, isError: Boolean = false): String =
        toolCall(name, argumentsJson) + "\n\n" + toolResult(name, result.orEmpty(), isError)

    fun thoughts(thinking: String, activityLabels: List<String> = emptyList()): String = buildList {
        if (thinking.isNotBlank()) add(thinking.trim())
        if (activityLabels.isNotEmpty()) add(activityLabels.joinToString("\n") { "- $it" })
    }.joinToString("\n\n")

    fun activity(messages: List<ChatMessage>, results: Map<String, ChatMessage?> = emptyMap()): String =
        messages.flatMap { message ->
            buildList {
                if (message.thinking.isNotBlank()) add("Thoughts\n${message.thinking.trim()}")
                if (message.text.isNotBlank()) add(message.text.trim())
                message.toolCalls.forEach { call ->
                    val result = results[call.id]
                    add(toolBoth(call.name, call.argumentsJson, result?.text, result?.isError == true))
                }
            }
        }.joinToString("\n\n---\n\n")

    enum class Scope { WHOLE_TURN, ALL_ASSISTANT, THOUGHTS_ACTIVITY_TOOLS, USER_ASSISTANT, MESSAGE, ONLY_FAILS }
    enum class Format { PLAIN, MARKDOWN, XML }

    private fun esc(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    /**
     * One export block. [at] is the stored message timestamp (epoch millis,
     * 0 = unknown and omitted, never invented); [durationMs] is a stored or
     * measured duration (thinking/model time, or a tool's "[took Xs]" note),
     * null/0 = unknown and omitted; [durationLabel] names it in text formats
     * ("thought", "model", "took").
     */
    private data class Block(
        val kind: String,
        val text: String,
        val at: Long = 0,
        val durationMs: Long? = null,
        val durationLabel: String = "took",
    )

    private val timestampFormat = java.time.format.DateTimeFormatter
        .ofPattern("yyyy-MM-dd HH:mm:ssXXX", java.util.Locale.ROOT)

    private fun timestamp(at: Long, zone: java.time.ZoneId): String? =
        if (at <= 0) null else java.time.OffsetDateTime
            .ofInstant(java.time.Instant.ofEpochMilli(at), zone)
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
            .format(timestampFormat)

    /** "850ms", "3.2s", "2m 13s", "1h 4m 5s". Locale-independent. */
    private fun duration(ms: Long): String = when {
        ms < 1_000 -> "${ms}ms"
        ms < 60_000 -> String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)
            .replace(".0s", "s")
        else -> {
            val totalSeconds = (ms + 500) / 1000
            val parts = listOf(
                totalSeconds / 3600 to "h",
                totalSeconds % 3600 / 60 to "m",
                totalSeconds % 60 to "s",
            ).filter { it.first > 0 }
            parts.joinToString(" ") { "${it.first}${it.second}" }
        }
    }

    private val tookNote = Regex("""\[took ([0-9]+(?:[.,][0-9]+)?)s]\s*$""")
    private val elapsedMsField = Regex("\"elapsed_ms\"\\s*:\\s*([0-9]+)")

    /**
     * Measured tool duration already stored in the result text: the guard's
     * trailing "[took Xs]" note, or "elapsed_ms" in the image envelope JSON.
     * Anchored to the end / envelope so tool output merely quoting a note is
     * not mistaken for a measurement. Null when neither was recorded.
     */
    private fun toolDurationMs(resultText: String): Long? {
        val trimmed = resultText.trim()
        tookNote.find(trimmed)?.groupValues?.get(1)?.let { seconds ->
            return (seconds.replace(',', '.').toDouble() * 1000).toLong()
        }
        if (trimmed.startsWith("{")) {
            elapsedMsField.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        }
        return null
    }

    /** " · <timestamp> · thought 12s" suffix for a text-format block header. */
    private fun metaSuffix(block: Block, zone: java.time.ZoneId): String = buildString {
        timestamp(block.at, zone)?.let { append(" · ").append(it) }
        block.durationMs?.takeIf { it > 0 }?.let {
            append(" · ").append(block.durationLabel).append(' ').append(duration(it))
        }
    }

    /** XML attributes for a block's timing, empty when unknown. */
    private fun metaAttrs(block: Block, zone: java.time.ZoneId): String = buildString {
        timestamp(block.at, zone)?.let { append(" timestamp=\"").append(esc(it)).append('"') }
        block.durationMs?.takeIf { it > 0 }?.let { append(" duration_ms=\"").append(it).append('"') }
    }

    /**
     * Turn start/end/total from stored timestamps only: every message in the
     * turn plus the results of tool calls made in it (the results map may
     * hold other turns' results, so it is filtered by call id). Null when
     * fewer than two timestamps are known — a single known time cannot
     * honestly be called the start, the end, or a total.
     */
    private fun turnSpan(
        messages: List<ChatMessage>,
        results: Map<String, ChatMessage?>,
    ): Pair<Long, Long>? {
        val callIds = messages.flatMap { it.toolCalls }.map { it.id }
        val stamps = (messages.map { it.createdAt } +
            callIds.mapNotNull { results[it]?.createdAt }).filter { it > 0 }
        if (stamps.size < 2) return null
        return stamps.min() to stamps.max()
    }

    private fun spanLine(span: Pair<Long, Long>, zone: java.time.ZoneId): String =
        "Turn: ${timestamp(span.first, zone)} → ${timestamp(span.second, zone)}" +
            " (took ${duration(span.second - span.first)})"

    private fun spanAttrs(span: Pair<Long, Long>?, zone: java.time.ZoneId): String =
        if (span == null) "" else " started_at=\"${esc(timestamp(span.first, zone).orEmpty())}\"" +
            " ended_at=\"${esc(timestamp(span.second, zone).orEmpty())}\"" +
            " duration_ms=\"${span.second - span.first}\""

    /**
     * Full turn payload. [messages] is every message sharing the turn id in
     * chronological order, [results] maps tool call ids to full TOOL messages.
     * Nothing is truncated here, the clipboard helper applies its binder cap
     * and the preview shows that exact capped text.
     *
     * Timing is export-only decoration from stored values: each block carries
     * its message timestamp and known duration (thinking/model/tool), and
     * every scope except MESSAGE opens with the turn start, end, and total
     * when at least two stored timestamps are known. Unknown times are
     * omitted, never estimated. History bytes are untouched.
     */
    fun turn(
        messages: List<ChatMessage>,
        results: Map<String, ChatMessage?> = emptyMap(),
        scope: Scope = Scope.WHOLE_TURN,
        format: Format = Format.MARKDOWN,
        message: ChatMessage? = null,
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        userText: (ChatMessage) -> String = { it.text },
    ): String {
        if (scope == Scope.ONLY_FAILS) return fails(messages, results, format, zone)
        val selected = when (scope) {
            Scope.MESSAGE -> listOfNotNull(message ?: messages.lastOrNull { it.role == Role.ASSISTANT })
            else -> messages
        }
        val blocks = mutableListOf<Block>()
        fun add(kind: String, text: String, at: Long = 0, durationMs: Long? = null,
                durationLabel: String = "took") {
            if (text.isNotBlank()) blocks += Block(kind, text.trim(), at, durationMs, durationLabel)
        }
        val callIds = selected.flatMap { it.toolCalls }.map { it.id }.toSet()
        selected.forEach { msg ->
            when (msg.role) {
                Role.USER -> if (scope == Scope.WHOLE_TURN || scope == Scope.USER_ASSISTANT || scope == Scope.MESSAGE) {
                    add("user", userText(msg), msg.createdAt)
                }
                Role.ASSISTANT -> {
                    if (scope == Scope.WHOLE_TURN || scope == Scope.THOUGHTS_ACTIVITY_TOOLS || scope == Scope.MESSAGE) {
                        add("think", msg.thinking, msg.createdAt,
                            msg.thinkingMs.takeIf { it > 0 }, "thought")
                    }
                    if (scope != Scope.THOUGHTS_ACTIVITY_TOOLS) {
                        add("assistant", msg.text, msg.createdAt,
                            msg.generationMs.takeIf { it > 0 }, "model")
                    } else if (msg.toolCalls.isNotEmpty()) {
                        add("activity", msg.text, msg.createdAt,
                            msg.generationMs.takeIf { it > 0 }, "model")
                    }
                    if (scope == Scope.WHOLE_TURN || scope == Scope.THOUGHTS_ACTIVITY_TOOLS || scope == Scope.MESSAGE) {
                        msg.toolCalls.forEach { call ->
                            add("tool_call:${call.name}", call.argumentsJson.ifBlank { "{}" }, msg.createdAt)
                            val result = results[call.id]
                            if (result != null) add("tool_result:${call.name}",
                                result.text.ifBlank { "(empty)" }, result.createdAt,
                                toolDurationMs(result.text))
                        }
                    }
                }
                Role.TOOL -> if (scope != Scope.ALL_ASSISTANT && scope != Scope.USER_ASSISTANT &&
                    (msg.toolCallId.isNullOrEmpty() || msg.toolCallId !in callIds)) {
                    // Orphan result whose call is not in this turn list, still part of everything.
                    add("tool_result:${msg.toolName ?: "tool"}", msg.text.ifBlank { "(empty)" },
                        msg.createdAt, toolDurationMs(msg.text))
                }
                Role.SYSTEM -> Unit
            }
        }
        val visibleBlocks = if (format == Format.XML) blocks else blocks.filter {
            it.kind == "user" || it.kind == "assistant"
        }
        if (visibleBlocks.isEmpty()) return ""
        // MESSAGE is one message, so a turn total would mislabel its scope;
        // every wider scope gets the turn span when it is honestly known.
        val span = if (scope == Scope.MESSAGE) null else turnSpan(messages, results)
        val body = when (format) {
            Format.PLAIN -> visibleBlocks.joinToString("\n\n") { block ->
                val (kind, text) = block.kind to block.text
                val label = when {
                    kind == "user" -> "User"
                    kind == "assistant" -> "Assistant"
                    kind == "think" -> "Thoughts"
                    kind == "activity" -> "Activity"
                    kind.startsWith("tool_call:") -> "Tool call: ${kind.substringAfter(':')}"
                    kind.startsWith("tool_result:") -> "Tool result: ${kind.substringAfter(':')}"
                    else -> kind
                }
                "$label${metaSuffix(block, zone)}\n${if (kind == "assistant" || kind == "user" || kind == "activity") plainMarkdown(text) else text}"
            }
            Format.MARKDOWN -> visibleBlocks.joinToString("\n\n") { block ->
                val (kind, text) = block.kind to block.text
                val meta = metaSuffix(block, zone)
                when {
                    kind == "user" -> "## User$meta\n\n$text"
                    kind == "assistant" -> "## Assistant$meta\n\n$text"
                    kind == "think" -> "## Thoughts$meta\n\n$text"
                    kind == "activity" -> "## Activity$meta\n\n$text"
                    kind.startsWith("tool_call:") -> "### Tool call: ${kind.substringAfter(':')}$meta\n\n${codeMarkdown(text, "json")}"
                    kind.startsWith("tool_result:") -> "### Tool result: ${kind.substringAfter(':')}$meta\n\n$text"
                    else -> text
                }
            }
            Format.XML -> buildString {
                append("<turn").append(spanAttrs(span, zone)).append(">\n")
                blocks.forEach { block ->
                    val (kind, text) = block.kind to block.text
                    val meta = metaAttrs(block, zone)
                    when {
                        kind == "user" -> append("<message role=\"user\"$meta>\n${esc(text)}\n</message>\n")
                        kind == "assistant" -> append("<message role=\"assistant\"$meta>\n${esc(text)}\n</message>\n")
                        kind == "think" -> append("<think$meta>\n${esc(text)}\n</think>\n")
                        kind == "activity" -> append("<activity$meta>\n${esc(text)}\n</activity>\n")
                        kind.startsWith("tool_call:") -> append("<tool_call name=\"${esc(kind.substringAfter(':'))}\"$meta>\n${esc(text)}\n</tool_call>\n")
                        kind.startsWith("tool_result:") -> append("<tool_result name=\"${esc(kind.substringAfter(':'))}\"$meta>\n${esc(text)}\n</tool_result>\n")
                    }
                }
                append("</turn>")
            }
        }
        return if (span == null || format == Format.XML) body
            else spanLine(span, zone) + "\n\n" + body
    }

    /** Args in a fails payload are a summary, not a second copy of a huge write. */
    private const val MAX_FAIL_ARGS_CHARS = 2_000

    // Tools whose result text carries the structured "exit code:" line the
    // shell/git/device-shell tools emit (same line VerificationEvidence reads).
    private fun emitsExitCode(name: String): Boolean =
        name == "shell" || name == "device_owner_shell" || name.startsWith("git_")

    private val exitCodeLine = Regex("(?m)^exit code: (-?\\d+|killed \\(timeout\\))")

    /**
     * A tool result failed when its structured error flag is set (tool
     * errors, policy/hook blocks and loop-breaker refusals all persist as
     * isError results), or when a shell-like result reports a nonzero or
     * killed exit code even though the flag stayed clear.
     */
    private fun isFailedResult(name: String, result: ChatMessage): Boolean {
        if (result.isError) return true
        if (!emitsExitCode(name)) return false
        val code = exitCodeLine.find(result.text)?.groupValues?.get(1) ?: return false
        return code == "killed (timeout)" || (code.toIntOrNull() ?: 0) != 0
    }

    /**
     * Only the failed items of a turn: failed tool calls with an args
     * summary and their error output, plus assistant/system segments whose
     * structured error flag is set. Empty string when nothing failed.
     * Tool output was already redacted at execution time; the same
     * [com.androidharness.app.tools.SecretRedactor] runs again here because
     * arguments persist as the model emitted them and a fails payload is
     * exactly what gets pasted elsewhere for debugging.
     */
    private fun fails(
        messages: List<ChatMessage>,
        results: Map<String, ChatMessage?>,
        format: Format,
        zone: java.time.ZoneId,
    ): String {
        fun redact(text: String) = com.androidharness.app.tools.SecretRedactor.redact(text)
        fun argsSummary(argumentsJson: String): String {
            val args = redact(argumentsJson.ifBlank { "{}" })
            return if (args.length <= MAX_FAIL_ARGS_CHARS) args
            else args.take(MAX_FAIL_ARGS_CHARS) + "\n… [args truncated, ${args.length} chars total]"
        }
        // Same block shape as turn(): fail_call:<name>, fail_result:<name>,
        // error:<role>, each with its stored timestamp/duration when known.
        val blocks = mutableListOf<Block>()
        val seenCallIds = mutableSetOf<String>()
        messages.forEach { msg ->
            when (msg.role) {
                Role.ASSISTANT -> {
                    if (msg.isError) {
                        val fromThinking = msg.text.isBlank()
                        val text = if (fromThinking) msg.thinking else msg.text
                        if (text.isNotBlank()) blocks += Block("error:assistant",
                            redact(text.trim()), msg.createdAt,
                            (if (fromThinking) msg.thinkingMs else msg.generationMs)
                                .takeIf { it > 0 },
                            if (fromThinking) "thought" else "model")
                    }
                    msg.toolCalls.forEach { call ->
                        seenCallIds += call.id
                        val result = results[call.id]
                            ?: messages.firstOrNull { it.role == Role.TOOL && it.toolCallId == call.id }
                        if (result != null && isFailedResult(call.name, result)) {
                            blocks += Block("fail_call:${call.name}",
                                argsSummary(call.argumentsJson), msg.createdAt)
                            blocks += Block("fail_result:${call.name}",
                                redact(result.text.ifBlank { "(empty)" }.trim()),
                                result.createdAt, toolDurationMs(result.text))
                        }
                    }
                }
                Role.TOOL -> {
                    // Orphan failed result whose call is not in this turn list.
                    val name = msg.toolName ?: "tool"
                    if ((msg.toolCallId.isNullOrEmpty() || msg.toolCallId !in seenCallIds) &&
                        isFailedResult(name, msg)
                    ) {
                        blocks += Block("fail_result:$name",
                            redact(msg.text.ifBlank { "(empty)" }.trim()),
                            msg.createdAt, toolDurationMs(msg.text))
                    }
                }
                Role.SYSTEM -> if (msg.isError && msg.text.isNotBlank()) {
                    blocks += Block("error:system", redact(msg.text.trim()), msg.createdAt)
                }
                Role.USER -> Unit
            }
        }
        val visibleBlocks = blocks
        if (visibleBlocks.isEmpty()) return ""
        // The header is the whole turn's span, labelled as such, even though
        // only its failures follow.
        val span = turnSpan(messages, results)
        val body = when (format) {
            Format.PLAIN -> visibleBlocks.joinToString("\n\n") { block ->
                val (kind, text) = block.kind to block.text
                val meta = metaSuffix(block, zone)
                when {
                    kind.startsWith("fail_call:") -> "Failed tool call: ${kind.substringAfter(':')}$meta\n$text"
                    kind.startsWith("fail_result:") -> "Tool error: ${kind.substringAfter(':')}$meta\n$text"
                    else -> "Error$meta\n$text"
                }
            }
            Format.MARKDOWN -> visibleBlocks.joinToString("\n\n") { block ->
                val (kind, text) = block.kind to block.text
                val meta = metaSuffix(block, zone)
                when {
                    kind.startsWith("fail_call:") ->
                        "### Failed tool call: ${kind.substringAfter(':')}$meta\n\n${codeMarkdown(text, "json")}"
                    kind.startsWith("fail_result:") -> "### Tool error: ${kind.substringAfter(':')}$meta\n\n$text"
                    else -> "## Error$meta\n\n$text"
                }
            }
            Format.XML -> buildString {
                append("<turn scope=\"only_fails\"").append(spanAttrs(span, zone)).append(">\n")
                blocks.forEach { block ->
                    val (kind, text) = block.kind to block.text
                    val meta = metaAttrs(block, zone)
                    when {
                        kind.startsWith("fail_call:") -> append(
                            "<tool_call name=\"${esc(kind.substringAfter(':'))}\" failed=\"true\"$meta>\n${esc(text)}\n</tool_call>\n")
                        kind.startsWith("fail_result:") -> append(
                            "<tool_result name=\"${esc(kind.substringAfter(':'))}\" is_error=\"true\"$meta>\n${esc(text)}\n</tool_result>\n")
                        else -> append(
                            "<error role=\"${esc(kind.substringAfter(':'))}\"$meta>\n${esc(text)}\n</error>\n")
                    }
                }
                append("</turn>")
            }
        }
        return if (span == null || format == Format.XML) body
            else spanLine(span, zone) + "\n\n" + body
    }
}
