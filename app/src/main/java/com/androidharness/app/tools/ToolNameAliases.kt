package com.androidharness.app.tools

/**
 * Names models guess for first-party tools, mapped to the exact name.
 * Device evidence (Dec 22, 2026): Ember never invoked chat search in a
 * Code session, repeated wrong-tool calls, and the loop guard then
 * stopped further attempts. A guessed name is a discovery error, not a
 * loop: resolve it when the target is actually available, and otherwise
 * name the exact tool in the error so one corrected call succeeds.
 * Resolution only ever returns a name in [available], so an alias can
 * never widen what a session may run (personalization-off recall,
 * restricted agents, and denied tools stay unavailable).
 */
object ToolNameAliases {
    private val ALIASES: Map<String, String> = mapOf(
        // Conversation recall: the prompt says search_chats, models guess
        // chat_search / history_search / search_history.
        "chat_search" to "search_chats",
        "chats_search" to "search_chats",
        "search_chat" to "search_chats",
        "search_chat_history" to "search_chats",
        "chat_history_search" to "search_chats",
        "history_search" to "search_chats",
        "search_history" to "search_chats",
        "search_conversations" to "search_chats",
        "conversation_search" to "search_chats",
        "find_chat" to "search_chats",
        "find_chats" to "search_chats",
        "lookup_chat" to "search_chats",
        "recall_chats" to "search_chats",
        "recent_chat" to "recent_chats",
        "list_chats" to "recent_chats",
        "list_recent_chats" to "recent_chats",
        "latest_chats" to "recent_chats",
        "read_chat" to "read_chat_snippet",
        "chat_snippet" to "read_chat_snippet",
        "read_conversation_snippet" to "read_chat_snippet",
        // Discovery and self-model guesses.
        "search_tools" to "tool_search",
        "find_tool" to "tool_search",
        "find_tools" to "tool_search",
        "load_tool" to "tool_search",
        "load_tools" to "tool_search",
        "environment_status" to "env_status",
        "capability_status" to "env_status",
        "check_capabilities" to "env_status",
        "capabilities" to "env_status",
        "intent_handler" to "intent_handlers",
        "mime_handlers" to "intent_handlers",
        "view_handlers" to "intent_handlers",
        "query_intent" to "intent_handlers",
    )

    /** Lowercase, separators to underscores, provider namespace stripped. */
    fun normalize(name: String): String = name.trim().lowercase()
        .substringAfterLast('.').substringAfterLast(':')
        .replace(Regex("[\\s\\-]+"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')

    /** The alias target for [name] whether or not it is available here. */
    fun target(name: String): String? = ALIASES[normalize(name)]

    /**
     * Exact available name for a guessed [name], or null. Tries the alias
     * table, then a unique token-stem match (search_chat vs search_chats,
     * read-files vs read_file) against [available].
     */
    fun resolve(name: String, available: Set<String>): String? {
        val normalized = normalize(name)
        if (normalized in available) return normalized
        ALIASES[normalized]?.takeIf { it in available }?.let { return it }
        val stems = stems(normalized)
        if (stems.isEmpty()) return null
        val matches = available.filter { stems(it) == stems }
        return matches.singleOrNull()
    }

    /** Closest available names for an unknown-tool error, best first. */
    fun suggestions(name: String, available: Set<String>, limit: Int = 3): List<String> {
        val normalized = normalize(name)
        resolve(normalized, available)?.let { return listOf(it) }
        val tokens = stems(normalized).toSet()
        return available
            .map { candidate ->
                val candidateTokens = stems(candidate).toSet()
                val overlap = tokens.count { it in candidateTokens }
                candidate to (overlap * 10 - editDistance(normalized, candidate))
            }
            .filter { it.second > -4 }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
            .take(limit)
            .map { it.first }
    }

    /**
     * Model-facing unknown-tool error: names the exact tool to call
     * instead of a bare refusal the model can only guess past.
     */
    fun unknownMessage(name: String, available: Set<String>, loadableDeferred: Set<String> = emptySet()): String {
        val target = target(name)
        if (target != null && target !in available && target !in loadableDeferred) {
            return "Unknown tool: $name. That is $target, which is not available in this " +
                "session (mode, personalization/history settings, or agent restrictions). " +
                "Do not retry it under another name; check env_status or tell the user."
        }
        val pkg = normalize(name)
        val inPackage = (available + loadableDeferred).filter { it.startsWith(pkg + "_") }.sorted()
        if (inPackage.isNotEmpty() && pkg !in available) {
            return "Unknown tool: $name. That is a package/group name, not a tool. " +
                "Call one exact tool instead: ${inPackage.take(5).joinToString(", ")}."
        }
        val near = suggestions(name, available + loadableDeferred)
        if (near.isEmpty()) {
            return "Unknown tool: $name. Use a tool from the attached list or the deferred " +
                "index, loading deferred tools with tool_search first."
        }
        return "Unknown tool: $name. Did you mean ${near.joinToString(", ")}? " +
            if (near.first() in loadableDeferred && near.first() !in available)
                "Load it first with tool_search query \"select:${near.first()}\", then call ${near.first()} by that exact name."
            else "Call ${near.first()} by that exact name."
    }

    private fun stems(name: String): List<String> =
        normalize(name).split('_').filter { it.isNotEmpty() }.map { token ->
            when {
                token.length > 3 && token.endsWith("ies") -> token.dropLast(3) + "y"
                token.length > 2 && token.endsWith("s") && !token.endsWith("ss") -> token.dropLast(1)
                else -> token
            }
        }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                current[j] = minOf(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1),
                )
            }
            previous = current
        }
        return previous[b.length]
    }
}
