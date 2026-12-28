package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ToolSchema
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrozenSystemCacheTest {

    private fun inputs(
        pinned: String = "",
        bodiesHash: String = "",
        settingsHash: String = "a",
        conversationHash: String = "b",
        isChat: Boolean = false,
        templateVersion: String = "",
        worldBookSystemHash: String = "",
    ) = SystemKeyInputs(
        isChat = isChat,
        cavemanInstalled = false, cavemanIntensity = "OFF", cavemanWenyan = false,
        pinnedInstructions = pinned, enabledSkillNames = listOf("b", "a"),
        skillCatalogHash = "c", projectConfigHash = "d", repoMapEnabled = true,
        memoryAllowed = true, workspaceDisplayPath = "/ws", searchDepth = "AUTO",
        imageFrequency = "DEFAULT", conversationHash = conversationHash,
        settingsHash = settingsHash, agentContextEnabled = true,
        bodiesHash = bodiesHash,
        worldBookSystemHash = worldBookSystemHash,
        templateVersion = templateVersion,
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
        // Code text never sees conversationHash (chat agent/instructions),
        // so it must not rebuild; toggling back reuses the first snapshot.
        assertEquals("v1", cache.getOrBuild("s1", inputs(conversationHash = "z")) { builds++; "v$builds" })
        assertEquals("v1", cache.getOrBuild("s1", inputs()) { builds++; "v$builds" })
        assertEquals(3, builds)
    }

    @Test
    fun `kind-irrelevant inputs do not rebuild either kind`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        // Code: search depth, image frequency, conversation hash are
        // chat-only signals; workspace path and memoryAllowed are real.
        cache.getOrBuild("code", inputs()) { builds++; "code-v$builds" }
        assertEquals("code-v1", cache.getOrBuild("code",
            inputs().copy(searchDepth = "DEEP", imageFrequency = "ALWAYS",
                conversationHash = "other")) { builds++; "code-v$builds" })
        assertEquals("code-v2", cache.getOrBuild("code",
            inputs().copy(workspaceDisplayPath = "/other")) { builds++; "code-v$builds" })
        assertEquals("code-v3", cache.getOrBuild("code",
            inputs().copy(memoryAllowed = false)) { builds++; "code-v$builds" })
        // Chat: workspace path and the duplicate memoryAllowed signal
        // (personalization already rides conversationHash) are inert;
        // search depth, image frequency, conversation hash are real.
        cache.getOrBuild("chat", inputs(isChat = true)) { builds++; "chat-v$builds" }
        val chatBuilds = builds
        assertEquals("chat-v$chatBuilds", cache.getOrBuild("chat",
            inputs(isChat = true).copy(workspaceDisplayPath = "/other",
                memoryAllowed = false)) { builds++; "chat-v$builds" })
        assertEquals("chat-v${chatBuilds + 1}", cache.getOrBuild("chat",
            inputs(isChat = true, conversationHash = "z")) { builds++; "chat-v$builds" })
        assertEquals("chat-v${chatBuilds + 2}", cache.getOrBuild("chat",
            inputs(isChat = true).copy(searchDepth = "DEEP")) { builds++; "chat-v$builds" })
        assertEquals("chat-v${chatBuilds + 3}", cache.getOrBuild("chat",
            inputs(isChat = true).copy(imageFrequency = "ALWAYS")) { builds++; "chat-v$builds" })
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
        assertEquals("system[0]", CachePrefixLogger.firstDiff(prev, changedSystem, history + tail))

        val changedTools = CachePrefixLogger.snapshot("# Rules\nstable",
            listOf(tool.copy(description = "read v2")), history + tail)
        assertEquals("tools[0]", CachePrefixLogger.firstDiff(prev, changedTools, history + tail))

        // Previous is a strict prefix: append, no history-change alarm,
        // even though the tail also moved.
        val appended = history + ChatMessage(Role.ASSISTANT, "hello") +
            tail.copy(text = "<harness-context>memory v3</harness-context>")
        val appendedSnap = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), appended)
        assertEquals("append(+1)", CachePrefixLogger.firstDiff(prev, appendedSnap, appended))

        // A mutation inside the overlapping prefix still pinpoints it.
        val mutated = listOf(ChatMessage(Role.USER, "hi edited"),
            ChatMessage(Role.ASSISTANT, "hello")) + tail
        val mutatedSnap = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), mutated)
        assertEquals("msg[0](USER)+msgCount(1->2)", CachePrefixLogger.firstDiff(prev, mutatedSnap, mutated))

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
        assertEquals("tools[0]", CachePrefixLogger.firstDiff(ab, ba, emptyList()))
        val aOnly = CachePrefixLogger.snapshot("sys", listOf(a), emptyList())
        assertEquals("toolsAppend(1->2)", CachePrefixLogger.firstDiff(aOnly, ab, emptyList()))

        // Duplicate and reordered system headings are visible.
        val dup = CachePrefixLogger.snapshot("# A\none\n# A\ntwo", emptyList(), emptyList())
        val dupChanged = CachePrefixLogger.snapshot("# A\none\n# A\nchanged", emptyList(), emptyList())
        assertEquals("system[1]", CachePrefixLogger.firstDiff(dup, dupChanged, emptyList()))
        val ordered = CachePrefixLogger.snapshot("# A\none\n# B\ntwo", emptyList(), emptyList())
        val reordered = CachePrefixLogger.snapshot("# B\ntwo\n# A\none", emptyList(), emptyList())
        assertEquals("system[0]", CachePrefixLogger.firstDiff(ordered, reordered, emptyList()))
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
        assertEquals("append(+1)", CachePrefixLogger.record(session, "# Rules\nstable",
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
        assertEquals("compaction+msg[0](SYSTEM)+msgCount(3->2)", CachePrefixLogger.record(session, "# Rules\nstable",
            emptyList(), compacted, identity = "id1",
            changeLabel = "compaction", supersede = true))
        // The compacted list is now the baseline for the next append.
        assertEquals("append(+1)", CachePrefixLogger.record(session, "# Rules\nstable",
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
        assertEquals("firstRequestNoSnapshot+compaction", CachePrefixLogger.record(session, "# Rules\nstable",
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
        assertEquals("shrink+msg[1](TOOL)", CachePrefixLogger.record(session, "sys", emptyList(), shrunk,
            identity = "id1", changeLabel = CachePrefixLogger.hygieneChangeLabel(history, shrunk)))
        // Image eviction labels the same way.
        val withImage = shrunk[1].copy(imageData = listOf(
            com.androidharness.app.core.ImageData("image/png", "AAAA")))
        val imaged = listOf(shrunk[0], withImage)
        CachePrefixLogger.record(session, "sys", emptyList(), imaged, identity = "id1")
        val stripped = listOf(shrunk[0], withImage.copy(imageData = emptyList()))
        assertEquals("imageEvicted", CachePrefixLogger.hygieneChangeLabel(imaged, stripped))
        assertEquals("imageEvicted+msg[1](TOOL)", CachePrefixLogger.record(session, "sys", emptyList(), stripped,
            identity = "id1", changeLabel = "imageEvicted"))
        // A label cannot turn a pure append into a rewrite alarm.
        assertEquals("append(+1)", CachePrefixLogger.record(session, "sys", emptyList(),
            stripped + ChatMessage(Role.USER, "next"), identity = "id1", changeLabel = "shrink"))
        assertEquals(null, CachePrefixLogger.hygieneChangeLabel(history, history))
        // Size-changing batch: shrink within the shared prefix still labels.
        assertEquals("shrink", CachePrefixLogger.hygieneChangeLabel(
            history + ChatMessage(Role.USER, "tail"), shrunk))
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `composite diff names every changed element capped at six`() {
        val a = ToolSchema("a_tool", "a", buildJsonObject { })
        val b = ToolSchema("b_tool", "b", buildJsonObject { })
        val hashes = CacheDiagnostics.RequestHashes(
            "a".repeat(16), "b".repeat(16), "c".repeat(16))
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"))
        val prev = CachePrefixLogger.snapshot(
            "# A\none\n# B\ntwo\n", listOf(a), history, hashes = hashes)
        assertEquals("a".repeat(16), prev.paramsHash)
        assertEquals("b".repeat(16), prev.keyHash)
        assertEquals("c".repeat(16), prev.stripHash)

        // Pure section growth and pure tool shrink get numeric labels.
        val sectionGrown = CachePrefixLogger.snapshot(
            "# A\none\n# B\ntwo\n# C\nthree\n", listOf(a), history, hashes = hashes)
        assertEquals("systemCount(2->3)",
            CachePrefixLogger.firstDiff(prev, sectionGrown, history))
        val ab = CachePrefixLogger.snapshot("sys", listOf(a, b), history)
        val aOnly = CachePrefixLogger.snapshot("sys", listOf(a), history)
        assertEquals("tools[1]", CachePrefixLogger.firstDiff(ab, aOnly, history))

        // Params, key, and strip diff beside an append, in wire order.
        val appended = history + ChatMessage(Role.USER, "again")
        val rekeyed = CachePrefixLogger.snapshot(
            "# A\none\n# B\ntwo\n", listOf(a), appended,
            hashes = CacheDiagnostics.RequestHashes(
                "d".repeat(16), "e".repeat(16), "f".repeat(16)))
        assertEquals("append(+1)+params+key+strip",
            CachePrefixLogger.firstDiff(prev, rekeyed, appended))

        // Everything at once caps at six: wrapper-free here, so the
        // earliest prefix mutations plus params, key, and strip stay, and the
        // secondary counts drop.
        val everything = CachePrefixLogger.snapshot(
            "# A\nchanged\n# B\ntwo\n# C\nthree", listOf(b),
            listOf(ChatMessage(Role.USER, "hi edited")),
            hashes = CacheDiagnostics.RequestHashes(
                "d".repeat(16), "e".repeat(16), "f".repeat(16)))
        assertEquals("system[0]+tools[0]+msg[0](USER)+params+key+strip",
            CachePrefixLogger.firstDiff(prev, everything,
                listOf(ChatMessage(Role.USER, "hi edited"))))
    }

    @Test
    fun `prepare is read only and commit is idempotent`() {
        val session = "prepare-commit-session"
        CachePrefixLogger.clearSession(session)
        val history = listOf(ChatMessage(Role.USER, "hi"))
        val first = CachePrefixLogger.prepare(session, "sys", emptyList(), history, identity = "id1")
        assertEquals("firstRequestNewChat", first.label)
        // Nothing advanced: no last diff, and preparing again agrees.
        assertNull(CachePrefixLogger.lastFirstDiff(session))
        assertEquals(first.label,
            CachePrefixLogger.prepare(session, "sys", emptyList(), history, identity = "id1").label)
        assertEquals(first.label, CachePrefixLogger.commit(first))
        assertEquals(first.label, CachePrefixLogger.lastFirstDiff(session))
        // A second commit of the same Pending advances nothing.
        assertEquals(first.label, CachePrefixLogger.commit(first))

        val next = history + ChatMessage(Role.ASSISTANT, "hello")
        val second = CachePrefixLogger.prepare(session, "sys", emptyList(), next, identity = "id1")
        assertEquals("append(+1)", second.label)
        assertEquals("append(+1)", CachePrefixLogger.commit(second))
        // Re-committing the older Pending cannot roll the slot back.
        assertEquals(first.label, CachePrefixLogger.commit(first))
        assertEquals("append(+1)", CachePrefixLogger.lastFirstDiff(session))
        assertEquals("none",
            CachePrefixLogger.prepare(session, "sys", emptyList(), next, identity = "id1").label)

        // A dropped Pending never becomes the baseline.
        val dropped = next + ChatMessage(Role.USER, "again")
        assertEquals("append(+1)",
            CachePrefixLogger.prepare(session, "sys", emptyList(), dropped, identity = "id1").label)
        assertEquals("append(+1)",
            CachePrefixLogger.prepare(session, "sys", emptyList(), dropped, identity = "id1").label)
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `keepalive prepare and commit stay isolated from main`() {
        val session = "prepare-keepalive-session"
        CachePrefixLogger.clearSession(session)
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"))
        CachePrefixLogger.record(session, "sys", emptyList(), history, identity = "id1")
        val mainLabel = CachePrefixLogger.lastFirstDiff(session)
        // An uncommitted main Pending is not the keepalive baseline:
        // the ping still diffs clean against the committed main prefix.
        val pendingMain = CachePrefixLogger.prepare(
            session, "sys", emptyList(), history + ChatMessage(Role.USER, "again"), identity = "id1")
        assertEquals("append(+1)", pendingMain.label)
        val ping = history + ChatMessage(Role.USER, "Cache keepalive. Reply OK.", ephemeral = true)
        val pendingPing = CachePrefixLogger.prepare(
            session, "sys", emptyList(), ping, identity = "id1", kind = "keepalive")
        assertEquals("none", pendingPing.label)
        assertNull(CachePrefixLogger.lastFirstDiff(session, "keepalive"))
        assertEquals("none", CachePrefixLogger.commit(pendingPing))
        assertEquals("none", CachePrefixLogger.commit(pendingPing))
        // Main slot, count, and last diff are untouched by the ping.
        assertEquals(mainLabel, CachePrefixLogger.lastFirstDiff(session))
        assertEquals("none", CachePrefixLogger.lastFirstDiff(session, "keepalive"))
        assertEquals("append(+1)", CachePrefixLogger.commit(pendingMain))
        assertEquals("none", CachePrefixLogger.prepare(
            session, "sys", emptyList(), history + ChatMessage(Role.USER, "again"),
            identity = "id1").label)
        CachePrefixLogger.clearSession(session)
    }

    @Test
    fun `persisted snapshot carries request hashes and legacy rows suppress them`() {
        val hashes = CacheDiagnostics.RequestHashes(
            "a".repeat(16), "b".repeat(16), "c".repeat(16))
        val history = listOf(ChatMessage(Role.USER, "hi"), ChatMessage(Role.ASSISTANT, "hello"))
        val snap = CachePrefixLogger.snapshot(
            "# Rules\nstable", emptyList(), history, identity = "id1", hashes = hashes)
        val line = CachePrefixLogger.encodePersisted("0123456789abcdef", snap)
        assertEquals(14, line.split("\t").size)
        val (sessionHash, decoded) = CachePrefixLogger.decodePersisted(line)!!
        assertEquals("0123456789abcdef", sessionHash)
        assertEquals(hashes, decoded.requestHashes)
        assertEquals(snap.messageHashes, decoded.messageHashes)
        assertEquals("none", CachePrefixLogger.firstDiff(decoded, snap, history))

        // Legacy 7-column row: exact prefix hashes, unknown request
        // hashes, so the first hashed request invents no params, key,
        // or strip change against it.
        val legacyLine = line.split("\t").take(7).joinToString("\t")
        assertEquals(7, legacyLine.split("\t").size)
        val legacy = CachePrefixLogger.decodePersisted(legacyLine)!!.second
        assertEquals(CacheDiagnostics.RequestHashes(), legacy.requestHashes)
        assertEquals("none", CachePrefixLogger.firstDiff(legacy, snap, history))
        assertEquals("firstRequestRestart+none",
            CachePrefixLogger.firstRequestLabel(legacy, snap, history))

        // A raw value in the eighth column reads as unknown, never stored.
        val rawLine = legacyLine + "\traw-session-id,also-raw,strip"
        assertEquals(CacheDiagnostics.RequestHashes(),
            CachePrefixLogger.decodePersisted(rawLine)!!.second.requestHashes)
        // Older or malformed rows still drop.
        assertNull(CachePrefixLogger.decodePersisted("a\tb\tc"))
        assertNull(CachePrefixLogger.decodePersisted(
            "not-a-hash" + line.substringAfter("\t").let { "\t$it" }))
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
        assertEquals("firstRequestRestart+none",
            CachePrefixLogger.firstRequestLabel(persisted, current, history))
        // Chat to Responses switch: provider switch even with same prefix.
        val chatIdentity = CachePrefixLogger.snapshot("# Rules\nstable", emptyList(), history,
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1")
            .copy(sections = current.sections.map { "" to it.second })
        assertEquals("firstRequestProviderSwitch+none",
            CachePrefixLogger.firstRequestLabel(chatIdentity, current, history))
        // Prefix changed while app was gone.
        val changed = CachePrefixLogger.snapshot("# Rules\nchanged", emptyList(), history, identity)
        assertEquals("firstRequestPrefixChanged+system[0]",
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
        // Snapshot hashes are truncated to 16 hex chars.
        assertEquals("code system", restarted.persistedByHashPrefix(
            "s1", FrozenSystemCache.sha256("code system").take(16)))
        assertEquals(null, restarted.persistedByHashPrefix("s1", "not-hex"))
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
        val cache = FrozenSystemCache(dir, maxSessions = 2, maxDiskSessions = 2, maxEntriesPerSession = 2)
        cache.getOrBuild("s1", inputs()) { "one" }
        cache.getOrBuild("s2", inputs()) { "two" }
        dir.walkTopDown().filter { it.isFile && it.parentFile.name == FrozenSystemCache.sha256("s1") }
            .forEach { it.setLastModified(1_000L) }
        cache.getOrBuild("s3", inputs()) { "three" }
        assertEquals(2, cache.diskEntryCount())
        var builds = 0
        val restarted = FrozenSystemCache(dir, maxSessions = 2, maxDiskSessions = 2, maxEntriesPerSession = 2)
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
    fun `global eviction protects active session last used over inactive newer`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        // Inactive session written by a previous process instance.
        FrozenSystemCache(dir, maxSessions = 2, maxDiskSessions = 2).getOrBuild("inactive", inputs()) { "inactive" }
        val cache = FrozenSystemCache(dir, maxSessions = 2, maxDiskSessions = 2)
        // Active session served from disk (pinned in this process),
        // then backdated so plain LRU would evict it first.
        assertEquals("active", cache.getOrBuild("active", inputs()) { "active" })
        dir.walkTopDown()
            .filter { it.isFile && it.parentFile.name == FrozenSystemCache.sha256("active") }
            .forEach { it.setLastModified(1_000L) }
        // Third session forces global session eviction: the inactive
        // session goes, even though the active one is older on disk.
        cache.getOrBuild("newest", inputs()) { "newest" }
        assertEquals(2, cache.diskEntryCount())
        var builds = 0
        val restarted = FrozenSystemCache(dir, maxSessions = 2, maxDiskSessions = 2)
        assertEquals("active", restarted.getOrBuild("active", inputs()) { builds++; "rebuilt" })
        assertEquals("newest", restarted.getOrBuild("newest", inputs()) { builds++; "rebuilt" })
        assertEquals(0, builds)

        // Total-bytes bound: same ranking. Inactive last-used is
        // newer, active last-used is older; the byte cap evicts the
        // inactive entry first.
        val byteDir = Files.createTempDirectory("frozen-system-test").toFile()
        FrozenSystemCache(byteDir, maxTotalBytes = 400)
            .getOrBuild("inactive", inputs()) { "i".repeat(100) }
        val byteCache = FrozenSystemCache(byteDir, maxTotalBytes = 400)
        // Cap holds two ~175-byte entries; the third write forces
        // exactly one eviction.
        byteCache.getOrBuild("active", inputs()) { "a".repeat(100) }
        byteDir.walkTopDown()
            .filter { it.isFile && it.parentFile.name == FrozenSystemCache.sha256("active") }
            .forEach { it.setLastModified(1_000L) }
        byteCache.getOrBuild("newest", inputs()) { "n".repeat(100) }
        val survivors = FrozenSystemCache(byteDir, maxTotalBytes = 400)
        var byteBuilds = 0
        assertEquals("a".repeat(100),
            survivors.getOrBuild("active", inputs()) { byteBuilds++; "rebuilt" })
        assertEquals(0, byteBuilds)
    }

    @Test
    fun `serve recency protects last used after restart and disk sessions decouple`() = runBlocking {
        // Entry mtime ancient, last-used record fresh (served from
        // memory all day, then process died): byte-cap eviction must
        // use serve recency, not first-write time.
        val dir = Files.createTempDirectory("frozen-system-test").toFile()
        FrozenSystemCache(dir, maxTotalBytes = 400)
            .getOrBuild("stale", inputs()) { "s".repeat(100) }
        FrozenSystemCache(dir, maxTotalBytes = 400)
            .getOrBuild("main", inputs()) { "m".repeat(100) }
        val mainDir = File(dir, FrozenSystemCache.sha256("main"))
        val staleDir = File(dir, FrozenSystemCache.sha256("stale"))
        mainDir.listFiles()?.filter { it.name.endsWith(".frozen") }
            ?.forEach { it.setLastModified(1_000L) }
        staleDir.listFiles()?.forEach { it.setLastModified(2_000L) }
        // Third write in a fresh process forces one eviction; both
        // are inactive last-used, so recency decides: stale goes.
        FrozenSystemCache(dir, maxTotalBytes = 400)
            .getOrBuild("newest", inputs()) { "n".repeat(100) }
        var builds = 0
        val restarted = FrozenSystemCache(dir, maxTotalBytes = 400)
        assertEquals("m".repeat(100),
            restarted.getOrBuild("main", inputs()) { builds++; "rebuilt" })
        assertEquals(0, builds)

        // Disk session bound is not the memory bound: more sessions
        // than maxSessions survive on disk under the byte cap.
        val manyDir = Files.createTempDirectory("frozen-system-test").toFile()
        val many = FrozenSystemCache(manyDir, maxSessions = 2, maxDiskSessions = 10)
        repeat(4) { i -> many.getOrBuild("s$i", inputs()) { "v$i" } }
        assertEquals(4, many.diskEntryCount())

        // Pin files count toward total bytes: a large pin cannot
        // push disk past the cap, and it yields before a last-used
        // entry does.
        val pinDir = Files.createTempDirectory("frozen-system-test").toFile()
        val pinCache = FrozenSystemCache(pinDir, maxTotalBytes = 400)
        pinCache.getOrBuild("main", inputs()) { "m".repeat(100) }
        pinCache.pinText("main", "anchor", "p".repeat(300))
        val frozenBytes = pinDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".frozen") }
            .sumOf { it.length() }
        assertTrue(frozenBytes <= 400)
        assertEquals(1, pinCache.diskEntryCount())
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
        val file = corruptDir.walkTopDown().first { it.isFile && it.name.endsWith(".frozen") }
        file.writeText("AH2F1 999 deadbeef\ntampered")
        val restarted = FrozenSystemCache(corruptDir)
        assertEquals("rebuilt", restarted.getOrBuild("s1", inputs()) { "rebuilt" })
        // The rebuilt entry is persisted cleanly for the next restart.
        assertEquals("rebuilt", FrozenSystemCache(corruptDir).getOrBuild("s1", inputs()) { "again" })
    }
    @Test
    fun `body edit defers in session and copy session clones exact bytes`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-copy").toFile()
        val cache = FrozenSystemCache(dir)
        assertEquals("one", cache.getOrBuild("s1", inputs(bodiesHash = "h1")) { "one" })
        // Volatile-only change (file bodies) defers: pinned bytes keep the
        // provider prefix and routing key stable mid-session.
        assertEquals("one", cache.getOrBuild("s1", inputs(bodiesHash = "h2")) { "two" })
        // Intentional change still rebuilds and repins.
        assertEquals("two", cache.getOrBuild("s1", inputs(bodiesHash = "h2", pinned = "x")) { "two" })
        assertEquals("two", cache.getOrBuild("s1", inputs(bodiesHash = "h3", pinned = "x")) { "three" })
        assertTrue(cache.copySession("s1", "s2"))
        val restarted = FrozenSystemCache(dir)
        // Copy clones the last-used record too: the pinned rebuild was last.
        assertEquals("two", restarted.latestPersisted("s2", isChat = false))
        assertEquals("one", restarted.getOrBuild("s2", inputs(bodiesHash = "h1")) { "rebuilt" })
        // Using h1 makes it the most recently used entry.
        assertEquals("one", restarted.latestPersisted("s2", isChat = false))
    }

    @Test
    fun `volatile and template change while away defer across restart`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-restart-defer").toFile()
        val first = FrozenSystemCache(dir)
        assertEquals("one", first.getOrBuild("s1",
            inputs(bodiesHash = "h1", templateVersion = "2")) { "one" })
        // Process death, then a volatile-only change (repo map empty,
        // guide not loaded, AGENTS edited): the persisted non-volatile
        // key matches, so the exact last-used bytes serve instead of
        // rebuilding the head and dropping a system section.
        val restarted = FrozenSystemCache(dir)
        var builds = 0
        assertEquals("one", restarted.getOrBuild("s1",
            inputs(bodiesHash = "h2", templateVersion = "2")
                .copy(projectConfigHash = "edited",
                    skillCatalogHash = "changed",
                    enabledSkillNames = listOf("new-skill"),
                    cavemanInstalled = true)) { builds++; "two" })
        assertEquals(0, builds)
        // An app update that changes the prompt template defers for
        // the existing session, keeping bytes and routing stable.
        assertEquals("one", restarted.getOrBuild("s1",
            inputs(bodiesHash = "h2", templateVersion = "3")) { builds++; "three" })
        assertEquals(0, builds)
        // Code-irrelevant search and image settings also defer.
        assertEquals("one", restarted.getOrBuild("s1",
            inputs(bodiesHash = "h2", templateVersion = "3")
                .copy(searchDepth = "DEEP", imageFrequency = "ALWAYS")) { builds++; "three" })
        assertEquals(0, builds)
        // An intentional input change rebuilds after restart and
        // adopts the new template once.
        val restartedAgain = FrozenSystemCache(dir)
        assertEquals("four", restartedAgain.getOrBuild("s1",
            inputs(bodiesHash = "h2", pinned = "x", templateVersion = "3")) { "four" })
    }


    @Test
    fun `caveman style toggles while uninstalled and install transition defer`() = runBlocking {
        // settingsHash values mirror PrefixSettings.hashInput:
        // uninstalled style canonicalizes to the OFF hash ("a" in
        // the inputs helper), installed FULL hashes differently.
        val dir = Files.createTempDirectory("frozen-caveman").toFile()
        val cache = FrozenSystemCache(dir)
        var builds = 0
        assertEquals("one", cache.getOrBuild("s1", inputs()) { builds++; "one" })
        // Flipping intensity/wenyan before installing is
        // byte-neutral and must not rebuild (or drag volatile
        // bodies in with a rebuild).
        assertEquals("one", cache.getOrBuild("s1",
            inputs(bodiesHash = "moved").copy(
                cavemanIntensity = "FULL", cavemanWenyan = true)) { builds++; "two" })
        assertEquals(1, builds)
        // Installing defers: warm bytes keep serving, style adopts
        // at the next fold or intentional rebuild.
        val installed = inputs().copy(
            cavemanInstalled = true, cavemanIntensity = "FULL",
            cavemanWenyan = true, settingsHash = "full")
        assertEquals("one", cache.getOrBuild("s1", installed) { builds++; "two" })
        assertEquals(1, builds)
        // A style toggle while installed on both sides is
        // intentional and rebuilds.
        assertEquals("two", cache.getOrBuild("s1",
            installed.copy(cavemanIntensity = "LITE", settingsHash = "lite")) {
            builds++; "two" })
        assertEquals(2, builds)
        // Uninstalling while the process was dead defers across
        // restart instead of rebuilding the warm head.
        val restarted = FrozenSystemCache(dir)
        assertEquals("two", restarted.getOrBuild("s1",
            inputs().copy(cavemanIntensity = "LITE")) { builds++; "three" })
        assertEquals(2, builds)
        // Reinstalling while away defers the same way; a style
        // toggle after that, installed on both sides, rebuilds.
        val restartedAgain = FrozenSystemCache(dir)
        assertEquals("two", restartedAgain.getOrBuild("s1",
            installed.copy(cavemanIntensity = "ULTRA", settingsHash = "ultra")) {
            builds++; "three" })
        assertEquals(2, builds)
        assertEquals("three", restartedAgain.getOrBuild("s1", installed) {
            builds++; "three" })
        assertEquals(3, builds)
    }

    @Test
    fun `plugin inventory change defers in existing chat and adopts in new chat`() = runBlocking {
        // The enabled-plugin section rides projectConfigHash (volatile)
        // and the template version: enabling a plugin mid-chat must not
        // rewrite a warm prefix, while a new chat builds with it.
        val cache = FrozenSystemCache()
        var builds = 0
        val before = inputs(templateVersion = "3")
        assertEquals("no plugins section",
            cache.getOrBuild("s1", before) { builds++; "no plugins section" })
        val after = before.copy(projectConfigHash = "with-plugins", templateVersion = "4")
        assertEquals("no plugins section",
            cache.getOrBuild("s1", after) { builds++; "plugins section" })
        assertEquals(1, builds)
        assertEquals("plugins section",
            cache.getOrBuild("s2", after) { builds++; "plugins section" })
        assertEquals(2, builds)
    }

    @Test
    fun `fold mark adopts pending template and volatile on next build`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-fold-adopt").toFile()
        val cache = FrozenSystemCache(dir)
        var builds = 0
        assertEquals("old template", cache.getOrBuild("s1",
            inputs(bodiesHash = "h1", templateVersion = "3")) { builds++; "old template" })
        // App update while warm: template + bodies defer, no rebuild.
        val updated = inputs(bodiesHash = "h2", templateVersion = "4")
        assertEquals("old template", cache.getOrBuild("s1", updated) { builds++; "new template" })
        assertEquals(1, builds)
        // Compaction fold: history rewrote and is short, so the next
        // build adopts instead of deferring to a later incidental
        // non-volatile rebuild at full warm size.
        cache.markFoldAdoption("s1")
        assertEquals("new template", cache.getOrBuild("s1", updated) { builds++; "new template" })
        assertEquals(2, builds)
        // Adoption repins and overwrites the persisted entry under the
        // same non-volatile key: a restart serves the new bytes.
        assertEquals("new template", cache.getOrBuild("s1", updated) { builds++; "third" })
        assertEquals(2, builds)
        assertEquals("new template",
            FrozenSystemCache(dir).getOrBuild("s1", updated) { builds++; "third" })
        assertEquals(2, builds)
    }

    @Test
    fun `fold mark with nothing pending serves pinned bytes without rebuild`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        assertEquals("one", cache.getOrBuild("s1", inputs(templateVersion = "4")) { builds++; "one" })
        cache.markFoldAdoption("s1")
        assertEquals("one", cache.getOrBuild("s1", inputs(templateVersion = "4")) { builds++; "two" })
        assertEquals(1, builds)
        // The mark cleared: a later volatile change defers again.
        assertEquals("one", cache.getOrBuild("s1",
            inputs(bodiesHash = "h2", templateVersion = "4")) { builds++; "two" })
        assertEquals(1, builds)
    }

    @Test
    fun `fold mark is per session and lost mark only resumes deferral`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-fold-session").toFile()
        val cache = FrozenSystemCache(dir)
        var builds = 0
        cache.getOrBuild("s1", inputs(templateVersion = "3")) { builds++; "s1 old" }
        cache.getOrBuild("s2", inputs(templateVersion = "3")) { builds++; "s2 old" }
        cache.markFoldAdoption("s1")
        assertEquals("s2 old", cache.getOrBuild("s2", inputs(templateVersion = "4")) { builds++; "s2 new" })
        // Process death before the marked session's next turn: the
        // memory-only mark is gone and deferral resumes safely.
        val restarted = FrozenSystemCache(dir)
        assertEquals("s1 old", restarted.getOrBuild("s1", inputs(templateVersion = "4")) { builds++; "s1 new" })
        restarted.markFoldAdoption("s1")
        assertEquals("s1 new", restarted.getOrBuild("s1", inputs(templateVersion = "4")) { builds++; "s1 new" })
    }

    @Test
    fun `persisted main identity survives memory reset`() {
        val dir = Files.createTempDirectory("cache-prefix-main").toFile()
        CachePrefixLogger.resetMemoryForTest()
        CachePrefixLogger.init(dir)
        val session = "persisted-main-session"
        CachePrefixLogger.clearSession(session)
        val history = listOf(ChatMessage(Role.USER, "hi"))
        CachePrefixLogger.record(session, "# Rules\nstable", emptyList(), history,
            identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1")
        val before = CachePrefixLogger.persistedMain(session)
        assertEquals(
            CachePrefixLogger.identityHash(
                "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1"),
            before?.identityHash)
        assertEquals(16, before?.systemHash?.length)
        CachePrefixLogger.resetMemoryForTest()
        CachePrefixLogger.init(dir)
        assertEquals(before, CachePrefixLogger.persistedMain(session))
        CachePrefixLogger.clearSession(session)
        CachePrefixLogger.resetMemoryForTest()
    }

    @Test
    fun `worldbook rename defers in existing chat and adopts in new chat`() = runBlocking {
        // A load/import rename of always-active system entries changes
        // only worldBookSystemHash (volatile): the existing chat keeps
        // byte-identical frozen bytes in-process and across restart,
        // a new chat builds with the renamed heading, and an
        // intentional input change adopts it once, batched.
        val dir = Files.createTempDirectory("frozen-worldbook-rename").toFile()
        val cache = FrozenSystemCache(dir)
        var builds = 0
        assertEquals("## High Priority\nbody",
            cache.getOrBuild("s1", inputs(worldBookSystemHash = "old")) {
                builds++; "## High Priority\nbody" })
        assertEquals("## High Priority\nbody",
            cache.getOrBuild("s1", inputs(worldBookSystemHash = "renamed")) {
                builds++; "## Look Up Reference Data First\nbody" })
        assertEquals(1, builds)
        val restarted = FrozenSystemCache(dir)
        assertEquals("## High Priority\nbody",
            restarted.getOrBuild("s1", inputs(worldBookSystemHash = "renamed")) {
                builds++; "## Look Up Reference Data First\nbody" })
        assertEquals(1, builds)
        assertEquals("## Look Up Reference Data First\nbody",
            restarted.getOrBuild("s2", inputs(worldBookSystemHash = "renamed")) {
                builds++; "## Look Up Reference Data First\nbody" })
        assertEquals("## Look Up Reference Data First\nbody",
            restarted.getOrBuild("s1",
                inputs(worldBookSystemHash = "renamed", pinned = "x")) {
                builds++; "## Look Up Reference Data First\nbody" })
    }

    @Test
    fun `pinned ephemeral text first wins across restart copy and invalidate`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-pin").toFile()
        val cache = FrozenSystemCache(dir)
        val key = "wb-ephemeral|ASSISTANT|1|entry-a"
        assertEquals("## High Priority\nbody", cache.pinText("s1", key, "## High Priority\nbody"))
        // Rename lands mid-chat: anchored bytes do not change.
        assertEquals("## High Priority\nbody",
            cache.pinText("s1", key, "## Look Up Reference Data First\nbody"))
        // A different entry set is a different insertion and pins fresh.
        assertEquals("other", cache.pinText("s1", "wb-ephemeral|ASSISTANT|1|entry-b", "other"))
        // New chat pins current text.
        assertEquals("## Look Up Reference Data First\nbody",
            cache.pinText("s2", key, "## Look Up Reference Data First\nbody"))
        // Restart: persisted pin wins over renamed text.
        val restarted = FrozenSystemCache(dir)
        assertEquals("## High Priority\nbody",
            restarted.pinText("s1", key, "## Look Up Reference Data First\nbody"))
        // Fork/copy clones pins; session deletion drops them.
        assertTrue(restarted.copySession("s1", "s3"))
        assertEquals("## High Priority\nbody",
            FrozenSystemCache(dir).pinText("s3", key, "renamed"))
        restarted.invalidate("s1")
        assertEquals("renamed", restarted.pinText("s1", key, "renamed"))
    }

    @Test
    fun `rebuild attribution names changed non-volatile fields`() = runBlocking {
        val cache = FrozenSystemCache()
        cache.getOrBuild("s1", inputs()) { "v1" }
        assertEquals(listOf("initial"), cache.lastRebuildFields("s1"))
        cache.getOrBuild("s1", inputs(settingsHash = "z", pinned = "be terse")) { "v2" }
        assertEquals(
            listOf("pinnedInstructions", "settingsHash"),
            cache.lastRebuildFields("s1"))
        // Serve without rebuild clears the attribution.
        cache.getOrBuild("s1", inputs(settingsHash = "z", pinned = "be terse")) { "v3" }
        assertNull(cache.lastRebuildFields("s1"))
        // Volatile-only change defers and does not attribute.
        cache.getOrBuild(
            "s1", inputs(settingsHash = "z", pinned = "be terse", bodiesHash = "new")) { "v4" }
        assertNull(cache.lastRebuildFields("s1"))
    }

    @Test
    fun `rebuild attribution survives restart via last-used field hashes`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-attr").toFile()
        try {
            FrozenSystemCache(dir).getOrBuild("s1", inputs()) { "v1" }
            // Process death: fresh cache, one non-volatile field moved.
            val restarted = FrozenSystemCache(dir)
            // settingsHash is non-volatile for code; conversationHash
            // is kind-irrelevant there and must not rebuild.
            assertEquals("v2", restarted.getOrBuild(
                "s1", inputs(settingsHash = "z")) { "v2" })
            assertEquals(listOf("settingsHash"), restarted.lastRebuildFields("s1"))
            // The persisted record carries hashes, never raw values.
            val record = dir.walkTopDown()
                .first { it.name == "last-used-code.txt" }.readText()
            assertTrue(record.contains("fields:"))
            assertTrue(record.contains("settingsHash="))
            assertTrue(!record.contains("/ws"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `fold adoption attribution names adopted volatile fields`() = runBlocking {
        // Device shape: section count 5->6 at a fold, reported as
        // systemKeyChanged=unknownLegacy because attribution hashed
        // only non-volatile fields and compared latest-served
        // inputs (already advanced past the volatile diff).
        val cache = FrozenSystemCache()
        cache.getOrBuild("s1", inputs(bodiesHash = "h1", templateVersion = "3")) { "old" }
        val updated = inputs(bodiesHash = "h2", templateVersion = "4",
            worldBookSystemHash = "wb2")
        assertEquals("old", cache.getOrBuild("s1", updated) { "new" })
        cache.markFoldAdoption("s1")
        assertEquals("new", cache.getOrBuild("s1", updated) { "new" })
        assertEquals(
            listOf("worldBookSystemHash", "bodiesHash", "templateVersion"),
            cache.lastRebuildFields("s1"))
    }

    @Test
    fun `fold adoption after restart names volatile fields via origin record`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-attr-fold").toFile()
        try {
            FrozenSystemCache(dir).getOrBuild(
                "s1", inputs(bodiesHash = "h1", templateVersion = "3")) { "old" }
            val updated = inputs(bodiesHash = "h2", templateVersion = "4")
            // Restart deferral serves old bytes; origin hashes in the
            // record must survive that serve for later attribution.
            val restarted = FrozenSystemCache(dir)
            assertEquals("old", restarted.getOrBuild("s1", updated) { "new" })
            val restartedAgain = FrozenSystemCache(dir)
            restartedAgain.markFoldAdoption("s1")
            assertEquals("new", restartedAgain.getOrBuild("s1", updated) { "new" })
            assertEquals(
                listOf("bodiesHash", "templateVersion"),
                restartedAgain.lastRebuildFields("s1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `rebuild with identical inputs names missing entry not unknownLegacy`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-attr-missing").toFile()
        try {
            FrozenSystemCache(dir).getOrBuild("s1", inputs()) { "v1" }
            // Entry evicted/corrupt while the record survives:
            // identical inputs rebuild, attribution says so.
            dir.walkTopDown().filter { it.name.endsWith(".frozen") }
                .forEach { it.delete() }
            val restarted = FrozenSystemCache(dir)
            assertEquals("v2", restarted.getOrBuild("s1", inputs()) { "v2" })
            assertEquals(listOf("entryMissing"), restarted.lastRebuildFields("s1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // Legacy on-disk state: entry under a pre-canonical full-input key
    // (unknown filename), optionally with last-used records rewritten
    // to name it. Returns the session dir.
    private fun legacyEntry(dir: File, sessionId: String): File {
        val session = File(dir, FrozenSystemCache.sha256(sessionId))
        val entry = session.listFiles()!!.single { it.name.endsWith(".frozen") }
        val legacyName = "a".repeat(64) + ".frozen"
        check(entry.renameTo(File(session, legacyName)))
        session.listFiles()!!.filter { it.name.startsWith("last-used") }.forEach { record ->
            val parts = record.readText().trim().split(' ')
            record.writeText(
                (listOf("a".repeat(64)) + parts.drop(1)).joinToString(" ") + "\n")
        }
        return session
    }

    @Test
    fun `missing last used record defers over sole legacy entry after restart`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-no-last-used").toFile()
        assertEquals("one", FrozenSystemCache(dir)
            .getOrBuild("s1", inputs(bodiesHash = "h1")) { "one" })
        val session = legacyEntry(dir, "s1")
        // Legacy session predating last-used records (or record lost):
        // the sole surviving entry is the last served bytes, so a
        // volatile-only change after restart must not rebuild over it.
        session.listFiles()!!.filter { it.name.startsWith("last-used") }
            .forEach { it.delete() }
        var builds = 0
        assertEquals("one", FrozenSystemCache(dir)
            .getOrBuild("s1", inputs(bodiesHash = "h2")) { builds++; "two" })
        assertEquals(0, builds)
    }

    @Test
    fun `corrupt kind record does not shadow valid legacy record`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-corrupt-last-used").toFile()
        assertEquals("one", FrozenSystemCache(dir)
            .getOrBuild("s1", inputs(bodiesHash = "h1")) { "one" })
        val session = legacyEntry(dir, "s1")
        // Valid legacy record behind a torn kind-specific record.
        File(session, "last-used-code.txt").copyTo(File(session, "last-used.txt"))
        File(session, "last-used-code.txt").writeText("torn")
        var builds = 0
        assertEquals("one", FrozenSystemCache(dir)
            .getOrBuild("s1", inputs(bodiesHash = "h2")) { builds++; "two" })
        assertEquals(0, builds)
    }

    @Test
    fun `legacy other kind record defers over sole entry of this kind`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-legacy-kind").toFile()
        val cache = FrozenSystemCache(dir)
        assertEquals("code one", cache.getOrBuild("s1", inputs()) { "code one" })
        assertEquals("chat one", cache.getOrBuild("s2", inputs(isChat = true)) { "chat one" })
        // s1 legacy state: single last-used.txt naming the code entry,
        // plus the chat entry copied in under its own key.
        val s1 = File(dir, FrozenSystemCache.sha256("s1"))
        val s2 = File(dir, FrozenSystemCache.sha256("s2"))
        val codeRecord = File(s1, "last-used-code.txt").readText()
        s1.listFiles()!!.filter { it.name.startsWith("last-used") }.forEach { it.delete() }
        File(s1, "last-used.txt").writeText(codeRecord)
        s2.listFiles()!!.single { it.name.endsWith(".frozen") }
            .copyTo(File(s1, "b".repeat(64) + ".frozen"))
        var builds = 0
        assertEquals("chat one", FrozenSystemCache(dir).getOrBuild(
            "s1", inputs(isChat = true, bodiesHash = "h2")) { builds++; "chat two" })
        assertEquals(0, builds)
    }

    @Test
    fun `evicted last used entry rebuilds instead of serving sole survivor`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-evicted-last-used").toFile()
        val cache = FrozenSystemCache(dir)
        assertEquals("one", cache.getOrBuild("s1", inputs()) { "one" })
        assertEquals("other", cache.getOrBuild("s2", inputs(pinned = "x")) { "other" })
        // Last-used entry evicted; sole survivor is a different
        // setting's entry and must not be served for these inputs.
        val s1 = File(dir, FrozenSystemCache.sha256("s1"))
        val s2 = File(dir, FrozenSystemCache.sha256("s2"))
        s1.listFiles()!!.filter { it.name.endsWith(".frozen") }.forEach { it.delete() }
        s2.listFiles()!!.single { it.name.endsWith(".frozen") }
            .copyTo(File(s1, "c".repeat(64) + ".frozen"))
        assertEquals("rebuilt", FrozenSystemCache(dir)
            .getOrBuild("s1", inputs(bodiesHash = "h2")) { "rebuilt" })
    }

    @Test
    fun `new section appends at end instead of shifting existing order`() = runBlocking {
        // Device: sections 5->6 diverged at system[0], 586k cold.
        // A section appearing mid-prompt must not move existing
        // sections; previous bytes stay a prefix of the rebuild.
        val before = "preamble\n\n# Rules\nr\n\n# Memory\nm\n"
        val built = "preamble\n\n# Rules\nr\n\n# Catalog\nc\n\n# Memory\nm\n"
        val cache = FrozenSystemCache()
        assertEquals(before, cache.getOrBuild("s1", inputs()) { before })
        val rebuilt = cache.getOrBuild("s1", inputs(pinned = "x")) { built }
        assertEquals(before + "\n# Catalog\nc\n", rebuilt)
        assertTrue(rebuilt.startsWith(before))
        // Pure function: same order is byte-exact, removal drops out,
        // builder reordering existing sections is undone.
        assertEquals(built, FrozenSystemCache.appendOnlySections(built, built))
        assertEquals(before, FrozenSystemCache.appendOnlySections(built, before))
        assertEquals(before, FrozenSystemCache.appendOnlySections(before,
            "preamble\n\n# Memory\nm\n\n# Rules\nr\n"))
    }

    @Test
    fun `append only ordering survives restart adoption`() = runBlocking {
        val dir = Files.createTempDirectory("frozen-append-only").toFile()
        val before = "preamble\n\n# Rules\nr\n\n# Memory\nm\n"
        FrozenSystemCache(dir).getOrBuild("s1", inputs()) { before }
        // New process, non-volatile change forces rebuild; builder
        // inserts a prepended section that would diverge system[0].
        val built = "# Worldbook\nw\n\npreamble\n\n# Rules\nr\n\n# Memory\nm\n"
        val rebuilt = FrozenSystemCache(dir)
            .getOrBuild("s1", inputs(pinned = "x")) { built }
        assertTrue(rebuilt, rebuilt.startsWith(before))
        assertEquals(before + "\n# Worldbook\nw\n", rebuilt)
    }

    @Test
    fun `cold adoption after restart keeps append only ordering`() = runBlocking {
        // Cold-point adoption is markFoldAdoption on the first
        // request after a restart, when no pinned entry survives.
        // The last-served disk bytes must still seed append-only
        // ordering, or a newly prepended section diverges system[0]
        // on the very request adoption was meant to make free.
        val dir = Files.createTempDirectory("frozen-cold-adopt-order").toFile()
        try {
            val before = "preamble\n\n# Rules\nr\n\n# Memory\nm\n"
            FrozenSystemCache(dir).getOrBuild("s1", inputs()) { before }
            val restarted = FrozenSystemCache(dir)
            restarted.markFoldAdoption("s1")
            val built = "# Worldbook\nw\n\npreamble\n\n# Rules\nr\n\n# Memory\nm\n"
            val rebuilt = restarted.getOrBuild(
                "s1", inputs(bodiesHash = "h2")) { built }
            assertTrue(rebuilt, rebuilt.startsWith(before))
            assertEquals(before + "\n# Worldbook\nw\n", rebuilt)
        } finally {
            dir.deleteRecursively()
        }
    }
    @Test
    fun `peek pin reads without writing and empty pin is valid`() = runBlocking {
        val cache = FrozenSystemCache()
        assertNull(cache.peekPin("s1", "wb-baseline|v1"))
        // Peek wrote nothing: first pin still wins with real text.
        assertEquals("manifest",
            cache.pinText("s1", "wb-baseline|v1", "manifest"))
        assertEquals("manifest", cache.peekPin("s1", "wb-baseline|v1"))
        assertEquals("", cache.pinText("s1", "empty", ""))
        assertEquals("", cache.peekPin("s1", "empty"))
        assertNull(cache.peekPin("s1", "absent"))
    }

}
