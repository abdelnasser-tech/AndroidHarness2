package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.core.response.RichResponse
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolSearchTool
import com.androidharness.app.tools.VisualGuide
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredToolsTest {
    private fun schema(name: String, description: String = "Does $name things. More detail follows here.") =
        ToolSchema(name, description, JsonObject(emptyMap()))
    // Deferrable schemas are huge so the catalog exceeds the preload
    // ceiling and actually defers; core schemas stay small.
    private val all = listOf("alarm_set", "edit_file", "git_diff", "git_log", "github_api", "read_file", "read_logcat", "shell")
        .map { name ->
            if (name in setOf("edit_file", "read_file", "shell")) schema(name)
            else schema(name, "Does $name things. " + "x".repeat(30_000))
        }

    @Test fun `core tools go out in full and the rest wait behind tool_search`() {
        val split = DeferredTools.split(all, emptyList(), chat = false)
        assertEquals(listOf("edit_file", "read_file", "shell", "tool_search"), split.attached.map { it.name })
        assertEquals(listOf("alarm_set", "git_diff", "git_log", "github_api", "read_logcat"), split.deferred.map { it.name })
    }

    @Test fun `a feasible catalog preloads in full plus tool_search`() {
        val small = listOf("read_file", "shell", "git_diff", "git_log").map { schema(it) }
        val split = DeferredTools.split(small, emptyList(), chat = false)
        assertEquals(listOf("git_diff", "git_log", "read_file", "shell", "tool_search"), split.attached.map { it.name })
        assertTrue(split.deferred.isEmpty())
        assertEquals("", split.index)
    }

    @Test fun `two huge deferrable schemas defer by size even below the count minimum`() {
        val huge = listOf(schema("read_file"), schema("shell"),
            schema("mcp__big__one", "x".repeat(70_000)), schema("mcp__big__two", "y".repeat(70_000)))
        val split = DeferredTools.split(huge, emptyList(), chat = false)
        assertEquals(listOf("mcp__big__one", "mcp__big__two"), split.deferred.map { it.name })
        assertTrue(split.attached.any { it.name == "tool_search" })
    }

    @Test fun `loaded tools never append to the attached list`() {
        val history = listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(ToolCallData("1", "tool_search", "{\"query\":\"select:read_logcat,git_log\"}"))),
            ChatMessage(role = Role.TOOL, toolCallId = "1", toolName = "tool_search", text = "Loaded tools: read_logcat, git_log\nTheir full schemas are attached."),
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(ToolCallData("2", "alarm_set", "{}"))),
        )
        val split = DeferredTools.split(all, history, chat = false)
        // Frozen attached list: loads change nothing, so the tool list
        // before the history never discards cached messages.
        assertEquals(listOf("edit_file", "read_file", "shell", "tool_search"), split.attached.map { it.name })
        assertEquals(listOf("alarm_set", "git_diff", "git_log", "github_api", "read_logcat"), split.deferred.map { it.name })
        val before = DeferredTools.split(all, emptyList(), chat = false).attached.map { it.name }
        assertEquals(before, split.attached.map { it.name })
    }

    @Test fun `chat keeps its conversation tools attached`() {
        val chatTools = listOf("web_search", "recent_chats", "github_api", "github_file", "github_search", "reminder_set")
            .map { name ->
                if (name in setOf("web_search", "recent_chats")) schema(name)
                else schema(name, "Does $name things. " + "x".repeat(40_000))
            }
        val split = DeferredTools.split(chatTools, emptyList(), chat = true)
        assertEquals(listOf("recent_chats", "tool_search", "web_search"), split.attached.map { it.name })
    }

    @Test fun `the index names every deferred tool with one short line`() {
        val long = schema("http_request", "Send an HTTP request with any method, headers and body to a URL the user named, then return the status, headers and body. Extra.")
        val index = DeferredTools.index(listOf(schema("git_log"), long))
        assertTrue(index.contains("- git_log: Does git_log things."))
        assertTrue(index.contains("- http_request: Send an HTTP request"))
        assertFalse(index.contains("Extra."))
        assertTrue(index.contains("select:name"))
        assertEquals("", DeferredTools.index(emptyList()))
    }

    @Test fun `tool_search loads by name or keyword and names what it loaded`() = runBlocking {
        val tool = ToolSearchTool(listOf(schema("git_log", "Show commit history."), schema("git_diff", "Show changes."), schema("alarm_set", "Set an alarm in the Clock app.")))
        val ctx = ToolContext(com.androidharness.app.workspace.FileFs(java.io.File(".")))
        val picked = tool.execute(buildJsonObject { put("query", "select:git_log, alarm_set") }, ctx)
        assertTrue(picked.ok)
        assertEquals(listOf("git_log", "alarm_set"), ToolSearchTool.loadedNames(picked.output))
        // The result carries the full schema at the end of history and
        // tells the model to call by exact name; nothing attaches.
        assertTrue(picked.output.contains("parameters:"))
        assertTrue(picked.output.contains("exact name"))
        assertFalse(picked.output.contains("schemas are attached"))
        // Already-loaded names confirm without a second schema copy.
        val again = ToolSearchTool(listOf(schema("git_log", "Show commit history.")),
            alreadyLoaded = setOf("git_log"))
            .execute(buildJsonObject { put("query", "select:git_log") }, ctx)
        assertTrue(again.output.contains("already loaded"))
        assertFalse(again.output.contains("parameters:"))
        val found = tool.execute(buildJsonObject { put("query", "clock alarm") }, ctx)
        assertEquals(listOf("alarm_set"), ToolSearchTool.loadedNames(found.output))
        val none = tool.execute(buildJsonObject { put("query", "spreadsheet") }, ctx)
        assertTrue(ToolSearchTool.loadedNames(none.output).isEmpty())
        assertTrue(none.output.contains("git_diff"))
        val wrong = runCatching { tool.execute(buildJsonObject { put("query", "select:shell") }, ctx) }.exceptionOrNull()
        assertTrue(wrong?.message.orEmpty().contains("Not a deferred tool"))
    }

    @Test fun `loadedWithSchema ignores old format load results without schemas`() {
        val history = listOf(
            ChatMessage(role = Role.TOOL, toolCallId = "1", toolName = "tool_search",
                text = "Loaded tools: git_log\nTheir full schemas are attached."),
            ChatMessage(role = Role.TOOL, toolCallId = "2", toolName = "tool_search",
                text = "Loaded tools: git_diff\nCall by exact name.\n- git_diff: Diff.\n  parameters: {}"),
        )
        assertEquals(setOf("git_diff"), DeferredTools.loadedWithSchema(history))
        assertEquals(listOf("git_log", "git_diff"), DeferredTools.loadedFromSearch(history))
    }

    @Test fun `the compact catalog keeps every rule and moves only rare shapes to the guide`() {
        val full = RichResponse.INSTRUCTIONS
        val compact = RichResponse.COMPACT_INSTRUCTIONS
        assertTrue(compact.length < full.length - 3_000)
        for (kept in listOf("{\"type\":\"callout\"", "{\"type\":\"card\"", "{\"type\":\"steps\"", "{\"type\":\"table\"", "{\"type\":\"column\""))
            assertTrue(kept, compact.contains(kept))
        for (moved in listOf("profile", "gallery", "chart", "calculator", "evidence", "diff", "writing", "tabs", "choices", "metrics", "details", "link"))
            assertFalse(moved, compact.contains("{\"type\":\"$moved\""))
        // Every line that is not a component shape survives unchanged.
        val shape = Regex("^\\{\"type\":\"")
        full.lines().filterNot { shape.containsMatchIn(it) }.forEach { assertTrue(it, compact.lines().contains(it)) }
        assertEquals(1, Regex("visual_guide with modules \\[\"components\"]").findAll(compact).count())
        val guide = VisualGuide.read(listOf("components"))
        for (type in listOf("profile", "gallery", "chart", "calculator", "callout", "table")) assertTrue(type, guide.contains("{\"type\":\"$type\""))
        assertFalse(guide.contains("FENCES."))
    }

    @Test fun `index bytes and attached list survive every load including the last`() {
        fun hist(vararg names: String) = listOf(
            ChatMessage(role = Role.TOOL, toolCallId = "x", toolName = "tool_search",
                text = "Loaded tools: " + names.joinToString(", ") + "\nTheir full schemas are attached."),
        )
        val steps = listOf(emptyList(), hist("read_logcat"), hist("read_logcat", "git_log"),
            hist("read_logcat", "git_log", "alarm_set", "git_diff", "github_api"))
        val splits = steps.map { DeferredTools.split(all, it, chat = false) }
        // Index lists every deferrable tool with no load status, so its bytes never change.
        splits.forEach { assertEquals(splits.first().index, it.index) }
        assertTrue(splits.first().index.contains("- github_api:"))
        // Attached list is identical after every load; deferred tools
        // stay loadable so a schema can be re-returned after compaction.
        splits.forEach { assertEquals(splits.first().attached.map { it.name }, it.attached.map { it.name }) }
        assertEquals(splits.first().deferred.map { it.name }, splits.last().deferred.map { it.name })
        assertTrue("tool_search" in splits.last().attached.map { it.name })
    }

    @Test fun `a catalog past the preload count defers even when schemas are tiny`() {
        val many = listOf(schema("read_file"), schema("shell")) +
            (1..DeferredTools.PRELOAD_MAX_TOOLS + 1).map { schema("mcp__tool_$it") }
        val split = DeferredTools.split(many, emptyList(), chat = false)
        assertEquals(listOf("read_file", "shell", "tool_search"), split.attached.map { it.name })
        assertEquals(DeferredTools.PRELOAD_MAX_TOOLS + 1, split.deferred.size)
    }
}
