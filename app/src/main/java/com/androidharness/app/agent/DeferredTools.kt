package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.tools.ToolSearchTool

/**
 * Keeps rarely used tool schemas out of a request until the model asks for them. Core
 * tools always go out in full; every other tool is named in the prompt with one line and
 * gets its schema attached once tool_search loads it or the model calls it. What counts
 * as loaded is read from the conversation itself and the resulting split is persisted
 * per session by [ToolSchemaSnapshotStore], so it survives restarts and only grows,
 * which keeps the attached tool list a stable prefix for provider prompt caches.
 */
internal object DeferredTools {
    private val CODE_CORE = setOf(
        "list_dir", "read_file", "file_info", "write_file", "edit_file", "multi_edit", "apply_patch",
        "search_files", "grep", "shell", "shell_background", "env_status", "todo_write", "ask_user", "task",
        "web_search", "web_fetch", "remember", "recall", "visual_guide", "read_tool_output",
    )
    private val CHAT_CORE = setOf(
        "web_search", "web_fetch", "browser_read", "view_chat_image", "zoom_chat_image", "view_image_ocr",
        "read_tool_output", "read_chat_text", "remember", "recall", "visual_guide", "offer_code_handoff",
        "search_chats", "recent_chats", "read_chat_snippet", "search_agent_knowledge",
    )

    /** Below this count and size, the index and the extra step cost more than the schemas they save. */
    internal const val MIN_DEFERRED = 3
    /** Two huge MCP schemas can outweigh three small ones; defer by bytes too, about 1,500 tokens. */
    internal const val MIN_DEFERRED_CHARS = 6_000
    private const val SUMMARY_CHARS = 72

    /** [index] is byte-stable across loads: it lists every deferrable tool, loaded or not. */
    class Split(val attached: List<ToolSchema>, val deferred: List<ToolSchema>, val index: String = "")

    fun isCore(name: String, chat: Boolean): Boolean =
        name == ToolSearchTool.NAME || name.startsWith("skill") || name in (if (chat) CHAT_CORE else CODE_CORE)

    /** Tools this conversation has called or loaded, in the order they first appeared. */
    fun loaded(history: List<ChatMessage>): List<String> {
        val names = LinkedHashSet<String>()
        for (m in history) {
            m.toolCalls.forEach { names += it.name }
            if (m.role == Role.TOOL && m.toolName == ToolSearchTool.NAME) names += ToolSearchTool.loadedNames(m.text)
        }
        return names.toList()
    }

    /**
     * Tools a tool_search result explicitly loaded, in first-load order.
     * Unlike [loaded], a direct call is not proof the schema was ever
     * attached, so only these names earn a permanent stub when the tool
     * later becomes unavailable and no snapshot schema survives.
     */
    fun loadedFromSearch(history: List<ChatMessage>): List<String> {
        val names = LinkedHashSet<String>()
        for (m in history) {
            if (m.role == Role.TOOL && m.toolName == ToolSearchTool.NAME) {
                names += ToolSearchTool.loadedNames(m.text)
            }
        }
        return names.toList()
    }

    /**
     * [tools] is the full sorted schema list for the round. Core tools keep that order and
     * loaded tools follow in first-use order, so loading one only appends to the list.
     */
    fun split(tools: List<ToolSchema>, history: List<ChatMessage>, chat: Boolean): Split =
        splitLoaded(tools, loaded(history), chat)

    /** [split] with the loaded names already read from the conversation. */
    fun splitLoaded(tools: List<ToolSchema>, loadedNames: List<String>, chat: Boolean): Split {
        val (core, rest) = tools.partition { isCore(it.name, chat) }
        val loaded = loadedNames
        // Hysteresis: once this conversation has loaded a deferred tool, deferral stays on even
        // if the deferrable set later shrinks below MIN_DEFERRED (MCP server gone, mode change).
        // Flipping back to the all-attached scheme would reorder the whole tool list and break
        // the prompt cache prefix. Decided on what could be deferred, not on what is left.
        // Trigger on count or wire size (6000 chars), decided on what could
        // be deferred so loading tools never reorders the list.
        val active = rest.size >= MIN_DEFERRED || rest.sumOf { it.wireChars } >= MIN_DEFERRED_CHARS ||
            rest.any { it.name in loaded }
        if (!active) return Split(tools, emptyList())
        val (now, deferred) = rest.partition { it.name in loaded }
        val order = loaded.withIndex().associate { it.value to it.index }
        // tool_search stays attached even after the last deferred tool loads; removing it
        // would delete a schema from the middle of the head and break the cached prefix.
        val head = (core + ToolSearchTool.SCHEMA).sortedBy { it.name }
        return Split(head + now.sortedBy { order[it.name] ?: Int.MAX_VALUE }, deferred, index(rest))
    }

    /** The prompt section that tells the model which tools exist without their schemas. */
    fun index(deferred: List<ToolSchema>): String =
        // Sorted defensively: index order must not depend on MCP connect
        // completion order, or the prompt prefix shifts between turns.
        indexOrdered(deferred.sortedBy { it.name })

    /**
     * [index] in the caller's order. The persisted snapshot passes its
     * first-seen order, so a newly discovered deferred tool appends one
     * line at the end instead of inserting alphabetically.
     */
    fun indexOrdered(deferred: List<ToolSchema>): String = if (deferred.isEmpty()) "" else buildString {
        append("\n## Deferred tools\n")
        append("These tools are available; a schema attaches once loaded and stays attached. Before calling one that is not attached yet, load it with ")
        append(ToolSearchTool.NAME).append(" using query \"select:name\" (several names comma separated, or keywords). ")
        append("A loaded tool stays attached for the rest of this conversation. When a task clearly needs several, load them in one call.\n")
        deferred.forEach { append("- ").append(it.name).append(": ").append(summary(it.description)).append('\n') }
    }

    /** First sentence of a description, cut at a word boundary. */
    fun summary(description: String): String {
        val text = description.replace(Regex("\\s+"), " ").trim()
        val sentence = Regex("^(.+?[.!?])(\\s|$)").find(text)?.groupValues?.get(1) ?: text
        if (sentence.length <= SUMMARY_CHARS) return sentence
        val cut = sentence.take(SUMMARY_CHARS).substringBeforeLast(' ').trimEnd(',', ';', ':')
        return "$cut…"
    }
}
