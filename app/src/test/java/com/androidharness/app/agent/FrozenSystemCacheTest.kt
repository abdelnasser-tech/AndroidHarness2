package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrozenSystemCacheTest {

    private fun inputs(
        pinned: String = "",
        settingsHash: String = "a",
        conversationHash: String = "b",
        isChat: Boolean = false,
    ) = SystemKeyInputs(
        isChat = isChat,
        cavemanInstalled = false, cavemanIntensity = "OFF", cavemanWenyan = false,
        pinnedInstructions = pinned, enabledSkillNames = listOf("b", "a"),
        skillCatalogHash = "c", projectConfigHash = "d", repoMapEnabled = true,
        memoryAllowed = true, workspaceDisplayPath = "/ws", searchDepth = "AUTO",
        imageFrequency = "DEFAULT", conversationHash = conversationHash,
        settingsHash = settingsHash, agentContextEnabled = true,
    )

    @Test
    fun `byte identical across executions and build runs once`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        val first = cache.getOrBuild("s1", inputs()) { builds++; "stable system" }
        val second = cache.getOrBuild("s1", inputs()) { builds++; "different" }
        assertEquals(first, second)
        assertEquals(1, builds)
    }

    @Test
    fun `any key input change rebuilds`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        cache.getOrBuild("s1", inputs()) { builds++; "v$builds" }
        assertEquals("v2", cache.getOrBuild("s1", inputs(pinned = "be terse")) { builds++; "v$builds" })
        assertEquals("v3", cache.getOrBuild("s1", inputs(settingsHash = "z")) { builds++; "v$builds" })
        assertEquals("v4", cache.getOrBuild("s1", inputs(conversationHash = "z")) { builds++; "v$builds" })
        // Multi-entry: toggling back reuses the first snapshot, no rebuild.
        assertEquals("v1", cache.getOrBuild("s1", inputs()) { builds++; "v$builds" })
        assertEquals(4, builds)
    }

    @Test
    fun `invalidate forces rebuild and sessions are separate`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        cache.getOrBuild("s1", inputs()) { builds++; "v$builds" }
        cache.getOrBuild("s2", inputs()) { builds++; "v$builds" }
        assertEquals(2, builds)
        cache.invalidate("s1")
        assertEquals("v3", cache.getOrBuild("s1", inputs()) { builds++; "v$builds" })
    }

    @Test
    fun `key has no delimiter collisions and skill order is canonical`() {
        assertNotEquals(
            FrozenSystemCache.buildKey(inputs(pinned = "a|b")),
            FrozenSystemCache.buildKey(inputs(pinned = "a", settingsHash = "b|a")),
        )
        val reordered = inputs().copy(enabledSkillNames = listOf("a", "b"))
        assertEquals(FrozenSystemCache.buildKey(inputs()), FrozenSystemCache.buildKey(reordered))
    }

    @Test
    fun `lru bound holds`() = runBlocking {
        val cache = FrozenSystemCache()
        repeat(FrozenSystemCache.MAX_SESSIONS + 5) { i ->
            cache.getOrBuild("s$i", inputs()) { "x" }
        }
        assertTrue(cache.size() <= FrozenSystemCache.MAX_SESSIONS)
    }

    @Test
    fun `logger first diff strips tail and reports append not mutation`() {
        val tool = ToolSchema("read_file", "read", buildJsonObject { put("type", "object") })
        val history = listOf(ChatMessage(Role.USER, "hi"))
        val tail = ChatMessage(Role.USER, "<harness-context>memory v1</harness-context>", ephemeral = true)
        val prev = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), history + tail)

        // A changed volatile tail is not a history change: the stable
        // prefix is identical, so the diff is none, never msg[1](tail).
        val sameSystemNewTail = history + tail.copy(text = "<harness-context>memory v2</harness-context>")
        val current = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), sameSystemNewTail)
        assertEquals("none", CachePrefixLogger.firstDiff(prev, current, sameSystemNewTail))
        assertEquals(prev.messageHashes, current.messageHashes)

        val changedSystem = CachePrefixLogger.snapshot("# Rules\nchanged", listOf(tool), history + tail)
        assertEquals("system§Rules", CachePrefixLogger.firstDiff(prev, changedSystem, history + tail))

        val changedTools = CachePrefixLogger.snapshot("# Rules\nstable",
            listOf(tool.copy(description = "read v2")), history + tail)
        assertEquals("tools", CachePrefixLogger.firstDiff(prev, changedTools, history + tail))

        // Previous is a strict prefix: append, no history-change alarm,
        // even though the tail also moved.
        val appended = history + ChatMessage(Role.ASSISTANT, "hello") +
            tail.copy(text = "<harness-context>memory v3</harness-context>")
        val appendedSnap = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), appended)
        assertEquals("append", CachePrefixLogger.firstDiff(prev, appendedSnap, appended))

        // A mutation inside the overlapping prefix still pinpoints it.
        val mutated = listOf(ChatMessage(Role.USER, "hi edited"),
            ChatMessage(Role.ASSISTANT, "hello")) + tail
        val mutatedSnap = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), mutated)
        assertEquals("msg[0](USER)", CachePrefixLogger.firstDiff(prev, mutatedSnap, mutated))

        // Pure shrinkage with no overlap mutation is a count change.
        val longer = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool),
            history + ChatMessage(Role.ASSISTANT, "hello"))
        assertEquals("msgCount(2->1)", CachePrefixLogger.firstDiff(longer, prev, history))
    }

    @Test
    fun `snapshot hashes cover wire fields tools order and system order`() {
        val base = ChatMessage(Role.TOOL, "out", toolCallId = "c1", toolName = "read_file")
        fun snap(m: ChatMessage) = CachePrefixLogger.snapshot("sys", emptyList(), listOf(m))
        val baseSnap = snap(base)
        // Each field alone must move the message hash.
        assertTrue(snap(base.copy(toolCallId = "c2")).messageHashes != baseSnap.messageHashes)
        assertTrue(snap(base.copy(toolName = "write_file")).messageHashes != baseSnap.messageHashes)
        assertTrue(snap(base.copy(isError = true)).messageHashes != baseSnap.messageHashes)
        assertTrue(snap(base.copy(thinking = "hmm")).messageHashes != baseSnap.messageHashes)
        val image = com.androidharness.app.core.ImageData("image/png", "AAAA")
        assertTrue(snap(base.copy(imageData = listOf(image))).messageHashes != baseSnap.messageHashes)
        assertTrue(snap(base.copy(imageData = listOf(image.copy(base64 = "BBBB")))).messageHashes !=
            snap(base.copy(imageData = listOf(image))).messageHashes)
        assertTrue(snap(base.copy(imageData = listOf(image.copy(base64 = "AAAAAA")))).messageHashes !=
            snap(base.copy(imageData = listOf(image))).messageHashes)

        // Tools hash in wire order: reordering is a wire change, and a
        // strict-prefix extension is toolsAppend, not a generic rewrite.
        val a = ToolSchema("a_tool", "a", buildJsonObject { })
        val b = ToolSchema("b_tool", "b", buildJsonObject { })
        val ab = CachePrefixLogger.snapshot("sys", listOf(a, b), emptyList())
        val ba = CachePrefixLogger.snapshot("sys", listOf(b, a), emptyList())
        assertEquals("tools", CachePrefixLogger.firstDiff(ab, ba, emptyList()))
        val aOnly = CachePrefixLogger.snapshot("sys", listOf(a), emptyList())
        assertEquals("toolsAppend", CachePrefixLogger.firstDiff(aOnly, ab, emptyList()))

        // Duplicate and reordered system headings are visible.
        val dup = CachePrefixLogger.snapshot("# A\none\n# A\ntwo", emptyList(), emptyList())
        val dupChanged = CachePrefixLogger.snapshot("# A\none\n# A\nchanged", emptyList(), emptyList())
        assertTrue(CachePrefixLogger.firstDiff(dup, dupChanged, emptyList()).startsWith("system"))
        val ordered = CachePrefixLogger.snapshot("# A\none\n# B\ntwo", emptyList(), emptyList())
        val reordered = CachePrefixLogger.snapshot("# B\ntwo\n# A\none", emptyList(), emptyList())
        assertTrue(CachePrefixLogger.firstDiff(ordered, reordered, emptyList()).startsWith("system"))
    }

    @Test
    fun `keepalive record does not overwrite main snapshot`() {
        val session = "keepalive-session"
        CachePrefixLogger.clearSession(session)
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"))
        CachePrefixLogger.record(session, "# Rules\nstable", emptyList(), history, identity = "id1")
        // Ping with the keepalive tail appended ephemerally: diffs clean
        // against main and leaves the main slot describing the main list.
        val ping = history + ChatMessage(Role.USER, "Cache keepalive. Reply OK.", ephemeral = true)
        assertEquals("none", CachePrefixLogger.record(session, "# Rules\nstable",
            emptyList(), ping, identity = "id1", kind = "keepalive"))
        assertEquals("none", CachePrefixLogger.lastFirstDiff(session, "keepalive"))
        // Next main request appends to the main history: still append,
        // proving the ping never became the main baseline.
        val next = history + ChatMessage(Role.USER, "again")
        assertEquals("append", CachePrefixLogger.record(session, "# Rules\nstable",
            emptyList(), next, identity = "id1"))
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `supersede re-record diffs against last sent and labels compaction`() {
        val session = "supersede-session"
        CachePrefixLogger.clearSession(session)
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"),
            ChatMessage(Role.USER, "more"))
        CachePrefixLogger.record(session, "# Rules\nstable", emptyList(), history, identity = "id1")
        // Recorded before the compaction decision, then compaction folds
        // history and the actually-sent list is re-recorded superseding.
        CachePrefixLogger.record(session, "# Rules\nstable", emptyList(),
            history + ChatMessage(Role.USER, "unsent"), identity = "id1")
        val compacted = listOf(ChatMessage(Role.SYSTEM, "summary"),
            ChatMessage(Role.USER, "more"))
        assertEquals("compaction", CachePrefixLogger.record(session, "# Rules\nstable",
            emptyList(), compacted, identity = "id1",
            changeLabel = "compaction", supersede = true))
        // The compacted list is now the baseline for the next append.
        assertEquals("append", CachePrefixLogger.record(session, "# Rules\nstable",
            emptyList(), compacted + ChatMessage(Role.ASSISTANT, "ok"), identity = "id1"))
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `compaction label survives restart with no persisted snapshot`() {
        val session = "supersede-restart-session"
        CachePrefixLogger.clearSession(session)
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"),
            ChatMessage(Role.USER, "more"))
        // First record of the process: no baseline and no persisted
        // snapshot. Compaction folds before the main request sends.
        assertEquals("firstRequestNoSnapshot", CachePrefixLogger.record(
            session, "# Rules\nstable", emptyList(), history, identity = "id1"))
        val compacted = listOf(ChatMessage(Role.SYSTEM, "summary"),
            ChatMessage(Role.USER, "more"))
        assertEquals("compaction", CachePrefixLogger.record(session, "# Rules\nstable",
            emptyList(), compacted, identity = "id1",
            changeLabel = "compaction", supersede = true))
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `change labels explain rewrites but never override append`() {
        val session = "label-session"
        CachePrefixLogger.clearSession(session)
        val toolMsg = ChatMessage(Role.TOOL, "x".repeat(5000), toolCallId = "c1", toolName = "read_file")
        val history = listOf(ChatMessage(Role.USER, "hi"), toolMsg)
        CachePrefixLogger.record(session, "sys", emptyList(), history, identity = "id1")
        val shrunk = listOf(history[0], toolMsg.copy(text = "x".repeat(100)))
        assertEquals("shrink", CachePrefixLogger.hygieneChangeLabel(history, shrunk))
        assertEquals("shrink", CachePrefixLogger.record(session, "sys", emptyList(), shrunk,
            identity = "id1", changeLabel = CachePrefixLogger.hygieneChangeLabel(history, shrunk)))
        // Image eviction labels the same way.
        val withImage = shrunk[1].copy(imageData = listOf(
            com.androidharness.app.core.ImageData("image/png", "AAAA")))
        val imaged = listOf(shrunk[0], withImage)
        CachePrefixLogger.record(session, "sys", emptyList(), imaged, identity = "id1")
        val stripped = listOf(shrunk[0], withImage.copy(imageData = emptyList()))
        assertEquals("imageEvicted", CachePrefixLogger.hygieneChangeLabel(imaged, stripped))
        assertEquals("imageEvicted", CachePrefixLogger.record(session, "sys", emptyList(), stripped,
            identity = "id1", changeLabel = "imageEvicted"))
        // A label cannot turn a pure append into a rewrite alarm.
        assertEquals("append", CachePrefixLogger.record(session, "sys", emptyList(),
            stripped + ChatMessage(Role.USER, "next"), identity = "id1", changeLabel = "shrink"))
        assertEquals(null, CachePrefixLogger.hygieneChangeLabel(history, history))
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `frozen system survives compaction and skill names cannot alias`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        val before = cache.getOrBuild("s1", inputs()) { builds++; "stable system" }
        // Compaction changes history, not SystemKeyInputs, and must not
        // invalidate: same inputs return the identical frozen text.
        val afterCompaction = cache.getOrBuild("s1", inputs()) { builds++; "rebuilt" }
        assertEquals(before, afterCompaction)
        assertEquals(1, builds)
        assertNotEquals(
            FrozenSystemCache.buildKey(inputs().copy(enabledSkillNames = listOf("a,b"))),
            FrozenSystemCache.buildKey(inputs().copy(enabledSkillNames = listOf("a", "b"))),
        )
    }

    @Test
    fun `first request label distinguishes new chat restart switch and prefix change`() {
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"),
            ChatMessage(Role.USER, "again"))
        val identity = "OPENAI_RESPONSES|https://api.meta.ai/v1|muse-ember-1.1"
        val current = CachePrefixLogger.snapshot("# Rules\nstable", emptyList(), history, identity)
        // No persisted snapshot and no prior history: genuinely new chat.
        assertEquals("firstRequestNewChat",
            CachePrefixLogger.firstRequestLabel(null, current, listOf(ChatMessage(Role.USER, "hi"))))
        // Existing chat, snapshot lost: restart or reset, never "new session".
        assertEquals("firstRequestNoSnapshot",
            CachePrefixLogger.firstRequestLabel(null, current, history))
        // Persisted hash-only snapshot, same identity and prefix: restart.
        val persisted = current.copy(sections = current.sections.map { "" to it.second })
        assertEquals("firstRequestRestart",
            CachePrefixLogger.firstRequestLabel(persisted, current, history))
        // Chat to Responses switch: provider switch even with same prefix.
        val chatIdentity = CachePrefixLogger.snapshot("# Rules\nstable", emptyList(), history,
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1")
            .copy(sections = current.sections.map { "" to it.second })
        assertEquals("firstRequestProviderSwitch",
            CachePrefixLogger.firstRequestLabel(chatIdentity, current, history))
        // Prefix changed while app was gone.
        val changed = CachePrefixLogger.snapshot("# Rules\nchanged", emptyList(), history, identity)
        assertEquals("firstRequestPrefixChanged",
            CachePrefixLogger.firstRequestLabel(persisted, changed, history))
    }

    @Test
    fun `disk snapshot survives process death with exact bytes and multi entry`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        val exact = "stable\r\nline with trailing spaces   \ncaf\u00e9 \u2603\n"
        var builds = 0
        val first = FrozenSystemCache(dir)
        assertEquals(exact, first.getOrBuild("s1", inputs()) { builds++; exact })
        assertEquals("other", first.getOrBuild("s1", inputs(pinned = "be terse")) { builds++; "other" })
        assertEquals(2, builds)
        assertEquals(2, first.diskEntryCount())

        // New instance, same dir: process death. Exact bytes, no rebuild,
        // for both entries, and toggling back still hits the first entry.
        val restarted = FrozenSystemCache(dir)
        assertEquals(exact, restarted.getOrBuild("s1", inputs()) { builds++; "rebuilt" })
        assertEquals("other", restarted.getOrBuild("s1", inputs(pinned = "be terse")) { builds++; "rebuilt" })
        assertEquals(2, builds)
        // A real input change builds a third entry and keeps the old ones.
        assertEquals("third", restarted.getOrBuild("s1", inputs(settingsHash = "z")) { builds++; "third" })
        assertEquals(exact, restarted.getOrBuild("s1", inputs()) { builds++; "rebuilt" })
        assertEquals(3, builds)
        assertEquals(3, restarted.diskEntryCount())
    }

    @Test
    fun `latest persisted entry reconstructs after restart and respects kind`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        val first = FrozenSystemCache(dir)
        first.getOrBuild("s1", inputs()) { "code system" }
        first.getOrBuild("s1", inputs(pinned = "be terse")) { "code system v2" }

        // Process death: reconstruction reads the last-used entry, not
        // whichever file happens to be newest, and refuses the wrong kind.
        val restarted = FrozenSystemCache(dir)
        assertEquals("code system v2", restarted.latestPersisted("s1", isChat = false))
        assertEquals(null, restarted.latestPersisted("s1", isChat = true))
        assertEquals("code system",
            restarted.persistedByHash("s1", FrozenSystemCache.sha256("code system")))
        assertEquals(null,
            restarted.persistedByHash("s1", FrozenSystemCache.sha256("missing")))
    }

    @Test
    fun `invalidate deletes disk entries for that session only`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        val cache = FrozenSystemCache(dir)
        cache.getOrBuild("s1", inputs()) { "one" }
        cache.getOrBuild("s2", inputs()) { "two" }
        assertEquals(2, cache.diskEntryCount())
        cache.invalidate("s1")
        assertEquals(1, cache.diskEntryCount())
        var builds = 0
        val restarted = FrozenSystemCache(dir)
        assertEquals("rebuilt", restarted.getOrBuild("s1", inputs()) { builds++; "rebuilt" })
        assertEquals("two", restarted.getOrBuild("s2", inputs()) { builds++; "rebuilt" })
        assertEquals(1, builds)
    }

    @Test
    fun `disk eviction bounds sessions entries and total bytes`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        val cache = FrozenSystemCache(dir, maxSessions = 2, maxEntriesPerSession = 2)
        cache.getOrBuild("s1", inputs()) { "one" }
        cache.getOrBuild("s2", inputs()) { "two" }
        dir.walkTopDown().filter { it.isFile && it.parentFile.name == FrozenSystemCache.sha256("s1") }
            .forEach { it.setLastModified(1_000L) }
        cache.getOrBuild("s3", inputs()) { "three" }
        assertEquals(2, cache.diskEntryCount())
        var builds = 0
        val restarted = FrozenSystemCache(dir, maxSessions = 2, maxEntriesPerSession = 2)
        assertEquals("three", restarted.getOrBuild("s3", inputs()) { builds++; "rebuilt" })
        assertEquals("rebuilt", restarted.getOrBuild("s1", inputs()) { builds++; "rebuilt" })
        assertEquals(1, builds)

        // Entries per session: the third distinct input evicts the oldest.
        val entryDir = Files.createTempDirectory("frozen-system-test").toFile()
        val entryCache = FrozenSystemCache(entryDir, maxEntriesPerSession = 2)
        entryCache.getOrBuild("s1", inputs()) { "v1" }
        entryCache.getOrBuild("s1", inputs(pinned = "a")) { "v2" }
        entryDir.walkTopDown().filter { it.isFile }
            .forEach { it.setLastModified(1_000L) }
        entryCache.getOrBuild("s1", inputs(pinned = "b")) { "v3" }
        assertEquals(2, entryCache.diskEntryCount())

        // Total bytes: a tiny cap keeps only the newest entry on disk.
        val byteDir = Files.createTempDirectory("frozen-system-test").toFile()
        val byteCache = FrozenSystemCache(byteDir, maxTotalBytes = 200)
        byteCache.getOrBuild("s1", inputs()) { "x".repeat(100) }
        byteCache.getOrBuild("s2", inputs()) { "y".repeat(100) }
        assertEquals(1, byteCache.diskEntryCount())
    }

    @Test
    fun `oversized entry stays memory only and corrupt entry rebuilds`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        val cache = FrozenSystemCache(dir, maxEntryBytes = 16)
        var builds = 0
        assertEquals("x".repeat(100), cache.getOrBuild("s1", inputs()) { builds++; "x".repeat(100) })
        assertEquals(0, cache.diskEntryCount())
        assertEquals("x".repeat(100), cache.getOrBuild("s1", inputs()) { builds++; "rebuilt" })
        assertEquals(1, builds)

        val corruptDir = Files.createTempDirectory("frozen-system-test").toFile()
        val writer = FrozenSystemCache(corruptDir)
        writer.getOrBuild("s1", inputs()) { "good bytes" }
        val file = corruptDir.walkTopDown().first { it.isFile }
        file.writeText("AH2F1 999 deadbeef\ntampered")
        val restarted = FrozenSystemCache(corruptDir)
        assertEquals("rebuilt", restarted.getOrBuild("s1", inputs()) { "rebuilt" })
        // The rebuilt entry is persisted cleanly for the next restart.
        assertEquals("rebuilt", FrozenSystemCache(corruptDir).getOrBuild("s1", inputs()) { "again" })
    }
}
