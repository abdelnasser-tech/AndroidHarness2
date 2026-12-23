package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.tools.ToolSearchTool

/**
 * Keeps rarely used tool schemas out of a request until the model asks for them, without
 * ever changing the attached tool list mid-conversation. The tool list sits before every
 * message in the provider prefix, so appending a loaded schema there discards the cached
 * history after it (device evidence: 82,164 cached tokens fell to 16,244 on the request
 * after a deferred load). Instead the attached list is frozen at the first request:
 *
 * - A feasible catalog (at most [PRELOAD_MAX_TOOLS] deferrable tools and
 *   [PRELOAD_MAX_CHARS] wire chars, roughly 30k tokens) preloads in full plus tool_search.
 *   The schemas bill at the cached rate and no load can ever bust the prefix.
 * - A larger catalog attaches core tools plus tool_search only. Every other tool is named
 *   in the prompt with one line; tool_search returns its full schema in the tool result,
 *   appended at the end of history where it joins the cached prefix without rewriting it,
 *   and the model then calls the loaded tool by name through the full registry. This is
 *   the same append-at-the-end shape provider tool-search features use.
 *
 * What counts as loaded is read from the conversation itself and the split is persisted
 * per session by [ToolSchemaSnapshotStore], so it survives restarts. Tools that appear
 * later never append to the attached list either; they join the deferred index and load
 * through tool_search the same way.
 */
internal object DeferredTools {
    private val CODE_CORE = setOf(
        "list_dir", "read_file", "file_info", "write_file", "edit_file", "multi_edit", "apply_patch",
        "search_files", "grep", "shell", "shell_background", "bg_list", "bg_kill", "env_status", "todo_write", "ask_user", "task",
        "web_search", "web_fetch", "remember", "recall", "visual_guide", "read_tool_output",
        // Conversation recall is core in Code too: the Code prompt tells
        // the model to use search_chats for past conversations, and when
        // it was deferred behind a large catalog the model guessed
        // wrong-tool names and never invoked it (Dec 22, 2026).
        "search_chats", "recent_chats", "read_chat_snippet",
    )
    private val CHAT_CORE = setOf(
        "web_search", "web_fetch", "browser_read", "view_chat_image", "zoom_chat_image", "view_image_ocr",
        "read_tool_output", "read_chat_text", "remember", "recall", "visual_guide", "offer_code_handoff",
        "search_chats", "recent_chats", "read_chat_snippet", "search_agent_knowledge", "ask_user",
    )

    /** Below this count and size, the index and the extra step cost more than the schemas they save. */
    /**
     * Preload ceiling for the deferrable catalog. Below it, attaching every schema from
     * the first request costs only cached-rate tokens and removes every load-time prefix
     * bust; above it (hundreds of MCP tools) the catalog itself would crowd the window,
     * so schemas load through tool_search results instead.
     */
    internal const val PRELOAD_MAX_TOOLS = 96
    internal const val PRELOAD_MAX_CHARS = 120_000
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
     * Loaded names whose full schema is actually in the visible history.
     * Older builds loaded by attaching the schema instead, so their
     * tool_search results name the tool without carrying its schema;
     * those must load again to get the schema into history, and the
     * already-loaded short-circuit must not suppress that.
     */
    fun loadedWithSchema(history: List<ChatMessage>): Set<String> {
        val names = LinkedHashSet<String>()
        for (m in history) {
            if (m.role == Role.TOOL && m.toolName == ToolSearchTool.NAME &&
                m.text.contains("\n  parameters:")) {
                names += ToolSearchTool.loadedNames(m.text)
            }
        }
        return names
    }

    /**
     * [tools] is the full sorted schema list for the round. Core tools keep that order and
     * loaded tools follow in first-use order, so loading one only appends to the list.
     */
    fun split(tools: List<ToolSchema>, history: List<ChatMessage>, chat: Boolean): Split =
        splitLoaded(tools, loaded(history), chat)

    /** [split] with the loaded names already read from the conversation. */
    fun splitLoaded(tools: List<ToolSchema>, loadedNames: List<String>, chat: Boolean, allowPreload: Boolean = true): Split {
        val (core, rest) = tools.partition { isCore(it.name, chat) }
        // tool_search is always attached when deferral is enabled, even
        // when the whole catalog preloads or nothing is deferrable yet:
        // a tool that appears later must load through it, and appending
        // tool_search then would bust the cached history just the same.
        val head = (core + ToolSearchTool.SCHEMA).sortedBy { it.name }
        val preload = allowPreload && rest.size <= PRELOAD_MAX_TOOLS &&
            rest.sumOf { it.wireChars } <= PRELOAD_MAX_CHARS
        if (preload) {
            // Whole catalog attached from the first request, sorted so
            // the order is deterministic. Loaded names change nothing:
            // the list is already complete and frozen.
            return Split((head + rest).sortedBy { it.name }, emptyList())
        }
        // Large catalog: core plus tool_search only, forever. Loaded
        // tools do not append; their schemas already arrived in the
        // tool_search result at the end of history.
        return Split(head, rest, index(rest))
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
        append("These tools are available but their schemas are not attached. Before calling one, load it with ")
        append(ToolSearchTool.NAME).append(" using query \"select:name\" (several names comma separated, or keywords); ")
        append("the result carries its full schema, and you then call it by its exact name. ")
        append("A loaded tool stays callable for the rest of this conversation. When a task clearly needs several, load them in one call.\n")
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
