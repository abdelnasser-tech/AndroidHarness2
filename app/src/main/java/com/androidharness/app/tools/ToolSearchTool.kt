package com.androidharness.app.tools

import com.androidharness.app.llm.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Loads deferred tools for the rest of a conversation. The result carries each loaded
 * tool's full schema at the end of history, where it joins the cached prefix without
 * rewriting it; the attached tool list never changes, because appending a schema there
 * sits before every message and discards the cached history. The engine reads the loaded
 * line back from history and gates execution: a deferred tool runs only after a load, and
 * then by its exact name through the full registry, with the usual approvals.
 * [alreadyLoaded] names whose schema is already in the visible history get a short
 * confirmation instead of a second copy; after compaction drops the schema, the name
 * leaves that set and a fresh load returns the schema again.
 */
class ToolSearchTool(
    private val deferred: List<ToolSchema>,
    private val alreadyLoaded: Set<String> = emptySet(),
) : Tool {
    override val name = NAME
    override val description = DESCRIPTION
    override val parametersSchema = PARAMETERS
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val query = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (query.isEmpty()) throw ToolFailure("tool_search needs a query: \"select:name\" or keywords.")
        val limit = (args["max_results"]?.jsonPrimitive?.intOrNull ?: DEFAULT_RESULTS).coerceIn(1, MAX_RESULTS)
        val matches = if (query.startsWith("select:", ignoreCase = true)) {
            val wanted = query.substringAfter(':').split(',').map { it.trim() }.filter { it.isNotEmpty() }
            // Guessed names resolve to the exact deferred tool when one
            // exists (chat_search -> search_chats); an alias whose target
            // is not deferred is already attached or unavailable, and the
            // error says which exact name to call instead of guessing.
            val deferredNames = deferred.mapTo(HashSet()) { it.name }
            val resolved = wanted.map { ToolNameAliases.resolve(it, deferredNames) ?: it }
            val missing = resolved.filter { w -> deferred.none { it.name == w } }
            if (missing.isNotEmpty() && missing.size == wanted.size) {
                val aliasTarget = wanted.firstNotNullOfOrNull { ToolNameAliases.target(it) }
                throw ToolFailure(when {
                    aliasTarget != null ->
                        "Not a deferred tool: ${wanted.joinToString()}. That is $aliasTarget, " +
                            "which is already attached or unavailable in this session; " +
                            "call $aliasTarget by that exact name if it is in your tool list."
                    else -> {
                        val near = ToolNameAliases.suggestions(wanted.first(), deferredNames)
                        "Not a deferred tool: ${missing.joinToString()}." +
                            if (near.isEmpty()) " Use a name from the Deferred tools list."
                            else " Did you mean ${near.joinToString(", ")}? " +
                                "Load it with query \"select:${near.first()}\"."
                    }
                })
            }
            deferred.filter { it.name in resolved }.also { found ->
                val notLoaded = resolved.filter { w -> found.none { it.name == w } }
                if (notLoaded.isNotEmpty()) return ToolResult(false,
                    "Loaded tools: " + found.joinToString { it.name } +
                    ". Not loaded (not deferred): " + notLoaded.joinToString() +
                    ". Call only loaded tools.\n" +
                    found.joinToString("\n") { "- " + it.name + ": " + it.description + "\n  parameters: " + it.parametersJson })
            }
        } else search(query).take(limit)
        if (matches.isEmpty()) throw ToolFailure( "No deferred tool matches \"$query\". Deferred tools: ${deferred.joinToString { it.name }}.")
        return ToolResult(true, buildString {
            append(LOADED_PREFIX).append(matches.joinToString(", ") { it.name }).append('\n')
            append("Call each loaded tool by its exact name from your next step, using the schema below. ")
            append("Loaded tools stay callable for the rest of this conversation; their schemas are ")
            append("intentionally not added to the attached tool list.\n")
            matches.forEach { schema ->
                if (schema.name in alreadyLoaded) {
                    append("- ").append(schema.name)
                        .append(": already loaded earlier in this conversation; use the schema from that result.\n")
                } else {
                    append("- ").append(schema.name).append(": ").append(schema.description).append('\n')
                    append("  parameters: ").append(schema.parametersJson.toString()).append('\n')
                }
            }
        }.trimEnd())
    }

    /**
     * Name matches rank above description matches. Terms expand through
     * synonyms and stemming, and at least half must match: requiring
     * every term made "chat history" miss search_chats entirely (its
     * description had no "history"), and the model then guessed tool
     * names instead of loading the right one.
     */
    private fun search(query: String): List<ToolSchema> {
        val terms = query.lowercase().split(Regex("[\\s,_\\-]+")).filter { it.length > 1 }
        if (terms.isEmpty()) return emptyList()
        // A query that is itself a guessed tool name loads its target.
        ToolNameAliases.resolve(query, deferred.mapTo(HashSet()) { it.name })
            ?.let { exact -> return deferred.filter { it.name == exact } }
        val needed = (terms.size + 1) / 2
        return deferred.mapNotNull { schema ->
            val nameTokens = schema.name.lowercase().split('_').map(::stem).toSet()
            val text = schema.description.lowercase()
            var matched = 0
            var score = 0
            for (term in terms) {
                val variants = (SYNONYMS[term].orEmpty() + term).map(::stem).toSet()
                val inName = variants.any { it in nameTokens }
                val inText = variants.any { it in text }
                if (inName || inText) matched++
                score += (if (inName) 3 else 0) + (if (inText) 1 else 0)
                // Exact term beats a synonym-only match, so "chat
                // history" ranks search_chats above recent_chats.
                if (stem(term) in nameTokens) score += 2
                if (stem(term) in text) score += 1
            }
            if (matched < needed || score == 0) null else schema to score
        }.sortedWith(compareByDescending<Pair<ToolSchema, Int>> { it.second }.thenBy { it.first.name })
            .map { it.first }
    }

    private fun stem(token: String): String = when {
        token.length > 3 && token.endsWith("ies") -> token.dropLast(3) + "y"
        token.length > 2 && token.endsWith("s") && !token.endsWith("ss") -> token.dropLast(1)
        else -> token
    }

    companion object {
        const val NAME = "tool_search"
        private const val LOADED_PREFIX = "Loaded tools: "
        /** Query words models use for capabilities whose tool names differ. */
        private val SYNONYMS: Map<String, List<String>> = mapOf(
            "history" to listOf("chat", "conversation", "earlier", "previous"),
            "conversation" to listOf("chat"),
            "conversations" to listOf("chat"),
            "past" to listOf("earlier", "previous", "chat"),
            "previous" to listOf("earlier", "chat"),
            "recall" to listOf("search", "chat", "memory"),
            "find" to listOf("search"),
            "lookup" to listOf("search"),
            "messages" to listOf("chat", "message"),
            "capabilities" to listOf("env", "status"),
            "capability" to listOf("env", "status"),
        )
        private const val DEFAULT_RESULTS = 5
        private const val MAX_RESULTS = 10
        private const val DESCRIPTION = "Load deferred tools so you can call them. The system prompt lists deferred tools by name; their " +
            "schemas are not attached. Use query \"select:name\" (comma separated for several) when you know the " +
            "names, or keywords to find tools by what they do. The result carries each loaded tool's full schema; " +
            "call it by its exact name from your next step. Loaded tools stay callable for the rest of the conversation."
        private val PARAMETERS = Schema.obj(
            mapOf(
                "query" to Schema.string("\"select:name1,name2\" to load exact tools, or keywords describing what you need."),
                "max_results" to Schema.integer("Keyword search only: most tools to load (default 5, at most 10)."),
            ),
            required = listOf("query"),
        )
        val SCHEMA = ToolSchema(NAME, DESCRIPTION, PARAMETERS)

        /** The tool names a tool_search result loaded, read back from the conversation. */
        fun loadedNames(result: String): List<String> = result.lineSequence()
            .firstOrNull { it.startsWith(LOADED_PREFIX) }
            ?.removePrefix(LOADED_PREFIX)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty()
    }
}
