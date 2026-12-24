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

    // Deferrable schemas are huge so the catalog exceeds the preload
    // ceiling and actually defers instead of attaching in full.
    private val base = listOf("read_file", "shell", "git_diff", "git_log", "github_api")
        .map { name ->
            if (name in setOf("read_file", "shell")) schema(name)
            else schema(name, "Does $name things. More detail. " + "x".repeat(50_000))
        }

    private fun tempDir(): File = Files.createTempDirectory("tool-snapshot-test").toFile()

    private fun resolve(
        store: ToolSchemaSnapshotStore,
        session: String = "s1",
        chat: Boolean = false,
        candidates: List<ToolSchema> = base,
        loaded: List<String> = emptyList(),
        searchLoaded: List<String> = emptyList(),
        deferEnabled: Boolean = true,
        catalogComplete: Boolean = true,
    ): ToolSchemaSnapshotStore.Result = runBlocking {
        store.resolve(session, chat, candidates, loaded, searchLoaded, deferEnabled, catalogComplete)
    }

    private fun names(schemas: List<ToolSchema>): List<String> = schemas.map { it.name }

    @Test
    fun `initial snapshot matches the current split and persists across restarts`() {
        val dir = tempDir()
        val first = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(listOf("read_file", "shell", "tool_search"), names(first.attached))
        assertEquals(listOf("git_diff", "git_log", "github_api"), names(first.deferred))
        assertTrue(first.deferralActive)
        // Deferred tools are gated until tool_search loads them.
        assertEquals(
            setOf("git_diff", "git_log", "github_api"),
            first.blockedTools.keys,
        )
        assertTrue(first.blockedTools.values.all { it.contains("tool_search") })

        // Process death: a new store over the same dir reuses exact
        // schemas and order even if candidates arrive reordered.
        val restartedStore = ToolSchemaSnapshotStore(dir)
        val restarted = resolve(restartedStore, candidates = base.reversed())
        assertEquals(first.attached, restarted.attached)
        assertEquals(first.deferred, restarted.deferred)
        assertEquals(first.index, restarted.index)
        // Reconstruction reads the attached list without merging.
        assertEquals(first.attached, runBlocking {
            ToolSchemaSnapshotStore(dir).persistedAttached("s1", chat = false)
        })
        assertEquals(null, runBlocking {
            ToolSchemaSnapshotStore(dir).persistedAttached("s1", chat = true)
        })
    }

    @Test
    fun `exact schema bytes survive restart despite live schema changes`() {
        val dir = tempDir()
        val params = Json.parseToJsonElement(
            """{"z":1.0,"a":{"y":1e3,"b":"x\ny"},"type":"object"}""",
        ).jsonObject
        val original = ToolSchema("git_log", "Original description. " + "x".repeat(50_000), params)
        val candidates = base.map { if (it.name == "git_log") original else it }
        resolve(ToolSchemaSnapshotStore(dir), candidates = candidates)

        val changed = base.map {
            if (it.name == "git_log") schema("git_log", "Changed description.") else it
        }
        val after = resolve(
            ToolSchemaSnapshotStore(dir), candidates = changed,
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        // Loading never attaches; the exact schema survives in the
        // deferred set tool_search returns from.
        assertFalse("git_log" in names(after.attached))
        val deferred = after.deferred.first { it.name == "git_log" }
        assertTrue(deferred.description.startsWith("Original description."))
        assertEquals(params.toString(), deferred.parametersJson.toString())
    }

    @Test
    fun `loaded tool never attaches and unavailable stays gated forever`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        val loadedResult = resolve(
            store, loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        // Frozen attached list: the load appended nothing before the
        // history, and the loaded tool is executable by name.
        assertEquals(listOf("read_file", "shell", "tool_search"), names(loadedResult.attached))
        assertFalse("git_log" in loadedResult.blockedTools)
        // An unloaded deferred tool is gated until tool_search loads it.
        assertTrue(first.blockedTools.getValue("git_log").contains("tool_search"))

        // The tool vanishes and its live schema would differ if it returned.
        val gone = resolve(
            ToolSchemaSnapshotStore(dir),
            candidates = base.filter { it.name != "git_log" && it.name != "shell" },
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals(names(loadedResult.attached), names(gone.attached))
        assertTrue(gone.deferred.first { it.name == "git_log" }.description
            .startsWith("Does git_log things. More detail."))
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
    fun `new tools join the deferred index and never append to the attached list`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        val grown = resolve(
            store,
            candidates = base + schema("ask_user") + schema("alarm_set"),
        )
        // Maximum cache: ask_user never promotes into an existing chat.
        // The deterministic card needs no schema, and the schema change
        // is pending until a compaction fold or a new chat.
        assertEquals(names(first.attached), names(grown.attached))
        assertEquals(first.attached, grown.attached)
        assertTrue("ask_user" in grown.pendingSchemaChanges)
        // New tools append index lines; earlier index bytes are a prefix.
        assertTrue(grown.index.startsWith(first.index))
        assertTrue(grown.index.contains("- alarm_set: Does alarm_set things."))
        assertEquals(
            listOf("git_diff", "git_log", "github_api", "alarm_set", "ask_user"),
            names(grown.deferred),
        )
        // A direct ask_user call executes by name without a load.
        assertFalse("ask_user" in grown.blockedTools)
    }

    @Test
    fun `repeated loads in one turn never change the attached list`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val first = resolve(store)
        // Device evidence: deferred loads happened at Req10 and again
        // at Req13 in one turn, each append discarding cached history.
        var result = first
        for (loaded in listOf(listOf("git_log"), listOf("git_log", "git_diff"),
            listOf("git_log", "git_diff", "github_api"))) {
            result = resolve(store, loaded = loaded, searchLoaded = loaded)
            assertEquals(names(first.attached), names(result.attached))
            assertEquals(first.index, result.index)
        }
        assertEquals(listOf("git_diff", "git_log", "github_api"), names(result.deferred))
        assertTrue(result.blockedTools.isEmpty())
    }

    @Test
    fun `unavailable deferred tool keeps its exact schema gated in the deferred set`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val first = resolve(store)
        val result = resolve(
            store,
            candidates = base.filter { it.name != "git_log" },
            loaded = listOf("git_log"), searchLoaded = listOf("git_log"),
        )
        assertEquals(names(first.attached), names(result.attached))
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
    fun `loaded tool with no surviving schema gets a gated stub in the deferred set`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val result = resolve(
            store,
            loaded = listOf("mcp__gone__tool"),
            searchLoaded = listOf("mcp__gone__tool"),
        )
        assertFalse("mcp__gone__tool" in names(result.attached))
        assertTrue("mcp__gone__tool" in names(result.deferred))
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
            .map { name ->
                if (name in setOf("web_search", "recent_chats")) schema(name)
                else schema(name, "Does $name things. " + "x".repeat(50_000))
            }
        val chat = resolve(store, chat = true, candidates = chatTools)
        assertEquals(listOf("recent_chats", "tool_search", "web_search"), names(chat.attached))
        assertEquals(2, store.diskFileCount())

        store.invalidate("s1")
        assertEquals(0, store.diskFileCount())
        val rebuilt = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(listOf("read_file", "shell", "tool_search"), names(rebuilt.attached))
    }

    @Test
    fun `unknown future version is never overwritten or silently rebuilt`() {
        val dir = tempDir()
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("""{"version":99,"future":true}""")
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        // Explicit pending/error state: no initial() rebuild from live
        // candidates, attached stays empty, candidates pending/blocked.
        assertTrue(first.attached.isEmpty())
        assertTrue(first.deferred.isEmpty())
        assertTrue(first.snapshotError!!.contains("v99"))
        assertEquals("unknownVersionPendingMemoryOnly", first.freezeSource)
        assertTrue("shell" in first.pendingSchemaChanges)
        assertTrue(first.blockedTools.getValue("shell").contains("pending"))
        val grown = resolve(store, candidates = base + schema("ask_user"))
        assertTrue(grown.attached.isEmpty())
        assertTrue(grown.snapshotError!!.contains("v99"))
        assertEquals("""{"version":99,"future":true}""", file.readText())
        // A fresh process reads the same explicit state, file intact.
        val restarted = resolve(ToolSchemaSnapshotStore(dir))
        assertTrue(restarted.attached.isEmpty())
        assertEquals("""{"version":99,"future":true}""", file.readText())
    }

    @Test
    fun `corrupt snapshot rebuilds and then persists`() {
        val dir = tempDir()
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("not json at all")
        val first = resolve(ToolSchemaSnapshotStore(dir))
        // Bad bytes preserved aside, never deleted.
        assertEquals("not json at all", File(dir, file.name + ".corrupt").readText())
        assertTrue(file.readText().contains("\"version\":2"))
        val restarted = resolve(ToolSchemaSnapshotStore(dir), candidates = base.reversed())
        assertEquals(first.attached, restarted.attached)
        assertEquals(first.index, restarted.index)
    }

    @Test
    fun `disk eviction is bounded by session count`() {
        val dir = tempDir()
        // File bound is maxSessions * 2 (chat+code), so 1 session caps at 2 files.
        val store = ToolSchemaSnapshotStore(dir, maxSessions = 1)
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
        // git_log is deferred, never attached; the first candidate's
        // exact schema wins over the later duplicate.
        assertFalse("git_log" in names(result.attached))
        assertTrue(result.deferred.first { it.name == "git_log" }.description
            .startsWith("Does git_log things. More detail."))
    }

    @Test
    fun `feasible catalog preloads frozen and later tools defer`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val small = listOf("read_file", "shell", "git_log").map { schema(it) }
        val first = resolve(store, candidates = small)
        assertEquals(listOf("git_log", "read_file", "shell", "tool_search"), names(first.attached))
        assertTrue(first.deferred.isEmpty())
        assertEquals("", first.index)
        // A tool appearing later never appends; it joins the index and
        // is gated until tool_search loads it.
        val grown = resolve(store, candidates = small + schema("alarm_set"))
        assertEquals(names(first.attached), names(grown.attached))
        assertEquals(listOf("alarm_set"), names(grown.deferred))
        assertTrue(grown.blockedTools.getValue("alarm_set").contains("tool_search"))
        val loaded = resolve(store, candidates = small + schema("alarm_set"),
            loaded = listOf("alarm_set"), searchLoaded = listOf("alarm_set"))
        assertEquals(names(first.attached), names(loaded.attached))
        assertFalse("alarm_set" in loaded.blockedTools)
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

    @Test
    fun `persist failure retries on identical resolve and reports`() {
        val parent = tempDir()
        val blocker = File(parent, "blocked")
        blocker.writeText("file, not a directory")
        val failures = mutableListOf<String>()
        val store = ToolSchemaSnapshotStore(blocker, onPersistFailure = { failures += it })
        resolve(store)
        assertEquals(1, failures.size)
        blocker.delete()
        blocker.mkdirs()
        resolve(store)
        assertEquals(1, store.diskFileCount())
        val restarted = resolve(ToolSchemaSnapshotStore(blocker))
        assertEquals(listOf("read_file", "shell", "tool_search"), names(restarted.attached))
    }

    @Test
    fun `unknown version stays pending after resolve, version zero rebuilds`() {
        val dir = tempDir()
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("""{"version":99,"future":true}""")
        val store = ToolSchemaSnapshotStore(dir)
        assertEquals(null, runBlocking { store.persistedAttached("s1", false) })
        val first = resolve(store)
        assertTrue(first.attached.isEmpty())
        assertEquals(emptyList<ToolSchema>(),
            runBlocking { store.persistedAttached("s1", false) })
        assertEquals("""{"version":99,"future":true}""", file.readText())
        file.writeText("""{"version":0}""")
        val rebuilt = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(listOf("read_file", "shell", "tool_search"), names(rebuilt.attached))
        assertEquals("""{"version":0}""", File(dir, file.name + ".corrupt").readText())
        assertTrue(file.readText().contains("\"version\":2"))
    }

    @Test
    fun `valid empty snapshot then deferral attaches core`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        resolve(store, candidates = emptyList(), deferEnabled = false)
        val small = listOf("read_file", "shell", "git_log").map { schema(it) }
        val result = resolve(store, candidates = small)
        assertTrue("read_file" in names(result.attached))
        assertTrue("shell" in names(result.attached))
    }

    @Test
    fun `incomplete catalog never preloads and late tools defer`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val small = listOf("read_file", "shell", "git_log").map { schema(it) }
        val first = resolve(store, candidates = small, catalogComplete = false)
        assertEquals(listOf("read_file", "shell", "tool_search"), names(first.attached))
        assertEquals(listOf("git_log"), names(first.deferred))
        val grown = resolve(store, candidates = small + schema("alarm_set"))
        assertEquals(names(first.attached), names(grown.attached))
        assertTrue("alarm_set" in names(grown.deferred))
    }

    @Test
    fun `recall tools run direct in a session snapshotted before they were core`() {
        val store = ToolSchemaSnapshotStore(tempDir())
        val first = resolve(store)
        // Recall appears after the snapshot froze, so it joins the
        // deferred index; a direct call still runs instead of failing
        // load-first discovery, while other deferred tools stay gated.
        val grown = resolve(store, candidates = base + schema("search_chats") + schema("recent_chats"))
        assertEquals(names(first.attached), names(grown.attached))
        assertTrue("search_chats" in names(grown.deferred))
        assertFalse("search_chats" in grown.blockedTools)
        assertFalse("recent_chats" in grown.blockedTools)
        assertTrue("git_log" in grown.blockedTools)
    }

    @Test
    fun `copy session clones exact attached for fork`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        assertTrue(runBlocking { store.copySession("s1", "s2") })
        assertEquals(first.attached, runBlocking { store.persistedAttached("s2", false) })
        val restarted = resolve(ToolSchemaSnapshotStore(dir), session = "s2")
        assertEquals(first.attached, restarted.attached)
    }

    @Test
    fun `existing chat tools freeze across update and changed schemas pend fold`() {
        val dir = tempDir()
        val first = resolve(ToolSchemaSnapshotStore(dir), chat = true)
        val changed = base.map {
            if (it.name == "read_file") schema(it.name, "Changed read_file schema after update.")
            else it
        } + schema("ask_user", "Rich ask_user schema after update.") +
            schema("plugin_new_tool", "New plugin tool. " + "x".repeat(50_000))
        val updated = resolve(ToolSchemaSnapshotStore(dir), chat = true, candidates = changed)
        assertEquals(first.attached, updated.attached)
        assertTrue("read_file" in updated.pendingSchemaChanges)
        assertTrue("ask_user" in updated.pendingSchemaChanges)
        assertFalse("plugin_new_tool" in updated.pendingSchemaChanges)
        assertTrue(names(updated.deferred).contains("plugin_new_tool"))
    }

    @Test
    fun `113 to 118 pending nine core schemas freeze byte identical`() {
        // Device row: toolSchemaPendingFold=9 (bg_kill, bg_list,
        // env_status, recall, recent_chats, remember, search_chats,
        // shell, +1) across appVersion 113->118. Pending is correct;
        // the attached list must not move until fold.
        val pendingNames = listOf(
            "bg_kill", "bg_list", "env_status", "recall", "recent_chats",
            "remember", "search_chats", "shell", "ask_user")
        val huge = schema("plugin_huge", "Huge. " + "x".repeat(50_000))
        val before = pendingNames.map { schema(it) } + huge
        val dir = tempDir()
        val first = resolve(ToolSchemaSnapshotStore(dir), candidates = before)
        assertEquals("rebuiltMissing", first.freezeSource)
        val afterUpdate = pendingNames.map {
            schema(it, "Changed $it schema after update.")
        } + huge
        // Restart + update: new store over the same dir.
        val restarted = resolve(
            ToolSchemaSnapshotStore(dir), candidates = afterUpdate.reversed())
        assertEquals(first.attached, restarted.attached)
        assertEquals(
            first.attached.map { it.parametersJson.toString() },
            restarted.attached.map { it.parametersJson.toString() })
        assertEquals(pendingNames.toSet(), restarted.pendingSchemaChanges.toSet())
        assertEquals(9, restarted.pendingSchemaChanges.size)
        assertEquals("disk", restarted.freezeSource)
    }

    @Test
    fun `corrupt snapshot rebuild names freeze source`() {
        val dir = tempDir()
        resolve(ToolSchemaSnapshotStore(dir))
        val file = dir.listFiles()!!.single { it.name.endsWith("-code.json") }
        file.writeText("{not json")
        val rebuilt = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals("rebuiltCorrupt", rebuilt.freezeSource)
        assertTrue(rebuilt.attached.isNotEmpty())
    }

    @Test
    fun `chat already promoted by older build keeps promoted list`() {
        val dir = tempDir()
        val promoted = base + schema("ask_user", "Rich ask_user schema.")
        val first = resolve(ToolSchemaSnapshotStore(dir), chat = true, candidates = promoted)
        assertTrue("ask_user" in names(first.attached))
        val again = resolve(
            ToolSchemaSnapshotStore(dir), chat = true,
            candidates = base + schema("ask_user", "Even newer ask_user schema."),
        )
        assertEquals(first.attached, again.attached)
        assertTrue("ask_user" in again.pendingSchemaChanges)
    }

    @Test
    fun `new chat gets rich ask_user core and cold point adopts pending set change`() {
        val dir = tempDir()
        val rich = schema("ask_user", "Rich ask_user schema.")
        val fresh = resolve(
            ToolSchemaSnapshotStore(dir), session = "fresh", chat = true,
            candidates = base + rich,
        )
        assertTrue("ask_user" in names(fresh.attached))
        assertEquals("Rich ask_user schema.",
            fresh.attached.first { it.name == "ask_user" }.description)

        val existing = resolve(ToolSchemaSnapshotStore(dir), session = "old", chat = true)
        assertFalse("ask_user" in names(existing.attached))
        // A plain fold is not a cold point: the system+tools head
        // can still hit, so the set change (new core tool) defers,
        // stays pending, and loads through the deferred index.
        val folded = runBlocking {
            ToolSchemaSnapshotStore(dir).adoptAtFold(
                sessionId = "old", chat = true,
                candidates = base + rich,
                loaded = emptyList(), searchLoaded = emptyList(),
                deferEnabled = true, catalogComplete = true,
            )
        }
        assertEquals(existing.attached, folded.attached)
        assertTrue("ask_user" in folded.pendingSchemaChanges)
        assertTrue("ask_user" in names(folded.deferred))
        // At a true cold point the set change adopts for free.
        val adopted = runBlocking {
            ToolSchemaSnapshotStore(dir).adoptAtFold(
                sessionId = "old", chat = true,
                candidates = base + rich,
                loaded = emptyList(), searchLoaded = emptyList(),
                deferEnabled = true, catalogComplete = true,
                coldPoint = true,
            )
        }
        assertTrue("ask_user" in names(adopted.attached))
        assertFalse("ask_user" in adopted.pendingSchemaChanges)
    }


    @Test
    fun `fold adopts schema content in place but defers set changes to cold point`() {
        // Device shape: fold rebuild changed tools[10] because the
        // split rebuilt sorted, dropping a gone tool and attaching a
        // new core tool mid-list. Content may adopt at the fold;
        // the set and order must not move until a cold point.
        val existing = ToolSchemaSnapshotStore.State(
            chat = false, deferralActive = true,
            attached = listOf(
                schema("shell", "Old shell."),
                schema("gone_tool", "Gone form."),
                schema("read_file"),
                schema("tool_search"),
            ),
            knownDeferred = listOf(schema("git_diff", "x".repeat(50_000))))
        val candidates = listOf(
            schema("read_file"), schema("shell", "New shell."),
            schema("ask_user", "Rich ask_user schema."),
            schema("git_diff", "x".repeat(50_000)),
            schema("git_log", "x".repeat(50_000)),
        )
        val folded = ToolSchemaSnapshotStore.mergeFold(
            existing, chat = false, candidatesRaw = candidates,
            loadedRaw = emptyList(), searchLoadedRaw = emptyList(),
            deferEnabled = true)
        // Same set, same order, content updated at its frozen index.
        assertEquals(names(existing.attached), names(folded.attached))
        assertEquals("New shell.", folded.attached[0].description)
        assertEquals("Gone form.", folded.attached[1].description)
        // New core tool is deferred/loadable, not attached.
        assertTrue("ask_user" in names(folded.knownDeferred))
        val store = ToolSchemaSnapshotStore()
        val pending = store.pendingSchemaChanges(folded, candidates)
        assertTrue("ask_user" in pending)
        assertTrue("gone_tool" in pending)
        assertFalse("shell" in pending)
        // Cold point: set rebuilds, gone drops, new core attaches.
        val cold = ToolSchemaSnapshotStore.mergeFold(
            existing, chat = false, candidatesRaw = candidates,
            loadedRaw = emptyList(), searchLoadedRaw = emptyList(),
            deferEnabled = true, coldPoint = true)
        assertFalse("gone_tool" in names(cold.attached))
        assertTrue("ask_user" in names(cold.attached))
        assertTrue(store.pendingSchemaChanges(cold, candidates).isEmpty())
    }

    @Test
    fun `fold does not drop preloaded tools when catalog crosses preload ceiling`() {
        // Preloaded while the catalog was small; huge schemas later
        // flip the split to core-only. Dropping attached tools at
        // the fold rewrites the head; they stay until a cold point.
        val existing = ToolSchemaSnapshotStore.State(
            chat = false, deferralActive = true,
            attached = listOf(schema("git_diff"), schema("read_file"),
                schema("shell"), schema("tool_search")),
            knownDeferred = emptyList())
        val folded = ToolSchemaSnapshotStore.mergeFold(
            existing, chat = false, candidatesRaw = base,
            loadedRaw = emptyList(), searchLoadedRaw = emptyList(),
            deferEnabled = true)
        assertEquals(names(existing.attached), names(folded.attached))
        // Content still adopts in place (huge live git_diff schema).
        assertTrue(folded.attached[0].description.length > 50_000)
    }

    @Test
    fun `fold with incomplete catalog adopts nothing`() {
        val dir = tempDir()
        val first = resolve(ToolSchemaSnapshotStore(dir), chat = true)
        val adopted = runBlocking {
            ToolSchemaSnapshotStore(dir).adoptAtFold(
                sessionId = "s1", chat = true,
                candidates = base + schema("ask_user", "Rich ask_user schema."),
                loaded = emptyList(), searchLoaded = emptyList(),
                deferEnabled = true, catalogComplete = false,
            )
        }
        assertEquals(first.attached, adopted.attached)
        assertTrue("ask_user" in adopted.pendingSchemaChanges)
    }

    @Test
    fun `t1 cache canary existing chat tools hash unchanged fresh chat adopts`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val existing = resolve(store, session = "long-chat")
        val hashBefore = existing.attached.joinToString("|") { it.name + ":" + it.description }
        // App update: changed ask_user-like schema plus a new tool.
        val updated = base.map {
            if (it.name == "read_file") schema("read_file", "Changed description after update.")
            else it
        } + schema("brand_new_tool", "New after update. " + "y".repeat(50_000))
        val afterUpdate = resolve(store, session = "long-chat", candidates = updated)
        val hashAfter = afterUpdate.attached.joinToString("|") { it.name + ":" + it.description }
        assertEquals("existing chat tools must not change across update", hashBefore, hashAfter)
        val fresh = resolve(store, session = "fresh-chat", candidates = updated)
        assertTrue(fresh.attached.any { it.description.contains("Changed description") } ||
            fresh.deferred.any { it.name == "brand_new_tool" })
    }

    @Test
    fun `corrupt snapshot falls back to exact keepalive tools`() {
        val dir = tempDir()
        val exact = listOf(schema("bg_kill", "Frozen bg_kill."), schema("shell", "Frozen shell."))
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("{corrupt")
        val store = ToolSchemaSnapshotStore(dir,
            fallbackTools = { session, chat ->
                if (session == "s1" && !chat) exact else null
            })
        val result = resolve(store, candidates = base.map {
            if (it.name == "shell") schema("shell", "Changed shell.") else it
        })
        // Exact bytes at exact indices, not a live rebuild.
        assertEquals(exact, result.attached)
        assertEquals("bg_kill", result.attached[0].name)
        assertEquals("keepaliveFallbackCorrupt", result.freezeSource)
        assertEquals("{corrupt", File(dir, file.name + ".corrupt").readText())
        // Recovered snapshot persists and replays after restart.
        val restarted = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(exact, restarted.attached)
        assertEquals("disk", restarted.freezeSource)
    }

    @Test
    fun `oversized snapshot moves aside and falls back`() {
        val dir = tempDir()
        val exact = listOf(schema("shell", "Frozen shell."))
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText("x".repeat(500))
        val store = ToolSchemaSnapshotStore(dir, maxFileBytes = 100,
            fallbackTools = { _, _ -> exact })
        val result = resolve(store)
        assertEquals(exact, result.attached)
        assertTrue(result.freezeSource.startsWith("keepaliveFallbackOversizedFile"))
        assertEquals(500, File(dir, file.name + ".corrupt").length().toInt())
    }

    @Test
    fun `vanished plugin tool keeps frozen index and honest error`() {
        val dir = tempDir()
        val plugin = schema("mcp__gone__tool", "Plugin tool.")
        val first = resolve(ToolSchemaSnapshotStore(dir),
            candidates = listOf(schema("read_file"), plugin, schema("shell")))
        val index = names(first.attached).indexOf("mcp__gone__tool")
        assertTrue(index >= 0)
        // Plugin vanishes (missing/slow MCP): schema stays at its
        // index, call is gated with the frozen-until-fold error.
        val gone = resolve(ToolSchemaSnapshotStore(dir),
            candidates = listOf(schema("read_file"), schema("shell")))
        assertEquals(first.attached, gone.attached)
        assertEquals(index, names(gone.attached).indexOf("mcp__gone__tool"))
        val error = gone.blockedTools.getValue("mcp__gone__tool")
        assertTrue(error.contains("unavailable"))
        assertTrue(error.contains("frozen index until the next compaction fold"))
    }

    @Test
    fun `legacy v1 snapshot with quoted parameters still loads`() {
        val dir = tempDir()
        val fields = listOf("1", "false", "true", "1", "shell",
            "Frozen shell.", "{}", "0")
        val checksum = FrozenSystemCache.sha256(
            fields.joinToString("") { "${it.length}:${it};" })
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.writeText(
            """{"version":1,"chat":false,"deferralActive":true,""" +
            """"attached":[{"name":"shell","description":"Frozen shell.",""" +
            """"parameters":"{}"}],"knownDeferred":[],"checksum":"$checksum"}""")
        val result = resolve(ToolSchemaSnapshotStore(dir))
        assertEquals(listOf("shell"), names(result.attached))
        assertEquals("Frozen shell.", result.attached[0].description)
        assertEquals("disk", result.freezeSource)
    }

    @Test
    fun `copy session never overwrites a disk-only target`() {
        val dir = tempDir()
        resolve(ToolSchemaSnapshotStore(dir), session = "s1")
        val small = listOf("read_file", "shell", "git_log").map { schema(it) }
        val target = resolve(ToolSchemaSnapshotStore(dir), session = "s2",
            candidates = small)
        // Fresh store: s2 exists only on disk, not in memory.
        val store = ToolSchemaSnapshotStore(dir)
        assertFalse(runBlocking { store.copySession("s1", "s2") })
        val after = resolve(ToolSchemaSnapshotStore(dir), session = "s2",
            candidates = small)
        assertEquals(target.attached, after.attached)
    }

    @Test
    fun `prune sweeps stale tmp files but not fresh ones`() {
        val dir = tempDir()
        val fresh = File(dir, "x.json.tmp-1").apply { writeText("in flight") }
        val stale = File(dir, "y.json.tmp-2").apply {
            writeText("abandoned")
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        resolve(ToolSchemaSnapshotStore(dir))
        assertTrue(fresh.exists())
        assertFalse(stale.exists())
    }

    @Test
    fun `memory eviction drops stale persisted bookkeeping`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir, maxSessions = 1)
        resolve(store, session = "s1")
        resolve(store, session = "s2")
        resolve(store, session = "s3")
        val file = File(dir, FrozenSystemCache.sha256("s1") + "-code.json")
        file.delete()
        // Same state rebuilds after eviction: it must persist again,
        // not skip the write on a stale lastPersisted checksum.
        resolve(store, session = "s1")
        assertTrue(file.isFile)
    }

    @Test
    fun `initial cap keeps tool_search and missing-loaded stub`() {
        val store = ToolSchemaSnapshotStore(tempDir(), maxTools = 3)
        val result = resolve(store,
            loaded = listOf("mcp__gone__tool"),
            searchLoaded = listOf("mcp__gone__tool"))
        assertTrue("tool_search" in names(result.attached))
        assertTrue(result.deferralActive)
        assertTrue("mcp__gone__tool" in names(result.deferred))
        assertTrue("mcp__gone__tool" in result.blockedTools)
    }

    @Test
    fun `fold stub preservation prefers the attached schema`() {
        val existing = ToolSchemaSnapshotStore.State(
            chat = false, deferralActive = true,
            attached = listOf(schema("gone_tool", "Attached form.")),
            knownDeferred = listOf(schema("gone_tool", "Deferred form.")))
        val folded = ToolSchemaSnapshotStore.mergeFold(
            existing, chat = false, candidatesRaw = base,
            loadedRaw = listOf("gone_tool"),
            searchLoadedRaw = listOf("gone_tool"), deferEnabled = true)
        assertEquals("Attached form.",
            folded.knownDeferred.first { it.name == "gone_tool" }.description)
    }

    @Test
    fun `persist failure callback runs outside the store lock`() {
        val parent = tempDir()
        val blocker = File(parent, "blocked")
        blocker.writeText("file, not a directory")
        var callbackRan = false
        lateinit var store: ToolSchemaSnapshotStore
        store = ToolSchemaSnapshotStore(blocker, onPersistFailure = {
            callbackRan = true
            // Another thread must be able to take the store lock while
            // the callback runs; under the lock this would block.
            val done = java.util.concurrent.CountDownLatch(1)
            Thread { store.diskFileCount(); done.countDown() }.start()
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        })
        resolve(store)
        assertTrue(callbackRan)
    }

    @Test
    fun `file cap larger than total cap is rejected`() {
        assertTrue(runCatching {
            ToolSchemaSnapshotStore(tempDir(), maxFileBytes = 10, maxTotalBytes = 5)
        }.isFailure)
    }

    @Test
    fun `manual fold mark adopts pending schemas on next resolve`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        val updated = base.map {
            if (it.name == "read_file") schema("read_file", "Changed after update.")
            else it
        }
        // No mark: the frozen bytes keep serving, change stays pending.
        val held = resolve(store, candidates = updated)
        assertEquals(first.attached, held.attached)
        assertTrue("read_file" in held.pendingSchemaChanges)
        // Manual /compact marks; the next resolve adopts on the short
        // post-fold prefix instead of waiting for an auto fold.
        store.markFoldAdoption("s1")
        val adopted = resolve(store, candidates = updated)
        assertEquals("foldManual", adopted.freezeSource)
        assertEquals("Changed after update.",
            adopted.attached.first { it.name == "read_file" }.description)
        assertFalse("read_file" in adopted.pendingSchemaChanges)
        // The mark is consumed once: a later change is pending again,
        // never adopted mid-chat by a stale mark.
        val later = updated.map {
            if (it.name == "shell") schema("shell", "Changed later.") else it
        }
        val after = resolve(store, candidates = later)
        assertEquals(adopted.attached, after.attached)
        assertTrue("shell" in after.pendingSchemaChanges)
    }

    @Test
    fun `manual fold mark survives incomplete catalog then adopts`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        val updated = base.map {
            if (it.name == "read_file") schema("read_file", "Changed after update.")
            else it
        }
        store.markFoldAdoption("s1")
        // MCP still connecting: adopting now would read the partial
        // catalog as removals, so nothing adopts and the mark stays.
        val partial = resolve(store, candidates = updated, catalogComplete = false)
        assertEquals(first.attached, partial.attached)
        val adopted = resolve(store, candidates = updated, catalogComplete = true)
        assertEquals("foldManual", adopted.freezeSource)
        assertEquals("Changed after update.",
            adopted.attached.first { it.name == "read_file" }.description)
    }

    @Test
    fun `inline fold adoption clears a manual fold mark`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        resolve(store)
        store.markFoldAdoption("s1")
        runBlocking {
            store.adoptAtFold(
                sessionId = "s1", chat = false, candidates = base,
                loaded = emptyList(), searchLoaded = emptyList(),
                deferEnabled = true, catalogComplete = true,
            )
        }
        // A schema change after the fold must stay pending; the mark
        // the inline adoption satisfied must not re-adopt it.
        val updated = base.map {
            if (it.name == "read_file") schema("read_file", "Changed after fold.")
            else it
        }
        val after = resolve(store, candidates = updated)
        assertFalse(after.attached.any { it.description == "Changed after fold." })
        assertTrue("read_file" in after.pendingSchemaChanges)
    }

    @Test
    fun `manual fold with unchanged catalog is byte identical`() {
        val dir = tempDir()
        val store = ToolSchemaSnapshotStore(dir)
        val first = resolve(store)
        store.markFoldAdoption("s1")
        val folded = resolve(store)
        assertEquals(first.attached, folded.attached)
        assertEquals(first.deferred, folded.deferred)
        assertEquals(first.index, folded.index)
        assertTrue(folded.pendingSchemaChanges.isEmpty())
    }

    @Test
    fun `headAlreadyCold only when divergence is ahead of the tools`() {
        // System changed: tools sit behind the whole system prompt, so
        // adopting pending schemas on this request is free.
        assertTrue(ToolSchemaSnapshotStore.headAlreadyCold(
            "firstRequestPrefixChanged+system[0]+msg[8](TOOL)+msgCount(180->186)"))
        assertTrue(ToolSchemaSnapshotStore.headAlreadyCold("system[3]"))
        assertTrue(ToolSchemaSnapshotStore.headAlreadyCold("systemCount(4->5)+append(+2)"))
        assertTrue(ToolSchemaSnapshotStore.headAlreadyCold(
            "firstRequestProviderSwitch+none"))
        // Bare "system": systemDiff's unlocalized verdict for a
        // legacy snapshot with no section list (or sections agreeing
        // while the raw hash moved) is still head divergence.
        assertTrue(ToolSchemaSnapshotStore.headAlreadyCold(
            "firstRequestPrefixChanged+system+append(+1)"))
        assertTrue(ToolSchemaSnapshotStore.headAlreadyCold("system"))
        // Warm head: restart/append/history-only divergence keeps the
        // frozen tools inside the cached prefix; never adopt.
        assertFalse(ToolSchemaSnapshotStore.headAlreadyCold("firstRequestRestart+append(+2)"))
        assertFalse(ToolSchemaSnapshotStore.headAlreadyCold("append(+1)"))
        assertFalse(ToolSchemaSnapshotStore.headAlreadyCold("none"))
        assertFalse(ToolSchemaSnapshotStore.headAlreadyCold(
            "firstRequestPrefixChanged+msg[8](TOOL)"))
        assertFalse(ToolSchemaSnapshotStore.headAlreadyCold("tools[2]+append(+1)"))
        assertFalse(ToolSchemaSnapshotStore.headAlreadyCold(""))
    }

    @Test
    fun `cold adoption point covers routing key change and uncovered long idle`() {
        val cold = ToolSchemaSnapshotStore::coldAdoptionPoint
        // Device case 2026-12-24: upgrade 122->125, 339m idle,
        // system/tools/history same, routing key changed, 0 cached,
        // 11 schemas pending. Adoption on this request is free.
        assertTrue(cold(
            "firstRequestRestart+append(+4)+key",
            "system=same;tools=same;history=append(+4);routingKey=changed;" +
                "idleMin=339;appVersionChanged=1;keepaliveCoveredNow=0;" +
                "toolSchemaPendingFold=11"))
        // Routing-key change alone, no identity detail needed.
        assertTrue(cold("append(+1)+key", null))
        assertTrue(cold("append(+1)", "routingKey=changed;idleMin=5"))
        // Head divergence still qualifies through headAlreadyCold.
        assertTrue(cold("system[0]+append(+1)", null))
        // Update + long uncovered idle, even if the key survived.
        assertTrue(cold("firstRequestRestart+append(+4)",
            "routingKey=same;idleMin=339;appVersionChanged=1;keepaliveCoveredNow=0"))
        // Very long uncovered idle without an update.
        assertTrue(cold("append(+1)",
            "routingKey=same;idleMin=700;appVersionChanged=0;keepaliveCoveredNow=0"))
        // Warm paths never adopt: covered return, short idle after
        // update, plain append, missing identity fields fail closed.
        assertFalse(cold("firstRequestRestart+append(+2)",
            "routingKey=same;idleMin=339;appVersionChanged=1;keepaliveCoveredNow=1"))
        assertFalse(cold("append(+1)",
            "routingKey=same;idleMin=700;appVersionChanged=0;keepaliveCoveredNow=1"))
        assertFalse(cold("firstRequestRestart+append(+2)",
            "routingKey=same;idleMin=60;appVersionChanged=1;keepaliveCoveredNow=0"))
        assertFalse(cold("append(+1)",
            "routingKey=same;idleMin=299;appVersionChanged=1;keepaliveCoveredNow=0"))
        assertFalse(cold("append(+1)", "routingKey=same;appVersionChanged=1"))
        assertFalse(cold("append(+1)", null))
        assertFalse(cold("none", ""))
    }

    @Test
    fun `cold adoption never busts a keepalive warmed prefix`() {
        val cold = ToolSchemaSnapshotStore::coldAdoptionPoint
        // Update re-armed keepalive and its ping re-warmed the new
        // routing backend: routingKey vs the last main snapshot
        // reads changed, but coverage says this prefix is warm.
        assertFalse(cold(
            "firstRequestRestart+append(+4)+key",
            "routingKey=changed;idleMin=339;appVersionChanged=1;" +
                "keepaliveCoveredNow=1;keepalivePings=3;keepaliveLastAgeMin=12"))
        assertFalse(cold("append(+1)+key", "keepaliveCoveredNow=1"))
        // Coverage stopped at its cap after a recent ping: idleMin
        // counts from the last main request (610m), but the ping
        // 20m ago left the frozen prefix warm.
        assertFalse(cold("append(+1)",
            "routingKey=same;idleMin=610;appVersionChanged=0;" +
                "keepaliveCoveredNow=0;keepalivePings=9;keepaliveLastAgeMin=20"))
        // A stale ping is no proof of warmth: long idle still adopts.
        assertTrue(cold("append(+1)",
            "routingKey=same;idleMin=610;appVersionChanged=0;" +
                "keepaliveCoveredNow=0;keepalivePings=9;keepaliveLastAgeMin=400"))
        // Head/provider divergence adopts even under coverage: the
        // ping held the old system/provider prefix, not this one.
        assertTrue(cold("system[0]+append(+1)", "keepaliveCoveredNow=1"))
        assertTrue(cold("append(+1)",
            "model=changed;keepaliveCoveredNow=1;idleMin=5"))
        assertTrue(cold("append(+1)",
            "endpoint=changed;keepaliveCoveredNow=0;idleMin=5"))
        assertTrue(cold("append(+1)", "wire=changed;idleMin=5"))
        // Same namespace fields stay warm-path.
        assertFalse(cold("append(+1)",
            "model=same;endpoint=same;wire=same;routingKey=same;idleMin=5"))
    }
}
