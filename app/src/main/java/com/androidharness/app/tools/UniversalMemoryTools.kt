package com.androidharness.app.tools

import com.androidharness.app.data.MemoryCategory
import com.androidharness.app.data.MemoryRepository
import com.androidharness.app.data.MemorySection
import com.androidharness.app.data.MemoryScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Saves durable facts to the universal memory shared by Chat and Code. The
 * workspace memory_write tool stays separate for project notes on disk.
 */
class RememberTool(private val memory: MemoryRepository) : Tool {
    override val name = "remember"
    override val description =
        "Save a durable fact in the global memory shared by Chat, Code and every workspace. " +
        "Re-saving the same or a near-duplicate fact updates the existing memory in place (same memory_id) instead of duplicating it. " +
        "To correct a saved fact whose wording changed a lot, pass its memory_id and exact previous_text. " +
        "For a consolidated memory, first retrieve its full text with recall(memory_id) and preserve the other facts when editing. " +
            "Use it for stable user preferences, ongoing work, decisions, and reusable project facts. " +
            "Keep each entry short and standalone. Do not save secrets, credentials, transient details, " +
            "or long code. Use recall first when you may be repeating or correcting an existing memory. " +
            "Memories live in folders: the built-in profile, preference, project, decision and fact folders, or a folder you name. " +
            "Name a new folder only when a topic keeps coming up (for example \"Lease 2027\"); it is created and the user can rename or delete it. " +
            "Add keywords when a fact matters only around certain words, so it is supplied whenever they come up. " +
            "Set trigger_only as well when the fact is useless otherwise, such as background lore, so it stays out of the prompt until a keyword comes up."
    override val parametersSchema = Schema.obj(
        mapOf(
            "memory_id" to Schema.string("Existing memory ID to update. Omit only for a new fact."),
            "previous_text" to Schema.string("Required when updating: exact text most recently supplied or recalled for this ID."),
            "allow_similar" to Schema.boolean("Set true only when this is a distinct fact from a similar saved memory; otherwise a near-duplicate re-save updates that memory in place."),
            "text" to Schema.string("The fact to remember, written as a short standalone statement."),
            "category" to Schema.string(
                "One of profile, preference, project, decision, or fact (default fact). Ignored when folder is set.",
            ),
            "folder" to Schema.string(
                "Optional folder name. A built-in name (profile, preference, project, decision, fact) sets the category; " +
                    "any other name puts the memory in that folder, creating it if needed. Up to 40 characters, no commas.",
            ),
            "keywords" to Schema.string(
                "Optional comma-separated trigger words or short phrases (at most 12). When one appears in the recent messages, " +
                    "this memory is supplied ahead of others. When updating, the list replaces the old one; pass an empty string to clear it.",
            ),
            "trigger_only" to Schema.boolean(
                "When true, the memory is supplied only when one of its keywords appears in the recent messages. Needs keywords. " +
                    "recall still finds it. Omit when updating to keep the current setting.",
            ),
        ),
        required = listOf("text"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        if (!memory.isEnabled(ctx.sessionId)) throw ToolFailure("Memory is off for this section in Settings > Memory.")
        val text = args["text"]?.jsonPrimitive?.content
            ?: throw ToolFailure("Missing required argument: text")
        val folder = args["folder"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val category = (folder?.let { com.androidharness.app.data.MemoryFolders.builtIn(it) })
            ?: args["category"]?.jsonPrimitive?.content?.let { MemoryCategory.fromStored(it) }
        // Legacy scope arguments are ignored: memories always land global.
        val requested = MemoryScope.GLOBAL
        val result = try {
            memory.rememberResult(text, category, requested, ctx.sessionId,
                memoryId = args["memory_id"]?.jsonPrimitive?.content,
                previousText = args["previous_text"]?.jsonPrimitive?.content,
                allowSimilar = args["allow_similar"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true,
                folder = folder,
                keywords = args["keywords"]?.jsonPrimitive?.content,
                triggerOnly = args["trigger_only"]?.jsonPrimitive?.content?.toBooleanStrictOrNull())
        } catch (e: IllegalArgumentException) { throw ToolFailure(e.message ?: "Could not save memory.") }
          catch (e: IllegalStateException) { throw ToolFailure(e.message ?: "Could not save memory.") }
        val action = result.action.name.lowercase()
        return ToolResult(true, when {
            result.deduped && result.action == MemoryRepository.Action.UPDATED ->
                "Updated the existing similar memory in place; no duplicate was created."
            result.action == MemoryRepository.Action.SAVED -> "Memory saved."
            result.action == MemoryRepository.Action.UPDATED -> "Memory updated."
            else -> "Already saved; no duplicate was created."
        } + (result.createdFolder?.let { "\nCreated folder \"$it\". Tell the user, since it shows in Settings > Memory." } ?: "") +
            "\n[memory_id:${result.memory.id}]\n[folder:${com.androidharness.app.data.MemoryFolders.label(result.memory)}]" +
            (if (result.memory.keywords.isNotBlank()) "\n[keywords:${result.memory.keywords}]" else "") +
            (if (result.memory.triggerOnly) "\n[trigger_only:true]" else "") +
            "\n[memory_action:$action]")

    }
}

/** Searches the same universal memory from either section. */
class RecallTool(private val memory: MemoryRepository) : Tool {
    override val name = "recall"
    override val description =
        "Search the user's global saved memories (written with remember), shared by Chat, Code and every workspace. " +
        "A query also searches this workspace's project notes (.harness/memory.md and .harness/memory/*.md), so one call covers both. " +
        "Pass folder to list or search one folder. " +
        "Use it when the user refers to " +
            "something from an earlier conversation or when stored preferences or project facts would help. " +
            "With no query, returns the most recently saved memories."
    override val parametersSchema = Schema.obj(
        mapOf("memory_id" to Schema.string("Read the complete memory by ID before updating, especially an organized digest."),
            "query" to Schema.string("Optional words to find in saved memories."),
            "folder" to Schema.string("Optional folder to search, such as preference or a folder the user created.")),
    )
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        if (!memory.isEnabled(ctx.sessionId)) throw ToolFailure("Memory is off for this section in Settings > Memory.")
        val query = args["query"]?.jsonPrimitive?.content?.trim().orEmpty()
        val target: MemorySection? = null // Legacy section arguments are ignored; memory is global.
        args["memory_id"]?.jsonPrimitive?.content?.let { id ->
            val entry = try { memory.recallById(id, ctx.sessionId, target) }
                catch (e: IllegalStateException) { throw ToolFailure(e.message ?: "Memory is unavailable.") }
            return ToolResult(true, "[id:${entry.id} global/${entry.category.lowercase()}${if (entry.isSummary) "/digest" else ""}]\n${entry.text}")
        }
        val folder = args["folder"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val results = try { memory.search(query, ctx.sessionId, target, folder) }
            catch (e: IllegalStateException) { throw ToolFailure(e.message ?: "Memory lookup is unavailable.") }
        // Project notes have no folders, so a folder lookup stays in saved memories.
        val notes = if (query.isEmpty() || folder != null) emptyList() else searchWorkspaceNotes(ctx, query)
        if (results.isEmpty() && notes.isEmpty()) {
            return ToolResult(true, "No saved memories matched" + (if (query.isEmpty()) "." else " '$query'.") +
                if (folder != null) " (folder: $folder)" else "")
        }
        val output = StringBuilder()
        if (results.isEmpty()) output.append("No saved memories matched.\n")
        for (entry in results) {
            val scope = "global"
            val text = if (entry.isSummary) entry.text.lines().filter { it.isNotBlank() && !it.endsWith(":") }
                .sortedByDescending { com.androidharness.app.data.MemoryMatch.relevance(it, query) }
                .take(12).joinToString("\n").take(4_000)
                else com.androidharness.app.data.MemoryText.excerpt(entry.text, 4_000, query)
            val partial = entry.isSummary || text != entry.text
            val triggers = if (entry.keywords.isBlank()) "" else if (entry.triggerOnly) "; only when: ${entry.keywords}" else "; keywords: ${entry.keywords}"
            val line = "- [id:${entry.id} $scope/${com.androidharness.app.data.MemoryFolders.label(entry)}${if (entry.isSummary) "/digest" else ""}$triggers${if (partial) "; recall(memory_id) for full text" else ""}] $text\n"
            if (output.length + line.length > 10_000) {
                output.append("More matches are available; refine your query.\n")
                break
            }
            output.append(line)
        }
        if (notes.isNotEmpty()) {
            output.append("\nProject notes (memory_read for the whole file):\n")
            notes.forEach { output.append("- ").append(it).append('\n') }
        }
        return ToolResult(true, output.toString().trimEnd())

    }
}
