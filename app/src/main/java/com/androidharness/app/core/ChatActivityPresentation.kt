package com.androidharness.app.core

import com.androidharness.app.tools.PageImageText
import com.androidharness.app.tools.WebSearchText
import com.androidharness.app.tools.ReadableWebPage
import com.androidharness.app.tools.canonicalResultUrl
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Derived only from this turn's parent assistant calls and their matching results. */
internal object ChatActivityPresentation {
    data class Source(val title: String, val url: String, val host: String, val read: Boolean)
    data class Step(val name: String, val finished: Boolean, val failed: Boolean)
    data class ResearchProgress(
        val sourcesUsed: Int,
        val sourcesMax: Int,
        val pagesRead: Int,
        val readsRequired: Int,
    )

    fun calls(messages: List<ChatMessage>): List<ToolCallData> = messages
        .filter { it.role == Role.ASSISTANT && it.toolCallId == null }
        .flatMap { it.toolCalls }.distinctBy { it.id }

    fun steps(messages: List<ChatMessage>): List<Step> {
        val results = messages.filter { it.role == Role.TOOL }.associateBy { it.toolCallId }
        return calls(messages).filter { it.name != "offer_code_handoff" }.map {
            Step(it.name, results[it.id] != null, results[it.id]?.isError == true)
        }
    }

    /** True only when a remember call in this turn received a successful result. */
    fun savedMemory(messages: List<ChatMessage>): Boolean {
        val rememberIds = calls(messages).filter { it.name == "remember" }.map { it.id }.toSet()
        if (rememberIds.isEmpty()) return false
        return messages.any { it.role == Role.TOOL && it.toolCallId in rememberIds && !it.isError }
    }

    fun memoryAction(messages: List<ChatMessage>): String {
        val ids = calls(messages).filter { it.name == "remember" }.map { it.id }.toSet()
        val actions = messages.filter { it.role == Role.TOOL && !it.isError && it.toolCallId in ids }
            .map { Regex("\\[memory_action:(saved|updated|unchanged)]").find(it.text)?.groupValues?.get(1) ?: "saved" }
        return when { "updated" in actions -> "updated"; "saved" in actions -> "saved"; else -> "unchanged" }
    }

    fun savedMemoryIds(messages: List<ChatMessage>): Set<String> {
        val ids = calls(messages).filter { it.name == "remember" }.map { it.id }.toSet()
        return messages.filter { it.role == Role.TOOL && !it.isError && it.toolCallId in ids }
            .mapNotNull { Regex("\\[memory_id:([a-zA-Z0-9-]+)]").find(it.text)?.groupValues?.get(1) }.toSet()
    }

    fun activeCall(messages: List<ChatMessage>, running: List<ToolCallData>): ToolCallData? {
        val finished = messages.filter { it.role == Role.TOOL }.mapNotNull { it.toolCallId }.toSet()
        return running.lastOrNull { it.id !in finished } ?: calls(messages).lastOrNull { it.id !in finished }
    }

    /** Below this, a no-summary segment is activity only, never a Thoughts card. */
    const val TINY_OPAQUE_TOKEN_LIMIT = 50

    sealed interface Entry {
        val key: String
        data class Thought(
            override val key: String,
            val text: String,
            val milliseconds: Long,
            val reasoningTokens: Int? = null,
            /** Provider wire format ("responses", "chat_completions", ...), for opaque wording. */
            val format: String? = null,
            /** Local labels derived from this segment's real tool calls. Never provider thoughts. */
            val activityLabels: List<String> = emptyList(),
            /** Local fallback from visible text or tool intent when no summary returned. Activity, not thoughts. */
            val fallbackText: String = "",
        ) : Entry {
            /** Reasoning happened but no readable text came back (opaque/private CoT). */
            val opaque: Boolean get() = text.isBlank()
            val tinyOpaque: Boolean get() = opaque && (reasoningTokens ?: 0) < TINY_OPAQUE_TOKEN_LIMIT
        }
        data class Commentary(override val key: String, val text: String) : Entry
        data class Tool(override val key: String, val call: ToolCallData, val result: ChatMessage?) : Entry
    }

    /** Preserve model request boundaries: thought, commentary, calls, then the next request. */
    fun timeline(messages: List<ChatMessage>, running: List<ToolCallData> = emptyList(), streamingThinking: String = "", streamId: String = "live", streamingCommentary: String = "", includeTools: Boolean = true): List<Entry> {
        val results = messages.filter { it.role == Role.TOOL }.associateBy { it.toolCallId }
        val parents = messages.withIndex().filter { it.value.role == Role.ASSISTANT && it.value.toolCallId == null }
        val answerIndex = parents.lastOrNull()?.takeIf { it.value.toolCalls.isEmpty() }?.index
        val seenCalls = hashSetOf<String>()
        return buildList {
            for ((index, message) in parents) {
                val key = message.id ?: "message-$index"
                val thoughtText = ReasoningTextChunks.normalizeSummary(message.thinking)
                val tokens = message.generation.reasoningTokens
                val segmentCalls = message.toolCalls.filter { it.name != "offer_code_handoff" }
                if (thoughtText.isNotBlank() || message.thinkingMs > 0 || (tokens ?: 0) > 0) {
                    val labels = if (thoughtText.isBlank()) activityLabels(segmentCalls, results) else emptyList()
                    val tinyOpaque = thoughtText.isBlank() && (tokens ?: 0) < TINY_OPAQUE_TOKEN_LIMIT
                    // Tiny no-summary reasoning with no following activity is
                    // suppressed entirely. Its tokens still count in work
                    // summary metrics. With activity, it renders as Activity.
                    if (!tinyOpaque || labels.isNotEmpty())
                        add(Entry.Thought("$key-thinking", thoughtText, message.thinkingMs, tokens, message.generation.state?.format, labels,
                            fallbackText = if (thoughtText.isBlank()) activityFallback(
                                if (index == answerIndex) "" else message.text, labels) else ""))
                }
                if (message.text.isNotBlank() && index != answerIndex) add(Entry.Commentary("$key-commentary", message.text))
                if (includeTools) segmentCalls.forEach { call ->
                    if (seenCalls.add(call.id)) add(Entry.Tool("tool-${call.id}", call, results[call.id]))
                } else segmentCalls.forEach { seenCalls.add(it.id) }
            }
            if (streamingThinking.isNotBlank()) add(Entry.Thought("$streamId-thinking", ReasoningTextChunks.normalizeSummary(streamingThinking), 0))
            if (streamingCommentary.isNotBlank()) add(Entry.Commentary("$streamId-commentary", streamingCommentary))
            if (includeTools) running.filter { it.name != "offer_code_handoff" && seenCalls.add(it.id) }.forEach {
                add(Entry.Tool("tool-${it.id}", it, results[it.id]))
            }
        }
    }

    /**
     * Honest local activity labels for a segment whose provider returned no
     * reasoning summary. Derived only from the segment's actual tool calls
     * and matching results. This is activity, never fabricated thoughts.
     */
    fun activityLabels(calls: List<ToolCallData>, results: Map<*, ChatMessage?> = emptyMap<String, ChatMessage?>()): List<String> {
        fun arg(call: ToolCallData, vararg names: String): String? {
            val obj = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ?: return null
            return names.firstNotNullOfOrNull { name ->
                (obj[name] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.takeIf { it.isNotBlank() }
            }
        }
        fun leaf(value: String): String = value.trimEnd('/').substringAfterLast('/').ifBlank { value }
        fun short(value: String, max: Int = 72): String =
            value.replace(Regex("\\s+"), " ").trim().let { if (it.length > max) it.take(max - 1) + "…" else it }
        return calls.filter { it.name != "offer_code_handoff" }.distinctBy { it.id }.take(8).map { call ->
            val failed = results[call.id]?.isError == true
            val label = when (call.name) {
                "read_file" -> "Read " + leaf(arg(call, "path") ?: "file")
                "write_file" -> "Created " + leaf(arg(call, "path") ?: "file")
                "edit_file", "multi_edit" -> "Edited " + leaf(arg(call, "path") ?: "file")
                "apply_patch" -> "Applied patch"
                "list_dir" -> "Listed " + short(arg(call, "path") ?: ".")
                "grep", "search_files" -> "Searched for " + short(arg(call, "pattern", "query") ?: "pattern")
                "shell", "device_owner_shell" -> "Ran " + short(arg(call, "command")?.lineSequence()?.firstOrNull() ?: "command")
                "shell_background" -> "Started " + short(arg(call, "command")?.lineSequence()?.firstOrNull() ?: "background task")
                "web_search" -> "Searched web for " + short(arg(call, "query") ?: "")
                "web_fetch", "browser_read" -> "Read " + short(arg(call, "url") ?: "page")
                "skill_view" -> "Loaded skill " + short(arg(call, "name") ?: "")
                "skills_list" -> "Listed skills"
                "memory_search", "recall" -> "Searched memory"
                "remember", "memory_write" -> "Saved memory"
                "git_status" -> "Checked git status"
                "git_diff" -> "Read git diff"
                "git_log", "git_show" -> "Read git history"
                "todo_write" -> todoLabel(call)
                else -> call.name.replace('_', ' ').replaceFirstChar { it.uppercase() }
            }.trim()
            if (failed) "$label (failed)" else label
        }.filter { it.isNotBlank() }
    }

    private fun todoLabel(call: ToolCallData): String {
        val todos = runCatching {
            Json.parseToJsonElement(call.argumentsJson).jsonObject["todos"]
                as? kotlinx.serialization.json.JsonArray
        }.getOrNull() ?: return "Updated task list"
        val items = todos.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        fun field(item: kotlinx.serialization.json.JsonObject, name: String) =
            (item[name] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
        val active = items.firstOrNull { field(it, "status") == "in_progress" }
            ?: items.firstOrNull { field(it, "status") == "pending" }
        val text = active?.let { field(it, "text") }?.takeIf { it.isNotBlank() }
        return if (text == null) "Updated task list"
        else "Updating task list: " + text.replace(Regex("\\s+"), " ").let {
            if (it.length > 72) it.take(71) + "…" else it }
    }

    /**
     * Useful local Activity line when the provider returned reasoning
     * tokens but no summary text for this segment. Derived only from the
     * segment's visible assistant text, else its real tool intent.
     * Never presented as provider thoughts.
     */
    fun activityFallback(visibleText: String, labels: List<String>): String {
        val visible = visibleText.replace(Regex("(?m)^#{1,6}\\s+"), "")
            .replace("**", "").replace("`", "")
            .replace(Regex("\\s+"), " ").trim()
        if (visible.isNotBlank()) {
            val sentence = Regex("^.*?[.!?](?=\\s|$)").find(visible)?.value ?: visible
            return if (sentence.length > 180) sentence.take(179).trimEnd() + "…" else sentence
        }
        if (labels.isEmpty()) return ""
        val joined = labels.take(3).joinToString(", ") { it.replaceFirstChar { c -> c.lowercase() } }
        val line = joined.replaceFirstChar { it.uppercase() }
        return if (line.endsWith(".")) line else "$line."
    }

    fun sources(messages: List<ChatMessage>, limit: Int = 100): List<Source> {
        val results = messages.filter { it.role == Role.TOOL && !it.isError }.associateBy { it.toolCallId }
        val sources = linkedMapOf<String, Source>()
        fun add(title: String, rawUrl: String, read: Boolean) {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return
            if (uri.scheme?.lowercase() !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return
            val url = uri.toASCIIString()
            val key = canonicalResultUrl(url)
            val existing = sources[key]
            if (existing != null) sources[key] = existing.copy(read = existing.read || read)
            else if (sources.size < limit) sources[key] = Source(title.trim().ifBlank { uri.host }.take(240), url, uri.host.removePrefix("www."), read)
        }
        for (call in calls(messages)) {
            val result = results[call.id] ?: continue
            when (call.name) {
                "web_search" -> {
                    WebSearchText.parse(result.text.lineSequence().take(400).joinToString("\n"))
                        .forEach { add(it.title, it.url, false) }
                    com.androidharness.app.tools.SearchPassages.readSources(result.text).forEach { add(it.title, it.url, true) }
                }
                "web_fetch", "browser_read" -> if (result.generation.research?.pageRead ?: ReadableWebPage.legacyRead(result.text)) {
                    val url = result.generation.research?.pageUrl ?: runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject["url"]?.jsonPrimitive?.content }.getOrNull()
                    if (url != null) add("", url, true)
                }
            }
        }
        return sources.values.toList()
    }

    /** Direct image URL to the page it was found on, for captions and source actions. */
    fun imageSources(messages: List<ChatMessage>): Map<String, String> {
        val results = messages.filter { it.role == Role.TOOL && !it.isError }.associateBy { it.toolCallId }
        val out = linkedMapOf<String, String>()
        for (call in calls(messages)) {
            if (call.name != "web_fetch" && call.name != "browser_read" && call.name != "web_search") continue
            val text = results[call.id]?.text ?: continue
            for (image in PageImageText.parse(text)) out.putIfAbsent(image.imageUrl, image.pageUrl)
        }
        return out
    }

    /** All matching tool receipts contribute; a later fetch never waits for another search. */
    fun researchProgress(messages: List<ChatMessage>): ResearchProgress? {
        val results = messages.filter { it.role == Role.TOOL && !it.isError }.associateBy { it.toolCallId }
        val pattern = Regex(
            "\\[sources this turn: (\\d+)/(\\d+), \\d+ remaining" +
                "(?:; pages read: (\\d+)/(\\d+) required)?",
        )
        var latest: ResearchProgress? = null
        var readCount = 0
        val readPages = hashSetOf<String>()
        for (call in calls(messages)) {
            val result = results[call.id] ?: continue
            val receipt = result.generation.research
            if (call.name in setOf("web_search", "web_fetch", "browser_read") && receipt != null) {
                readCount = maxOf(readCount, receipt.pagesRead ?: 0)
                if (receipt.pageRead) receipt.pageUrl?.let { readPages += canonicalResultUrl(it) }
                if (receipt.sourcesMax != null && receipt.sourcesMax > 0 && receipt.sourcesUsed != null) latest = ResearchProgress(
                    maxOf(latest?.sourcesUsed ?: 0, receipt.sourcesUsed), receipt.sourcesMax,
                    readCount, receipt.readsRequired ?: latest?.readsRequired ?: 0)
                continue
            }
            if (call.name == "web_fetch" || call.name == "browser_read") {
                if (ReadableWebPage.legacyRead(result.text)) runCatching {
                    Json.parseToJsonElement(call.argumentsJson).jsonObject["url"]?.jsonPrimitive?.content
                }.getOrNull()?.let { readPages += canonicalResultUrl(it) }
                continue
            }
            if (call.name != "web_search") continue
            val text = result.text
            val match = pattern.findAll(text).lastOrNull() ?: continue
            val values = match.groupValues
            latest = ResearchProgress(
                sourcesUsed = maxOf(latest?.sourcesUsed ?: 0, values[1].toIntOrNull() ?: continue),
                sourcesMax = values[2].toIntOrNull() ?: continue,
                pagesRead = values[3].toIntOrNull() ?: 0,
                readsRequired = values[4].toIntOrNull() ?: 0,
            )
            readCount = maxOf(readCount, latest.pagesRead)
        }
        return latest?.copy(pagesRead = maxOf(readCount, readPages.size))
    }
}
