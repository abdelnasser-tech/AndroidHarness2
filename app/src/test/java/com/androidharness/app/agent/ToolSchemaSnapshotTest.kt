package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSchemaSnapshotTest {

    private fun schema(name: String, description: String = "Does $name things. More detail.") =
        ToolSchema(name, description, JsonObject(emptyMap()))

    private val base = listOf("read_file", "shell", "git_diff", "git_log", "github_api")
        .map { schema(it) }

    private fun tempDir(): File = Files.createTempDirectory("tool-snapshot-test").toFile()

    private fun resolve(
        store: ToolSchemaSnapshotStore,
        session: String = "s1",
        chat: Boolean = false,
        candidates: List<ToolSchema> = base,
        loaded: List<String> = emptyList(),
        searchLoaded: List<String> = emptyList(),
        deferEnabled: Boolean = true,
    ): ToolSchemaSnapshotStore.Result = runBlocking {
        store.resolve(session, chat, candidates, loaded, searchLoaded, deferEnabled)
    }

    private fun names(schemas: List<ToolSchema>): List<String> = schemas.map { it.name }

    @Test
    fun `initial snapshot matches the current split and persists across restarts`() {
        val dir = tempDir()
        val first = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(listOf("read_file", "shell", "tool_search"), names(first.attached))
        assertEquals(listOf("git_diff", "git_log", "github_api"), names(first.deferred))
        assertTrue(first.deferralActive)
        assertTrue(first.blockedTools.isEmpty())

        // Process death: a new store over the same dir reuses exact
        // schemas and order even if candidates arrive reordered.
        val restarted = resolve(ToolSchemaSnapshotStore(dir), candidates = base.reversed())
        assertEquals(first.attached, restarted.attached)
        assertEquals(first.deferred, restarted.deferred)
        assertEquals(first.index, restarted.index)
    }

    @Test
    fun `exact schema bytes survive restart despite live schema changes`() {
        val dir = tempDir()
        val params = Json.parseToJsonElement(
            """{"z":1.0,"a":{"y":1e3,"b":"x\ny"},"type":"object"}""",
        ).jsonObject
        val original = ToolSchema("git_log", "Original description.", params)
        val candidates = base.map { if (it.name == "git_log") original else it }
        resolve(ToolSchemaSnapshotStore(dir), candidates = candidates)

        val changed = base.map {
            if (it.name == "git_log") schema("git_log", "Changed description.") else it
        }
        val after = resolve(
            ToolSchemaSnapshotStore(dir), candidates = changed,
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        val attached = after.attached.first { it.name == "git_log" }
        assertEquals("Original description.", attached.description)
        assertEquals(params.toString(), attached.parametersJson.toString())
    }

    @Test
    fun `unavailable loaded tool stays attached as a gated stub forever`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        resolve(store)
        val loadedResult = resolve(
            store, loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals(
            listOf("read_file", "shell", "tool_search", "git_log"),
            names(loadedResult.attached),
        )

        // The tool vanishes and its live schema would differ if it returned.
        val gone = resolve(
            ToolSchemaSnapshotStore(dir),
            candidates = base.filter { it.name != "git_log" && it.name != "shell" },
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals(names(loadedResult.attached), names(gone.attached))
        assertEquals("Does git_log things. More detail.",
            gone.attached.first { it.name == "git_log" }.description)
        assertTrue(gone.blockedTools.getValue("git_log").contains("unavailable"))
        assertTrue(gone.blockedTools.getValue("shell").contains("unavailable"))
        assertFalse("tool_search" in gone.blockedTools)

        // Still there on the next turn, never removed.
        val again = resolve(
            ToolSchemaSnapshotStore(dir), candidates = emptyList(),
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals(names(loadedResult.attached), names(again.attached))
        assertTrue("git_log" in again.blockedTools)
    }

    @Test
    fun `new core appends and new deferred appends to the index`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        val grown = resolve(
            store,
            candidates = base + schema("ask_user") + schema("alarm_set"),
        )
        // ask_user is core but appends at the end, never inserts sorted.
        assertEquals(names(first.attached) + "ask_user", names(grown.attached))
        // alarm_set appends one index line; earlier index bytes are a prefix.
        assertTrue(grown.index.startsWith(first.index))
        assertTrue(grown.index.trimEnd().endsWith("- alarm_set: Does alarm_set things."))
        assertEquals(
            listOf("git_diff", "git_log", "github_api", "alarm_set"),
            names(grown.deferred),
        )
    }

    @Test
    fun `loaded tools append in first use order`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        resolve(store)
        val result = resolve(
            store,
            loaded = listOf("git_log", "git_diff"),
            searchLoaded = listOf("git_log", "git_diff"),
        )
        assertEquals(
            listOf("read_file", "shell", "tool_search", "git_log", "git_diff"),
            names(result.attached),
        )
        assertEquals(listOf("github_api"), names(result.deferred))
    }

    @Test
    fun `unavailable deferred tool loads its exact schema as a stub`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val first = resolve(store)
        val result = resolve(
            store,
            candidates = base.filter { it.name != "git_log" },
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals(names(first.attached) + "git_log", names(result.attached))
        assertTrue("git_log" in result.blockedTools)
        assertEquals(first.index, result.index)
    }

    @Test
    fun `deferral off appends everything and back on removes nothing`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        resolve(store)
        val off = resolve(store, deferEnabled = false)
        assertEquals(
            listOf("read_file", "shell", "tool_search", "git_diff", "git_log", "github_api"),
            names(off.attached),
        )
        assertEquals("", off.index)
        assertTrue(off.deferred.isEmpty())
        // tool_search schema stays attached, gated while deferral is off.
        assertTrue("tool_search" in off.blockedTools)

        val onAgain = resolve(
            ToolSchemaSnapshotStore(dir),
            candidates = base + schema("alarm_set"),
        )
        assertEquals(names(off.attached), names(onAgain.attached))
        assertEquals(listOf("alarm_set"), names(onAgain.deferred))
        assertFalse("tool_search" in onAgain.blockedTools)
        assertTrue(onAgain.index.contains("- alarm_set:"))
    }

    @Test
    fun `loaded tool with no surviving schema gets a permanent stub on upgrade`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val result = resolve(
            store,
            loaded = listOf("mcp__gone__tool"),
            searchLoaded = listOf("mcp__gone__tool"),
        )
        assertTrue("mcp__gone__tool" in names(result.attached))
        assertTrue("mcp__gone__tool" in result.blockedTools)
        assertTrue(result.index.contains("- mcp__gone__tool:"))
        // A direct call of an unknown name earns no stub.
        val hallucinated = resolve(
            ToolSchemaSnapshotStore(tempDir()),
            loaded = listOf("not_a_tool"),
        )
        assertFalse("not_a_tool" in names(hallucinated.attached))
        assertFalse("not_a_tool" in hallucinated.blockedTools)
    }

    @Test
    fun `chat and code snapshots are separate and invalidate drops both`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        resolve(store, chat = false)
        val chatTools = listOf("web_search", "recent_chats", "github_api", "github_file", "github_search")
            .map { schema(it) }
        val chat = resolve(store, chat = true, candidates = chatTools)
        assertEquals(listOf("recent_chats", "tool_search", "web_search"), names(chat.attached))
        assertEquals(2, store.diskFileCount())

        store.invalidate("s1")
        assertEquals(0, store.diskFileCount())
        val rebuilt = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(listOf("read_file", "shell", "tool_search"), names(rebuilt.attached))
    }

    @Test
    fun `unknown future version is never overwritten`() {
        val dir = tempDir()
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("""{"version":99,"future":true}""")
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        assertEquals(listOf("read_file", "shell", "tool_search"), names(first.attached))
        val grown = resolve(store, candidates = base + schema("ask_user"))
        assertEquals(names(first.attached) + "ask_user", names(grown.attached))
        assertEquals("""{"version":99,"future":true}""", file.readText())
    }

    @Test
    fun `corrupt snapshot rebuilds and then persists`() {
        val dir = tempDir()
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("not json at all")
        val first = resolve(ToolSchemaSnapshotStore(dir))
        assertTrue(file.readText().contains("\"version\":1"))
        val restarted = resolve(ToolSchemaSnapshotStore(dir), candidates = base.reversed())
        assertEquals(first.attached, restarted.attached)
        assertEquals(first.index, restarted.index)
    }

    @Test
    fun `disk eviction is bounded by session count`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir, maxSessions = 2)
        resolve(store, session = "s1")
        resolve(store, session = "s2")
        File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
            .setLastModified(1_000L)
        resolve(store, session = "s3")
        assertEquals(2, store.diskFileCount())
        assertFalse(File(dir, FrozenSystemCache.sha256("s1") + "-code.json").exists())
        assertTrue(File(dir, FrozenSystemCache.sha256("s3") + "-code.json").exists())
    }

    @Test
    fun `tool cap bounds the snapshot`() {
        val store = ToolSchemaSnapshotStore(tempDir(), maxTools = 4)
        val result = resolve(store)
        assertEquals(listOf("read_file", "shell", "tool_search"), names(result.attached))
        assertEquals(listOf("git_diff"), names(result.deferred))
    }

    @Test
    fun `duplicate candidates keep the first schema`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val result = resolve(
            store,
            candidates = base + schema("git_log", "Duplicate description."),
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals("Does git_log things. More detail.",
            result.attached.first { it.name == "git_log" }.description)
    }

    @Test
    fun `loadedFromSearch and indexOrdered preserve order`() {
        val history = listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(
                com.androidharness.app.core.ToolCallData("1", "git_log", "{}"),
            )),
            ChatMessage(role = Role.TOOL, toolCallId = "2", toolName = "tool_search",
                text = "Loaded tools: github_api, git_diff\nTheir full schemas are attached."),
        )
        assertEquals(listOf("github_api", "git_diff"), DeferredTools.loadedFromSearch(history))
        val index = DeferredTools.indexOrdered(listOf(schema("zeta"), schema("alpha")))
        assertTrue(index.indexOf("- zeta:") < index.indexOf("- alpha:"))
    }
}
