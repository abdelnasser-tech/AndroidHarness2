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
     * Full turn payload. [messages] is every message sharing the turn id in
     * chronological order, [results] maps tool call ids to full TOOL messages.
     * Nothing is truncated here, the clipboard helper applies its binder cap
     * and the preview shows that exact capped text.
     */
    fun turn(
        messages: List<ChatMessage>,
        results: Map<String, ChatMessage?> = emptyMap(),
        scope: Scope = Scope.WHOLE_TURN,
        format: Format = Format.MARKDOWN,
        message: ChatMessage? = null,
        userText: (ChatMessage) -> String = { it.text },
    ): String {
        if (scope == Scope.ONLY_FAILS) return fails(messages, results, format)
        val selected = when (scope) {
            Scope.MESSAGE -> listOfNotNull(message ?: messages.lastOrNull { it.role == Role.ASSISTANT })
            else -> messages
        }
        val blocks = mutableListOf<Pair<String, String>>()
        fun add(kind: String, text: String) { if (text.isNotBlank()) blocks += kind to text.trim() }
        val callIds = selected.flatMap { it.toolCalls }.map { it.id }.toSet()
        selected.forEach { msg ->
            when (msg.role) {
                Role.USER -> if (scope == Scope.WHOLE_TURN || scope == Scope.USER_ASSISTANT || scope == Scope.MESSAGE) {
                    add("user", userText(msg))
                }
                Role.ASSISTANT -> {
                    if (scope == Scope.WHOLE_TURN || scope == Scope.THOUGHTS_ACTIVITY_TOOLS || scope == Scope.MESSAGE) {
                        add("think", msg.thinking)
                    }
                    if (scope != Scope.THOUGHTS_ACTIVITY_TOOLS) add("assistant", msg.text)
                    else if (msg.toolCalls.isNotEmpty()) add("activity", msg.text)
                    if (scope == Scope.WHOLE_TURN || scope == Scope.THOUGHTS_ACTIVITY_TOOLS || scope == Scope.MESSAGE) {
                        msg.toolCalls.forEach { call ->
                            add("tool_call:${call.name}", call.argumentsJson.ifBlank { "{}" })
                            val result = results[call.id]
                            if (result != null) add("tool_result:${call.name}", result.text.ifBlank { "(empty)" })
                        }
                    }
                }
                Role.TOOL -> if (scope != Scope.ALL_ASSISTANT && scope != Scope.USER_ASSISTANT &&
                    (msg.toolCallId.isNullOrEmpty() || msg.toolCallId !in callIds)) {
                    // Orphan result whose call is not in this turn list, still part of everything.
                    add("tool_result:${msg.toolName ?: "tool"}", msg.text.ifBlank { "(empty)" })
                }
                Role.SYSTEM -> Unit
            }
        }
        if (blocks.isEmpty()) return ""
        return when (format) {
            Format.PLAIN -> blocks.joinToString("\n\n") { (kind, text) ->
                val label = when {
                    kind == "user" -> "User"
                    kind == "assistant" -> "Assistant"
                    kind == "think" -> "Thoughts"
                    kind == "activity" -> "Activity"
                    kind.startsWith("tool_call:") -> "Tool call: ${kind.substringAfter(':')}"
                    kind.startsWith("tool_result:") -> "Tool result: ${kind.substringAfter(':')}"
                    else -> kind
                }
                "$label\n${if (kind == "assistant" || kind == "user" || kind == "activity") plainMarkdown(text) else text}"
            }
            Format.MARKDOWN -> blocks.joinToString("\n\n") { (kind, text) ->
                when {
                    kind == "user" -> "## User\n\n$text"
                    kind == "assistant" -> "## Assistant\n\n$text"
                    kind == "think" -> "## Thoughts\n\n$text"
                    kind == "activity" -> "## Activity\n\n$text"
                    kind.startsWith("tool_call:") -> "### Tool call: ${kind.substringAfter(':')}\n\n${codeMarkdown(text, "json")}"
                    kind.startsWith("tool_result:") -> "### Tool result: ${kind.substringAfter(':')}\n\n$text"
                    else -> text
                }
            }
            Format.XML -> buildString {
                append("<turn>\n")
                blocks.forEach { (kind, text) ->
                    when {
                        kind == "user" -> append("<message role=\"user\">\n${esc(text)}\n</message>\n")
                        kind == "assistant" -> append("<message role=\"assistant\">\n${esc(text)}\n</message>\n")
                        kind == "think" -> append("<think>\n${esc(text)}\n</think>\n")
                        kind == "activity" -> append("<activity>\n${esc(text)}\n</activity>\n")
                        kind.startsWith("tool_call:") -> append("<tool_call name=\"${esc(kind.substringAfter(':'))}\">\n${esc(text)}\n</tool_call>\n")
                        kind.startsWith("tool_result:") -> append("<tool_result name=\"${esc(kind.substringAfter(':'))}\">\n${esc(text)}\n</tool_result>\n")
                    }
                }
                append("</turn>")
            }
        }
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
    ): String {
        fun redact(text: String) = com.androidharness.app.tools.SecretRedactor.redact(text)
        fun argsSummary(argumentsJson: String): String {
            val args = redact(argumentsJson.ifBlank { "{}" })
            return if (args.length <= MAX_FAIL_ARGS_CHARS) args
            else args.take(MAX_FAIL_ARGS_CHARS) + "\n… [args truncated, ${args.length} chars total]"
        }
        // kind to text, same block shape as turn(): fail_call:<name>,
        // fail_result:<name>, error:<role>.
        val blocks = mutableListOf<Pair<String, String>>()
        val seenCallIds = mutableSetOf<String>()
        messages.forEach { msg ->
            when (msg.role) {
                Role.ASSISTANT -> {
                    if (msg.isError) {
                        val text = msg.text.ifBlank { msg.thinking }
                        if (text.isNotBlank()) blocks += "error:assistant" to redact(text.trim())
                    }
                    msg.toolCalls.forEach { call ->
                        seenCallIds += call.id
                        val result = results[call.id]
                            ?: messages.firstOrNull { it.role == Role.TOOL && it.toolCallId == call.id }
                        if (result != null && isFailedResult(call.name, result)) {
                            blocks += "fail_call:${call.name}" to argsSummary(call.argumentsJson)
                            blocks += "fail_result:${call.name}" to
                                redact(result.text.ifBlank { "(empty)" }.trim())
                        }
                    }
                }
                Role.TOOL -> {
                    // Orphan failed result whose call is not in this turn list.
                    val name = msg.toolName ?: "tool"
                    if ((msg.toolCallId.isNullOrEmpty() || msg.toolCallId !in seenCallIds) &&
                        isFailedResult(name, msg)
                    ) {
                        blocks += "fail_result:$name" to redact(msg.text.ifBlank { "(empty)" }.trim())
                    }
                }
                Role.SYSTEM -> if (msg.isError && msg.text.isNotBlank()) {
                    blocks += "error:system" to redact(msg.text.trim())
                }
                Role.USER -> Unit
            }
        }
        if (blocks.isEmpty()) return ""
        return when (format) {
            Format.PLAIN -> blocks.joinToString("\n\n") { (kind, text) ->
                when {
                    kind.startsWith("fail_call:") -> "Failed tool call: ${kind.substringAfter(':')}\n$text"
                    kind.startsWith("fail_result:") -> "Tool error: ${kind.substringAfter(':')}\n$text"
                    else -> "Error\n$text"
                }
            }
            Format.MARKDOWN -> blocks.joinToString("\n\n") { (kind, text) ->
                when {
                    kind.startsWith("fail_call:") ->
                        "### Failed tool call: ${kind.substringAfter(':')}\n\n${codeMarkdown(text, "json")}"
                    kind.startsWith("fail_result:") -> "### Tool error: ${kind.substringAfter(':')}\n\n$text"
                    else -> "## Error\n\n$text"
                }
            }
            Format.XML -> buildString {
                append("<turn scope=\"only_fails\">\n")
                blocks.forEach { (kind, text) ->
                    when {
                        kind.startsWith("fail_call:") -> append(
                            "<tool_call name=\"${esc(kind.substringAfter(':'))}\" failed=\"true\">\n${esc(text)}\n</tool_call>\n")
                        kind.startsWith("fail_result:") -> append(
                            "<tool_result name=\"${esc(kind.substringAfter(':'))}\" is_error=\"true\">\n${esc(text)}\n</tool_result>\n")
                        else -> append(
                            "<error role=\"${esc(kind.substringAfter(':'))}\">\n${esc(text)}\n</error>\n")
                    }
                }
                append("</turn>")
            }
        }
    }
}
