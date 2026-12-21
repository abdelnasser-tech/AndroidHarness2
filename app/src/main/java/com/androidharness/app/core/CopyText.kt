package com.androidharness.app.core

/** Clean-room copy payload formatting for chat, code, thoughts, and tool activity. */
object CopyText {
    const val MAX_CLIPBOARD_CHARS = 400_000

    fun clipboard(text: String): String = text.take(MAX_CLIPBOARD_CHARS)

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
}
