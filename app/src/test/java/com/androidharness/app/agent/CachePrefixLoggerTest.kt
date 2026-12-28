package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.GenerationMetadata
import com.androidharness.app.core.ProviderMessageState
import com.androidharness.app.core.Role
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CachePrefixLoggerTest {

    private fun history() = listOf(
        ChatMessage(Role.USER, "goal"),
        ChatMessage(Role.ASSISTANT, "working"),
    )

    @Test fun `persisted snapshot survives restart beyond the old 32 session cap`() {
        val dir = Files.createTempDirectory("cache-prefix").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            // More main sessions than the old shared-TSV cap of 32: the
            // first session's snapshot must still be on disk after a
            // restart, not evicted by later sessions.
            repeat(40) { i ->
                CachePrefixLogger.record("session-$i", "sys-$i", emptyList(), history(),
                    identity = "id1")
            }
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val label = CachePrefixLogger.prepare(
                "session-0", "sys-0", emptyList(), history(), identity = "id1").label
            assertEquals("firstRequestRestart+none", label)
            // A changed prefix after restart is named, not hidden behind
            // a missing snapshot.
            val changed = CachePrefixLogger.prepare(
                "session-1", "sys-changed", emptyList(), history(), identity = "id1").label
            assertTrue(changed, changed.startsWith("firstRequestPrefixChanged"))
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test fun `evicted image keys replay every turn and persist for restart`() {
        val dir = Files.createTempDirectory("cache-prefix-evict").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val stamped = ChatMessage(Role.TOOL, "shot", toolCallId = "c1",
                images = listOf(com.androidharness.app.core.ImageRef(
                    "shot.png", "image/png", evictedBase64Chars = 300_000)))
            val kept = ChatMessage(Role.TOOL, "shot2", toolCallId = "c2",
                imageData = listOf(com.androidharness.app.core.ImageData(
                    "image/png", "abc")),
                images = listOf(com.androidharness.app.core.ImageRef(
                    "kept.png", "image/png")))
            CachePrefixLogger.record("session-evict", "sys", emptyList(),
                listOf(stamped, kept), identity = "id1")
            // Same process: not a restart, but the boundary still
            // replays because history reloads from the DB each turn.
            assertEquals(null, CachePrefixLogger.restartEvictedImageKeys("session-evict"))
            assertEquals(ContextHygiene.evictedImageKeys(listOf(stamped, kept)),
                CachePrefixLogger.lastEvictedImageKeys("session-evict"))
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val keys = CachePrefixLogger.restartEvictedImageKeys("session-evict")
            assertEquals(ContextHygiene.evictedImageKeys(listOf(stamped, kept)), keys)
            assertEquals(1, keys?.size)
            assertEquals(keys, CachePrefixLogger.lastEvictedImageKeys("session-evict"))
            // Unknown session: nothing to replay.
            assertEquals(null, CachePrefixLogger.restartEvictedImageKeys("nope"))
            assertTrue(CachePrefixLogger.lastEvictedImageKeys("nope").isEmpty())
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test fun `truncated tool keys persist and replay after restart`() {
        val dir = Files.createTempDirectory("cache-prefix-trunc").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val dump = ChatMessage(Role.TOOL, "dump-" + "x".repeat(20_000),
                toolCallId = "c1", toolName = "shell")
            val folded = ContextHygiene.shrinkToolResults(
                (1..8).map {
                    ChatMessage(Role.TOOL, "dump-$it-" + "x".repeat(20_000),
                        toolCallId = "c$it", toolName = "shell")
                } + (1..ContextHygiene.RECENT_FULL_TOOLS).map {
                    ChatMessage(Role.TOOL, "keep-$it",
                        toolCallId = "n$it", toolName = "grep")
                } + ChatMessage(Role.USER, "next"),
                imagePressure = ContextHygiene.ImagePressure(
                    policyEvictionAllowed = true, compactionFoldAvailable = true))
            CachePrefixLogger.record("session-trunc", "sys", emptyList(),
                folded, identity = "id1")
            // In-process and after restart the boundary is the last
            // sent request's, because history reloads every turn.
            assertEquals(ContextHygiene.truncatedToolKeys(folded),
                CachePrefixLogger.lastTruncatedToolKeys("session-trunc"))
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            assertEquals(ContextHygiene.truncatedToolKeys(folded),
                CachePrefixLogger.lastTruncatedToolKeys("session-trunc"))
            assertTrue(CachePrefixLogger.lastTruncatedToolKeys("nope").isEmpty())
            assertTrue(dump.text.length > ContextHygiene.STALE_TOOL_CHARS)
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test fun `tool truncation mutation names its source`() {
        val truncated = ChatMessage(Role.TOOL, "x".repeat(3_900),
            toolCallId = "c1", toolName = "shell")
        val full = truncated.copy(text = "x".repeat(20_000))
        val before = CachePrefixLogger.snapshot(
            "system", emptyList(), listOf(truncated), sentAt = 1_000L)
        val after = CachePrefixLogger.snapshot(
            "system", emptyList(), listOf(full), sentAt = 2_000L)
        val detail = CachePrefixLogger.identityDetail(before, after, now = 2_000L)!!
        assertTrue(detail, detail.contains(
            "msgMutation=0:toolTruncationResurrected:chars3900->20000:count1->1"))
        val reverse = CachePrefixLogger.identityDetail(after, before, now = 2_000L)!!
        assertTrue(reverse, reverse.contains(
            "msgMutation=0:toolTruncated:chars20000->3900:count1->1"))
    }

    @Test fun `responses tool ignored fields do not mutate prefix`() {
        val identity = "OPENAI_RESPONSES|https://api.openai.com/v1|model"
        val base = ChatMessage(Role.TOOL, "x".repeat(150),
            toolCallId = "c1", toolName = "shell")
        val flipped = base.copy(isError = true, thinking = "later",
            toolName = "renamed")
        val before = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base), identity = identity, sentAt = 1_000L)
        val after = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(flipped), identity = identity, sentAt = 2_000L)
        assertEquals(before.messageHashes, after.messageHashes)
        assertEquals(before.wireMessageHashes, after.wireMessageHashes)
        // Subtype meta still records the ignored-field change.
        assertTrue(before.messageMeta != after.messageMeta)
        val detail = CachePrefixLogger.identityDetail(before, after, now = 2_000L)!!
        assertTrue(detail, detail.contains("history=same"))
        assertFalse(detail, detail.contains("msgMutation="))
        // Null vs empty call_id serialize identically on Responses.
        val nullCall = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base.copy(toolCallId = null)), identity = identity)
        val emptyCall = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base.copy(toolCallId = "")), identity = identity)
        assertEquals(nullCall.wireMessageHashes, emptyCall.wireMessageHashes)
        // Real wire fields still diff.
        val textChanged = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base.copy(text = "y".repeat(150))), identity = identity)
        assertTrue(before.wireMessageHashes != textChanged.wireMessageHashes)
        val callChanged = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base.copy(toolCallId = "c2")), identity = identity)
        assertTrue(before.wireMessageHashes != callChanged.wireMessageHashes)
    }

    @Test fun `legacy generic tool hash proves same across responses boundary`() {
        val identity = "OPENAI_RESPONSES|https://api.openai.com/v1|model"
        val msg = ChatMessage(Role.TOOL, "x".repeat(150),
            toolCallId = "c1", toolName = "shell", isError = true)
        val current = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(msg), identity = identity, sentAt = 2_000L)
        val legacy = current.copy(
            messageHashes = current.legacyMessageHashes,
            wireMessageHashes = current.legacyWireMessageHashes,
            sentAt = 1_000L)
        val detail = CachePrefixLogger.identityDetail(legacy, current, now = 2_000L)!!
        assertTrue(detail, detail.contains("history=same"))
        assertEquals("none", CachePrefixLogger.firstDiff(legacy, current, listOf(msg)))
        // Extended subtype meta and legacy hashes survive persistence.
        val decoded = CachePrefixLogger.decodePersisted(
            CachePrefixLogger.encodePersisted("0123456789abcdef", current))!!.second
        assertEquals(current.messageMeta, decoded.messageMeta)
        assertEquals(current.legacyMessageHashes, decoded.legacyMessageHashes)
    }

    @Test fun `same length tool mutation names subtype field`() {
        val base = ChatMessage(Role.TOOL, "x".repeat(150),
            toolCallId = "c1", toolName = "shell")
        val before = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base), sentAt = 1_000L)
        val errorFlip = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base.copy(isError = true)), sentAt = 2_000L)
        val detail = CachePrefixLogger.identityDetail(before, errorFlip, now = 2_000L)!!
        assertTrue(detail, detail.contains(
            "msgMutation=0:toolErrorStateChanged:chars150->150:count1->1"))
        val textFlip = CachePrefixLogger.snapshot("system", emptyList(),
            listOf(base.copy(text = "y".repeat(150))), sentAt = 2_000L)
        val textDetail = CachePrefixLogger.identityDetail(before, textFlip, now = 2_000L)!!
        assertTrue(textDetail, textDetail.contains(
            "msgMutation=0:toolTextChanged:chars150->150:count1->1"))
    }

    @Test fun `legacy shared tsv migrates to per session files`() {
        val dir = Files.createTempDirectory("cache-prefix-legacy").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            val snap = CachePrefixLogger.snapshot("sys", emptyList(), history(), identity = "id1")
            // Session hash is the logger's own hash of the session id;
            // recover it by recording once in a scratch dir is overkill,
            // so write the legacy row under a known hash and check the
            // migration split it into that session's file and removed
            // the shared TSV.
            val hash = "0123456789abcdef"
            File(dir, "cache-prefix-snapshots.tsv")
                .writeText(CachePrefixLogger.encodePersisted(hash, snap))
            CachePrefixLogger.init(dir)
            assertTrue(File(dir, "cache-prefix-snapshots/$hash.tsv").exists())
            assertTrue(!File(dir, "cache-prefix-snapshots.tsv").exists())
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    private fun tool(name: String) = ToolSchema(
        name, "desc-$name", Json.parseToJsonElement("{}").jsonObject)

    private fun hashes(params: String = "a".repeat(16), key: String = "b".repeat(16),
                       strip: String = "c".repeat(16)) =
        CacheDiagnostics.RequestHashes(params, key, strip)

    private fun identityInputs(headers: String = "d".repeat(16), strip: Int = 0) =
        CachePrefixLogger.RequestIdentity(
            headersHash = headers, retentionSent = true, stripLevel = strip,
            extraDetail = "keepaliveState=scheduled;keepalivePings=4;" +
                "keepaliveLastAgeMin=7;keepaliveLastHit=100.0;" +
                "keepaliveLastCost=0.0011;keepaliveNextMin=3;" +
                "keepaliveStop=none;keepaliveChats=2",
        )

    @Test fun `restart append identical identity is proven component by component`() {
        val dir = Files.createTempDirectory("cache-prefix-identity").toFile()
        try {
            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val tools = listOf(tool("shell"), tool("read_file"))
            val before = history() + ChatMessage(Role.USER, "volatile", ephemeral = true)
            CachePrefixLogger.record(
                "session-identity", "frozen system", tools, before,
                identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
                hashes = hashes(), identityInputs = identityInputs())
            CachePrefixLogger.recordSuccessfulKey("session-identity", "key-one", 1)

            CachePrefixLogger.resetMemoryForTest()
            CachePrefixLogger.init(dir)
            val after = history() + ChatMessage(Role.USER, "next") +
                ChatMessage(Role.USER, "volatile", ephemeral = true)
            val pending = CachePrefixLogger.prepare(
                "session-identity", "frozen system", tools, after,
                identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
                hashes = hashes(), identityInputs = identityInputs())
            assertEquals("firstRequestRestart+append(+1)", pending.label)
            val detail = pending.identityDetailWithKey("key-one", 1)!!
            for (field in listOf(
                "system=same", "tools=same", "history=append(+1)", "tail=same",
                "images=same", "params=same", "routingKey=same", "strip=same",
                "wire=same", "endpoint=same", "model=same", "headers=same",
                "keyIdentity=same", "retention=sent", "keepaliveState=scheduled",
                "keepalivePings=4", "keepaliveLastHit=100.0",
                "keepaliveLastCost=0.0011", "keepaliveChats=2",
            )) assertTrue("$field in $detail", detail.contains(field))
            assertTrue(detail.contains("idleMin="))
            assertTrue(detail.contains("lastMainAgeMin="))
            assertTrue(detail.contains("processAgeMin="))
            assertTrue(pending.identityDetailWithKey("key-two", 0)!!
                .contains("keyIdentity=changed"))
        } finally {
            CachePrefixLogger.resetMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test fun `changed identity components are labeled exactly`() {
        val tools = listOf(tool("shell"))
        val base = CachePrefixLogger.snapshot(
            "system", tools, history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 1_000L, appVersionCode = 105)
        fun detail(current: CachePrefixLogger.Snapshot) =
            CachePrefixLogger.identityDetail(base, current, now = 61_000L)!!
        assertTrue(detail(CachePrefixLogger.snapshot(
            "system changed", tools, history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 61_000L, appVersionCode = 106))
            .contains("system=changed"))
        assertTrue(detail(CachePrefixLogger.snapshot(
            "system", listOf(tool("other")), history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 61_000L, appVersionCode = 106))
            .contains("tools=changed"))
        assertTrue(detail(CachePrefixLogger.snapshot(
            "system", tools, listOf(ChatMessage(Role.USER, "edited"), history()[1]),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 61_000L, appVersionCode = 106))
            .contains("history=changed"))
        assertTrue(detail(CachePrefixLogger.snapshot(
            "system", tools, history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(params = "e".repeat(16)), identityInputs(),
            sentAt = 61_000L, appVersionCode = 106)).contains("params=changed"))
        assertTrue(detail(CachePrefixLogger.snapshot(
            "system", tools, history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(key = "e".repeat(16)), identityInputs(),
            sentAt = 61_000L, appVersionCode = 106)).contains("routingKey=changed"))
        assertTrue(detail(CachePrefixLogger.snapshot(
            "system", tools, history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(headers = "e".repeat(16), strip = 2),
            sentAt = 61_000L, appVersionCode = 106)).let {
                it.contains("headers=changed") && it.contains("strip=changed")
            })
        val switched = detail(CachePrefixLogger.snapshot(
            "system", tools, history(),
            "OPENAI_RESPONSES|https://example.invalid/v1|other-model",
            hashes(), identityInputs(), sentAt = 61_000L, appVersionCode = 106))
        assertTrue(switched.contains("wire=changed"))
        assertTrue(switched.contains("endpoint=changed"))
        assertTrue(switched.contains("model=changed"))
        assertTrue(switched.contains("appVersion=105->106"))
        assertTrue(switched.contains("idleMin=1"))
    }

    @Test fun `legacy snapshot identity reads unknown never same`() {
        val current = CachePrefixLogger.snapshot(
            "system", listOf(tool("shell")), history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 61_000L, appVersionCode = 106)
        val encoded = CachePrefixLogger.encodePersisted("0123456789abcdef", current)
        for (columns in listOf(7, 8, 9)) {
            val legacy = encoded.split("\t").take(columns).joinToString("\t")
            val decoded = CachePrefixLogger.decodePersisted(legacy)!!.second
            val detail = CachePrefixLogger.identityDetail(decoded, current, now = 61_000L)!!
            assertTrue("$columns $detail", detail.contains("history=same"))
            if (columns < 9) assertTrue("$columns $detail", detail.contains("headers=unknown"))
            else assertTrue("$columns $detail", detail.contains("headers=same"))
            assertTrue("$columns $detail", detail.contains("keyIdentity=unknown"))
            if (columns < 9) {
                assertTrue("$columns $detail", detail.contains("wire=unknown"))
                assertTrue("$columns $detail", detail.contains("endpoint=unknown"))
                assertTrue("$columns $detail", detail.contains("model=unknown"))
            } else {
                // The 9-column row already carried wire identity metadata;
                // only the tenth-column wire history proof is unknown.
                assertTrue("$columns $detail", detail.contains("wire=same"))
                assertTrue("$columns $detail", detail.contains("endpoint=same"))
                assertTrue("$columns $detail", detail.contains("model=same"))
            }
        }
        val roundTrip = CachePrefixLogger.decodePersisted(encoded)!!.second
        assertEquals(current.wireMessageHashes, roundTrip.wireMessageHashes)
        assertEquals(current.messageMeta, roundTrip.messageMeta)
        assertEquals(current.sentAt, roundTrip.sentAt)
    }

    @Test fun `tail placement and opaque reasoning state are identity`() {
        val tailAfter = CachePrefixLogger.snapshot(
            "system", emptyList(),
            history() + ChatMessage(Role.USER, "volatile", ephemeral = true),
            sentAt = 1_000L)
        val tailBefore = CachePrefixLogger.snapshot(
            "system", emptyList(),
            listOf(history()[0], ChatMessage(Role.USER, "volatile", ephemeral = true), history()[1]),
            sentAt = 2_000L)
        assertTrue(CachePrefixLogger.identityDetail(tailAfter, tailBefore, now = 2_000L)!!
            .contains("tail=changed"))

        fun opaque(item: String) = ChatMessage(
            Role.ASSISTANT, "working",
            generation = GenerationMetadata(state = ProviderMessageState(
                "meta", "endpoint-hash", "muse-ember-1.1", "responses",
                listOf(Json.parseToJsonElement(item).jsonObject))))
        val before = CachePrefixLogger.snapshot(
            "system", emptyList(), listOf(history()[0], opaque("""{"id":"one"}""")),
            sentAt = 1_000L)
        val after = CachePrefixLogger.snapshot(
            "system", emptyList(), listOf(history()[0], opaque("""{"id":"two"}""")),
            sentAt = 2_000L)
        assertEquals(before.messageHashes, after.messageHashes)
        assertTrue(CachePrefixLogger.identityDetail(before, after, now = 2_000L)!!
            .contains("history=changed"))
    }

    @Test fun `tools change with append history is toolsChanged not appendOnly`() {
        val before = CachePrefixLogger.snapshot(
            "system", listOf(tool("shell")), history(),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 1_000L, appVersionCode = 107)
        val after = CachePrefixLogger.snapshot(
            "system", listOf(tool("other")),
            history() + ChatMessage(Role.USER, "next") +
                ChatMessage(Role.USER, "volatile", ephemeral = true),
            "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1",
            hashes(), identityInputs(), sentAt = 2_000L, appVersionCode = 108)
        val detail = CachePrefixLogger.identityDetail(before, after, now = 2_000L)!!
        assertTrue(detail, detail.contains("tools=changed"))
        assertTrue(detail, detail.contains("history=append(+1)"))
        assertTrue(detail, detail.contains("divergenceClass=toolsChanged"))
        assertFalse(detail, detail.contains("divergenceClass=appendOnly"))
        assertTrue(detail, detail.contains("tailEffect=ephemeralTailOnly"))
    }

    @Test fun `restart mutation names index class chars and count`() {
        val before = CachePrefixLogger.snapshot(
            "system", emptyList(),
            listOf(ChatMessage(Role.USER, "hello"), ChatMessage(Role.ASSISTANT, "hi")),
            sentAt = 1_000L)
        val after = CachePrefixLogger.snapshot(
            "system", emptyList(),
            listOf(
                ChatMessage(Role.USER, "hello with an attached image note"),
                ChatMessage(Role.ASSISTANT, "hi"),
                ChatMessage(Role.USER, "next"),
                ChatMessage(Role.ASSISTANT, "ok"),
            ),
            sentAt = 2_000L)
        val detail = CachePrefixLogger.identityDetail(before, after, now = 2_000L)!!
        assertTrue(detail, detail.contains("history=changed"))
        assertTrue(detail, detail.contains("msgMutation=0:textChanged:chars5->33:count2->4"))
        assertTrue(detail, detail.contains("msgTailDistance=2"))
        assertTrue(detail, detail.contains("tailAdjacentCandidate=1"))
        assertTrue(detail, detail.contains("divergenceClass=localMutation"))
    }

    @Test fun `divergence class names every kind and appendOnly is proven`() {
        val tools = listOf(tool("shell"))
        val identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1"
        val base = CachePrefixLogger.snapshot(
            "system", tools, history(), identity,
            hashes(), identityInputs(), sentAt = 1_000L, appVersionCode = 107)
        val appended = history() + ChatMessage(Role.USER, "next")
        fun detail(current: CachePrefixLogger.Snapshot) =
            CachePrefixLogger.identityDetail(base, current, now = 2_000L)!!
        fun snap(
            system: String = "system",
            toolList: List<ToolSchema> = tools,
            messages: List<ChatMessage> = appended,
            id: String = identity,
            requestHashes: CacheDiagnostics.RequestHashes = hashes(),
            inputs: CachePrefixLogger.RequestIdentity = identityInputs(),
        ) = CachePrefixLogger.snapshot(
            system, toolList, messages, id, requestHashes, inputs,
            sentAt = 2_000L, appVersionCode = 108)

        // Proven append-only: system and tools same, history appended.
        assertTrue(detail(snap()).contains("divergenceClass=appendOnly"))
        // Earliest divergence wins: system before tools before history.
        assertTrue(detail(snap(system = "changed", toolList = listOf(tool("other"))))
            .contains("divergenceClass=systemChanged"))
        assertTrue(detail(snap(toolList = listOf(tool("other"))))
            .contains("divergenceClass=toolsChanged"))
        // Routing, provider, and parameter changes are proven local
        // changes, never appendOnly with provider blame attached.
        assertTrue(detail(snap(requestHashes = hashes(key = "e".repeat(16))))
            .contains("divergenceClass=routingChanged"))
        assertTrue(detail(snap(id = "OPENAI_RESPONSES|https://api.meta.ai/v1|muse-ember-1.1"))
            .contains("divergenceClass=providerChanged"))
        assertTrue(detail(snap(requestHashes = hashes(params = "e".repeat(16))))
            .contains("divergenceClass=paramsChanged"))
        assertTrue(detail(snap(inputs = identityInputs(strip = 2)))
            .contains("divergenceClass=routingChanged"))
        // Legacy snapshot cannot prove system/tools: unknown, not appendOnly.
        val legacy = base.copy(systemHash = "", toolsHash = "")
        val legacyDetail = CachePrefixLogger.identityDetail(legacy, snap(), now = 2_000L)!!
        assertTrue(legacyDetail, legacyDetail.contains("divergenceClass=legacyUnknown"))
        assertFalse(legacyDetail, legacyDetail.contains("divergenceClass=appendOnly"))
        // No previous snapshot at all is unknown too.
        val first = CachePrefixLogger.identityDetail(null, snap(), now = 2_000L)!!
        assertTrue(first, first.contains("divergenceClass=legacyUnknown"))
    }

    @Test fun `safety and header order identity proven legacy unknown`() {
        val identity = "OPENAI_RESPONSES|https://api.meta.ai/v1|muse-ember-1.1"
        fun inputs(order: String, safety: String) =
            CachePrefixLogger.RequestIdentity(
                headersHash = "d".repeat(16), headersOrderHash = order,
                safetyHash = safety, retentionSent = true, stripLevel = 0)
        val base = CachePrefixLogger.snapshot(
            "system", emptyList(), history(), identity, hashes(),
            inputs("e".repeat(16), "f".repeat(16)), sentAt = 1_000L)
        val appended = history() + ChatMessage(Role.USER, "next")
        fun detail(current: CachePrefixLogger.Snapshot) =
            CachePrefixLogger.identityDetail(base, current, now = 2_000L)!!
        val same = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity, hashes(),
            inputs("e".repeat(16), "f".repeat(16)), sentAt = 2_000L)
        assertTrue(detail(same).contains("safety=same"))
        assertTrue(detail(same).contains("headersOrder=same"))
        assertTrue(detail(same).contains("divergenceClass=appendOnly"))
        // Reminted safety identifier: wire changed, never appendOnly.
        val safetyChanged = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity, hashes(),
            inputs("e".repeat(16), "1".repeat(16)), sentAt = 2_000L)
        assertTrue(detail(safetyChanged).contains("safety=changed"))
        assertTrue(detail(safetyChanged).contains("divergenceClass=routingChanged"))
        val orderChanged = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity, hashes(),
            inputs("2".repeat(16), "f".repeat(16)), sentAt = 2_000L)
        assertTrue(detail(orderChanged).contains("headersOrder=changed"))
        // Persisted round-trip keeps both; a legacy 12-column row
        // reads unknown, never same and never a false change.
        val encoded = CachePrefixLogger.encodePersisted("0123456789abcdef", base)
        val roundTrip = CachePrefixLogger.decodePersisted(encoded)!!.second
        assertEquals("e".repeat(16), roundTrip.headersOrderHash)
        assertEquals("f".repeat(16), roundTrip.safetyHash)
        // A true pre-safety row: 12 columns and only params/key/strip
        // in column 8. Dropping column 13 alone would still prove
        // safety from column 8 under the current format.
        val legacyParts = encoded.split("\t").take(12).toMutableList()
        legacyParts[7] = legacyParts[7].split(",").take(3).joinToString(",")
        val legacySnap = CachePrefixLogger.decodePersisted(
            legacyParts.joinToString("\t"))!!.second
        val legacyDetail = CachePrefixLogger.identityDetail(
            legacySnap, same, now = 2_000L)!!
        assertTrue(legacyDetail, legacyDetail.contains("safety=unknown"))
        assertTrue(legacyDetail, legacyDetail.contains("headersOrder=unknown"))
        assertTrue(legacyDetail, legacyDetail.contains("divergenceClass=appendOnly"))
    }

    @Test fun `tool schema key permutation and safety rotation identity`() {
        fun schemaTool(schema: String) = ToolSchema(
            "shell", "desc", Json.parseToJsonElement(schema).jsonObject)
        val a = CachePrefixLogger.snapshot(
            "sys", listOf(schemaTool(
                """{"type":"object","properties":{"zeta":{},"alpha":{}}}""")),
            history(), identity = "id1",
            hashes = CacheDiagnostics.RequestHashes(
                "a".repeat(16), "b".repeat(16), "c".repeat(16), "d".repeat(16)))
        val permuted = CachePrefixLogger.snapshot(
            "sys", listOf(schemaTool(
                """{"properties":{"alpha":{},"zeta":{}},"type":"object"}""")),
            history(), identity = "id1",
            hashes = CacheDiagnostics.RequestHashes(
                "a".repeat(16), "b".repeat(16), "c".repeat(16), "d".repeat(16)))
        // Wire deep-sorts schema keys, so the diagnostic hash must too.
        assertEquals(a.toolsHash, permuted.toolsHash)
        val same = CachePrefixLogger.identityDetail(a, permuted)!!
        assertTrue(same, same.contains("tools=same"))
        assertTrue(same, same.contains("safety=same"))
        // Safety rotation beside an otherwise identical prefix is a
        // proven routing-identity change, never appendOnly.
        val rotated = permuted.copy(requestHashes = permuted.requestHashes.copy(
            safetyHash = "e".repeat(16)))
        val detail = CachePrefixLogger.identityDetail(a, rotated)!!
        assertTrue(detail, detail.contains("safety=changed"))
        assertTrue(detail, detail.contains("divergenceClass=routingChanged"))
        // Safety hash survives the persisted snapshot round-trip, and
        // a legacy row without it reads unknown, not same.
        val decoded = CachePrefixLogger.decodePersisted(
            CachePrefixLogger.encodePersisted("0123456789abcdef", a))!!.second
        assertEquals("d".repeat(16), decoded.safetyHash)
        // Pre-safety row shape: no safety in column 8 or column 13.
        val legacyParts = CachePrefixLogger.encodePersisted("0123456789abcdef", a)
            .split("\t").toMutableList()
        legacyParts[7] = legacyParts[7].split(",").take(3).joinToString(",")
        legacyParts[12] = legacyParts[12].split(",")
            .mapIndexed { i, v -> if (i == 1) "" else v }.joinToString(",")
        val legacyRow = legacyParts.joinToString("\t")
        val legacy = CachePrefixLogger.decodePersisted(legacyRow)!!.second
        assertEquals("", legacy.safetyHash)
        val legacyDetail = CachePrefixLogger.identityDetail(legacy, a)!!
        assertTrue(legacyDetail, legacyDetail.contains("safety=unknown"))
    }

    @Test fun `legacy 113 hash format proves same tools and history at 118`() {
        // Device row 113->118: 0/456,460 cached, tools changed at
        // tools[0], append(+3), pending fold 9. Root cause was the
        // 4.1-74 diagnostic hash canonicalization (deep-sorted schema
        // and reasoning keys) compared against hashes a 4.1-73 build
        // recorded in stored key order. The wire deep-sorted all
        // along, so the same frozen tools must prove same.
        fun unsortedTool(name: String) = ToolSchema(
            name, "desc $name", Json.parseToJsonElement(
                """{"type":"object","properties":{"zeta":{},"alpha":{}},"required":["zeta"]}"""
            ).jsonObject)
        val tools = listOf(unsortedTool("shell"), unsortedTool("bg_kill"))
        val opaque = ChatMessage(
            Role.ASSISTANT, "working",
            generation = GenerationMetadata(state = ProviderMessageState(
                "meta", "endpoint-hash", "muse-ember-1.1", "responses",
                listOf(Json.parseToJsonElement(
                    """{"type":"reasoning","id":"one","summary":[]}""").jsonObject))))
        val history113 = listOf(ChatMessage(Role.USER, "goal"), opaque)
        val current = CachePrefixLogger.snapshot(
            "sys", tools, history113, identity = "id1",
            sentAt = 1_000L, appVersionCode = 118)
        // The formats really differ for unsorted keys; otherwise this
        // fixture proves nothing.
        assertFalse(current.toolsHash == current.legacyToolsHash)
        assertFalse(current.wireMessageHashes == current.legacyWireMessageHashes)
        // What 4.1-73 persisted: legacy-format hashes, no legacy fields.
        val legacy113 = current.copy(
            toolsHash = current.legacyToolsHash,
            toolHashes = current.legacyToolHashes,
            wireMessageHashes = current.legacyWireMessageHashes,
            legacyToolHashes = emptyList(), legacyToolsHash = "",
            legacyWireMessageHashes = emptyList(),
            appVersionCode = 113)
        val appended = CachePrefixLogger.snapshot(
            "sys", tools,
            history113 + ChatMessage(Role.USER, "next") +
                ChatMessage(Role.ASSISTANT, "ok") +
                ChatMessage(Role.USER, "again"),
            identity = "id1", sentAt = 2_000L, appVersionCode = 118)
        val detail = CachePrefixLogger.identityDetail(legacy113, appended, now = 2_000L)!!
        assertTrue(detail, detail.contains("tools=same"))
        assertTrue(detail, detail.contains("history=append(+3)"))
        assertTrue(detail, detail.contains("divergenceClass=appendOnly"))
        assertTrue(detail, detail.contains("appVersion=113->118"))
        val diff = CachePrefixLogger.firstDiff(legacy113, appended,
            history113 + ChatMessage(Role.USER, "next"))
        assertFalse(diff, diff.contains("tools"))
        // A real schema change still reads changed across the boundary.
        val changed = CachePrefixLogger.snapshot(
            "sys", listOf(tools[0].copy(description = "changed"), tools[1]),
            history113, identity = "id1", sentAt = 2_000L, appVersionCode = 118)
        val changedDetail = CachePrefixLogger.identityDetail(legacy113, changed, now = 2_000L)!!
        assertTrue(changedDetail, changedDetail.contains("tools=changed"))
        assertTrue(CachePrefixLogger.firstDiff(legacy113, changed, history113)
            .contains("tools[0]"))
        // Legacy hashes survive the persisted round-trip in column 13.
        val decoded = CachePrefixLogger.decodePersisted(
            CachePrefixLogger.encodePersisted("0123456789abcdef", current))!!.second
        assertEquals(current.legacyToolsHash, decoded.legacyToolsHash)
        assertEquals(current.legacyToolHashes, decoded.legacyToolHashes)
        assertEquals(current.legacyWireMessageHashes, decoded.legacyWireMessageHashes)
    }

    @Test fun `safety routing does not mask simultaneous params change`() {
        val identity = "OPENAI_RESPONSES|https://api.meta.ai/v1|muse-ember-1.1"
        fun inputs(safety: String) = CachePrefixLogger.RequestIdentity(
            headersHash = "d".repeat(16), headersOrderHash = "e".repeat(16),
            safetyHash = safety, metadataUserIdSent = false,
            retentionSent = true, stripLevel = 0)
        val base = CachePrefixLogger.snapshot(
            "system", emptyList(), history(), identity, hashes(),
            inputs("f".repeat(16)), sentAt = 1_000L)
        val appended = history() + ChatMessage(Role.USER, "next")
        // Safety rotation AND a params change together: divergence
        // names routing (earliest), params field still reads changed
        // beside it instead of being masked by double-counting.
        val both = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashes(params = "9".repeat(16)), inputs("1".repeat(16)),
            sentAt = 2_000L)
        val detail = CachePrefixLogger.identityDetail(base, both, now = 2_000L)!!
        assertTrue(detail, detail.contains("safety=changed"))
        assertTrue(detail, detail.contains("params=changed"))
        assertTrue(detail, detail.contains("divergenceClass=routingChanged"))
        assertTrue(detail, detail.contains("metadataUserId=notSent"))
        // Params alone still classifies paramsChanged.
        val paramsOnly = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashes(params = "9".repeat(16)), inputs("f".repeat(16)),
            sentAt = 2_000L)
        assertTrue(CachePrefixLogger.identityDetail(base, paramsOnly, now = 2_000L)!!
            .contains("divergenceClass=paramsChanged"))
    }

    @Test fun `field order and metadata user id identity proven legacy unknown`() {
        val identity = "ANTHROPIC|https://api.anthropic.com|claude-sonnet-4-6"
        fun inputs(sent: Boolean) = CachePrefixLogger.RequestIdentity(
            headersHash = "d".repeat(16), headersOrderHash = "e".repeat(16),
            safetyHash = "f".repeat(16), metadataUserIdSent = sent,
            retentionSent = false, stripLevel = 0)
        fun hashesWith(fieldOrder: String, metadata: String) =
            CacheDiagnostics.RequestHashes(
                paramsHash = "a".repeat(16), keyHash = "b".repeat(16),
                stripHash = "c".repeat(16), safetyHash = "f".repeat(16),
                fieldOrderHash = fieldOrder, metadataUserIdHash = metadata)
        val base = CachePrefixLogger.snapshot(
            "system", emptyList(), history(), identity,
            hashesWith("1".repeat(16), "2".repeat(16)), inputs(true),
            sentAt = 1_000L)
        val appended = history() + ChatMessage(Role.USER, "next")
        fun detail(current: CachePrefixLogger.Snapshot) =
            CachePrefixLogger.identityDetail(base, current, now = 2_000L)!!
        val same = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashesWith("1".repeat(16), "2".repeat(16)), inputs(true),
            sentAt = 2_000L)
        assertTrue(detail(same).contains("fieldOrder=same"))
        assertTrue(detail(same).contains("metadataUserId=same"))
        assertTrue(detail(same).contains("divergenceClass=appendOnly"))
        // Serializer reorder: params-class divergence, never appendOnly.
        val reordered = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashesWith("3".repeat(16), "2".repeat(16)), inputs(true),
            sentAt = 2_000L)
        assertTrue(detail(reordered).contains("fieldOrder=changed"))
        assertTrue(detail(reordered).contains("divergenceClass=paramsChanged"))
        // metadata.user_id rotation: routing divergence, named field.
        val rotated = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashesWith("1".repeat(16), "4".repeat(16)), inputs(true),
            sentAt = 2_000L)
        assertTrue(detail(rotated).contains("metadataUserId=changed"))
        assertTrue(detail(rotated).contains("divergenceClass=routingChanged"))
        // Appearing/disappearing metadata identity diffs too.
        val dropped = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashesWith("1".repeat(16), "5".repeat(16)), inputs(false),
            sentAt = 2_000L)
        assertTrue(detail(dropped).contains("metadataUserId=changed"))
        // Persisted round-trip keeps both hashes and the sent flag;
        // a legacy row reads unknown, never same or a false change.
        val encoded = CachePrefixLogger.encodePersisted("0123456789abcdef", base)
        val roundTrip = CachePrefixLogger.decodePersisted(encoded)!!.second
        assertEquals("1".repeat(16), roundTrip.fieldOrderHash)
        assertEquals("2".repeat(16), roundTrip.metadataUserIdHash)
        assertEquals(1, roundTrip.metadataUserIdSent)
        // Pre-field-order row: 12 columns, column 8 ends at safety.
        val legacyParts = encoded.split("\t").take(12).toMutableList()
        legacyParts[7] = legacyParts[7].split(",").take(4).joinToString(",")
        val legacy = CachePrefixLogger.decodePersisted(
            legacyParts.joinToString("\t"))!!.second
        val legacyDetail = CachePrefixLogger.identityDetail(legacy, same, now = 2_000L)!!
        assertTrue(legacyDetail, legacyDetail.contains("fieldOrder=unknown"))
        assertTrue(legacyDetail, legacyDetail.contains("metadataUserId=unknown"))
        // Pre-alignment snapshot: 16-hex whole-shape field-order hash
        // against the current 24-hex ordering-only format reads
        // unknown, never a false changed (or params divergence) on
        // the first request after the update.
        val upgraded = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashesWith("6".repeat(24), "2".repeat(16)), inputs(true),
            sentAt = 2_000L)
        assertTrue(detail(upgraded).contains("fieldOrder=unknown"))
        assertTrue(detail(upgraded).contains("divergenceClass=appendOnly"))
        // Same-format (24-hex) hashes still prove changed exactly.
        val upgradedBase = CachePrefixLogger.snapshot(
            "system", emptyList(), history(), identity,
            hashesWith("6".repeat(24), "2".repeat(16)), inputs(true),
            sentAt = 1_000L)
        val reordered24 = CachePrefixLogger.snapshot(
            "system", emptyList(), appended, identity,
            hashesWith("7".repeat(24), "2".repeat(16)), inputs(true),
            sentAt = 2_000L)
        val detail24 = CachePrefixLogger.identityDetail(
            upgradedBase, reordered24, now = 2_000L)!!
        assertTrue(detail24.contains("fieldOrder=changed"))
        assertTrue(detail24.contains("divergenceClass=paramsChanged"))
    }

    @Test fun `full hashes beside truncated and exact gate versus main baseline`() {
        val config = com.androidharness.app.llm.ProviderConfig(
            "test", "Fixture", com.androidharness.app.llm.ProviderType.OPENAI_COMPAT,
            "https://api.example.com/v1", "model")
        val mainOptions = com.androidharness.app.llm.RequestOptions(
            cacheKey = "sid", cacheClass = "main", temperature = 0.2)
        fun snap(
            messages: List<ChatMessage>,
            options: com.androidharness.app.llm.RequestOptions = mainOptions,
            cfg: com.androidharness.app.llm.ProviderConfig = config,
            system: String = "system",
        ) = CachePrefixLogger.snapshot(
            system, emptyList(), messages,
            identity = cfg.type.name + "|" + cfg.baseUrl + "|" + cfg.model,
            hashes = com.androidharness.app.llm.PromptCachePolicy
                .diagnosticHashes(cfg, options, system, emptyList()),
            identityInputs = CachePrefixLogger.RequestIdentity(
                headersHash = com.androidharness.app.llm.PromptCachePolicy.headersHash(cfg),
                headersOrderHash = com.androidharness.app.llm.PromptCachePolicy
                    .headersOrderHash(cfg),
                safetyHash = com.androidharness.app.llm.PromptCachePolicy
                    .safetyHash(cfg, options),
                headersHashFull = com.androidharness.app.llm.PromptCachePolicy
                    .headersHashFull(cfg),
                headersOrderHashFull = com.androidharness.app.llm.PromptCachePolicy
                    .headersOrderHashFull(cfg),
                safetyHashFull = com.androidharness.app.llm.PromptCachePolicy
                    .safetyHashFull(cfg, options),
                stripLevel = com.androidharness.app.llm.PromptCachePolicy
                    .effectiveCacheStrip(cfg, options),
            ),
            sentAt = 1_000L)
        val baseline = snap(history())
        // Full 64-hex beside truncated, truncated is the prefix.
        for ((truncated, full) in listOf(
            baseline.systemHash to baseline.systemHashFull,
            baseline.toolsHash to baseline.toolsHashFull,
            baseline.identityHash to baseline.identityHashFull,
            baseline.paramsHash to baseline.paramsHashFull,
            baseline.keyHash to baseline.keyHashFull,
            baseline.stripHash to baseline.stripHashFull,
            baseline.safetyHash to baseline.safetyHashFull,
            baseline.headersHash to baseline.headersHashFull,
            baseline.wireHash to baseline.wireHashFull,
            baseline.endpointHash to baseline.endpointHashFull,
            baseline.modelHash to baseline.modelHashFull,
        )) {
            assertEquals(64, full.length)
            assertTrue(full, full.startsWith(truncated))
        }
        assertEquals(64, baseline.aggregateHashFull.length)
        assertEquals(64, baseline.historyHashFull.length)
        assertTrue(baseline.messageHashesFull.all { it.length == 64 })
        // Identity detail carries the full hashes and sanitizer keeps them.
        val detail = CachePrefixLogger.identityDetail(baseline, baseline, now = 2_000L)!!
        assertTrue(detail, detail.contains("systemHashFull=${baseline.systemHashFull}"))
        assertTrue(detail, detail.contains("aggregateHashFull=${baseline.aggregateHashFull}"))
        assertEquals(detail, CacheDiagnostics.sanitizeIdentityDetail(detail))
        // Warm compaction shape: same prefix plus appended
        // instruction, thinking-off fitted output, routing pinned.
        // Normalized params keep it exact; exact params differ.
        val warmOptions = mainOptions.copy(
            cacheClass = "compaction", cacheRoutingClass = "main",
            thinking = ThinkingLevel.OFF, forceThinkingOff = true,
            maxOutputTokens = 4_096)
        val warm = snap(history() + ChatMessage(Role.USER, "summarize"), warmOptions)
        assertTrue(baseline.paramsHashFull != warm.paramsHashFull)
        assertEquals(baseline.paramsNormalizedHashFull, warm.paramsNormalizedHashFull)
        val gate = CachePrefixLogger.exactGate(baseline, warm)
        assertTrue(gate.toString(), gate.exact)
        // Temperature change breaks exact through normalized params.
        val hot = snap(history() + ChatMessage(Role.USER, "summarize"),
            warmOptions.copy(temperature = 0.9))
        val hotGate = CachePrefixLogger.exactGate(baseline, hot)
        assertFalse(hotGate.exact)
        assertTrue(hotGate.toString(), "params" in hotGate.changed)
        // Endpoint/model/header changes each break exact by name.
        val moved = snap(history(), warmOptions,
            config.copy(baseUrl = "https://other.example.com/v1"))
        assertTrue(CachePrefixLogger.exactGate(baseline, moved).changed
            .contains("endpoint"))
        val remodeled = snap(history(), warmOptions, config.copy(model = "other"))
        assertTrue(CachePrefixLogger.exactGate(baseline, remodeled).changed
            .contains("model"))
        // History rewrite breaks exact at the message index.
        val rewritten = snap(listOf(ChatMessage(Role.USER, "changed"),
            history()[1]), warmOptions)
        assertTrue(CachePrefixLogger.exactGate(baseline, rewritten).changed
            .contains("msg[0]"))
        // Persisted baseline: component fulls survive column 14,
        // per-message fulls do not, so history reads unknown and
        // exact is never claimed after a restart.
        val decoded = CachePrefixLogger.decodePersisted(
            CachePrefixLogger.encodePersisted("0123456789abcdef", baseline))!!.second
        assertEquals(baseline.systemHashFull, decoded.systemHashFull)
        assertEquals(baseline.aggregateHashFull, decoded.aggregateHashFull)
        assertEquals(baseline.paramsNormalizedHashFull,
            decoded.paramsNormalizedHashFull)
        assertTrue(decoded.messageHashesFull.isEmpty())
        val restartedGate = CachePrefixLogger.exactGate(decoded, warm)
        assertFalse(restartedGate.exact)
        assertTrue(restartedGate.toString(), "history" in restartedGate.unknown)
        // No baseline at all: unknown, never exact.
        val noBaseline = CachePrefixLogger.exactGate(null, warm)
        assertFalse(noBaseline.exact)
        assertEquals(listOf("baseline"), noBaseline.unknown)
    }

    @Test fun `compaction prepare identities against last main baseline`() {
        CachePrefixLogger.resetMemoryForTest()
        try {
            CachePrefixLogger.record("sid-compact", "system", emptyList(), history(),
                identity = "OPENAI_COMPAT|https://api.example.com/v1|model")
            val pending = CachePrefixLogger.prepare(
                "sid-compact", "system", emptyList(),
                history() + ChatMessage(Role.USER, "summarize"),
                identity = "OPENAI_COMPAT|https://api.example.com/v1|model",
                kind = "compaction")
            // Diff is versus main (append), not versus a prior summary.
            assertEquals("append(+1)", pending.label)
            assertTrue(pending.identityDetail!!,
                pending.identityDetail!!.contains("requestClass=compaction"))
            // Preparing compaction never moves the main baseline.
            val mainPending = CachePrefixLogger.prepare(
                "sid-compact", "system", emptyList(), history(),
                identity = "OPENAI_COMPAT|https://api.example.com/v1|model")
            assertEquals("none", mainPending.label)
        } finally {
            CachePrefixLogger.resetMemoryForTest()
        }
    }
    @Test fun `compaction identity row carries idle last ping full hash and gate`() {
        CachePrefixLogger.resetMemoryForTest()
        try {
            val config = com.androidharness.app.llm.ProviderConfig(
                "test", "Fixture",
                com.androidharness.app.llm.ProviderType.OPENAI_COMPAT,
                "https://api.example.com/v1", "model")
            val mainOptions = com.androidharness.app.llm.RequestOptions(
                cacheKey = "sid-row", cacheClass = "main", temperature = 0.2)
            // Last main baseline, committed exactly as the run loop does.
            CachePrefixLogger.commit(CachePrefixLogger.prepare(
                "sid-row", "system", emptyList(), history(),
                identity = "OPENAI_COMPAT|https://api.example.com/v1|model",
                hashes = com.androidharness.app.llm.PromptCachePolicy
                    .diagnosticHashes(config, mainOptions, "system", emptyList()),
                identityInputs = CachePrefixLogger.RequestIdentity(
                    headersHash = com.androidharness.app.llm.PromptCachePolicy
                        .headersHash(config),
                    headersOrderHash = com.androidharness.app.llm.PromptCachePolicy
                        .headersOrderHash(config),
                    safetyHash = com.androidharness.app.llm.PromptCachePolicy
                        .safetyHash(config, mainOptions),
                    headersHashFull = com.androidharness.app.llm.PromptCachePolicy
                        .headersHashFull(config),
                    headersOrderHashFull = com.androidharness.app.llm.PromptCachePolicy
                        .headersOrderHashFull(config),
                    safetyHashFull = com.androidharness.app.llm.PromptCachePolicy
                        .safetyHashFull(config, mainOptions),
                    stripLevel = com.androidharness.app.llm.PromptCachePolicy
                        .effectiveCacheStrip(config, mainOptions),
                )))
            val info = HistoryCompactor.RequestInfo(
                systemPrompt = "system", tools = emptyList(),
                messages = history() + ChatMessage(Role.USER, "summarize"),
                options = mainOptions.copy(
                    cacheClass = "compaction", cacheRoutingClass = "main",
                    thinking = ThinkingLevel.OFF, forceThinkingOff = true,
                    maxOutputTokens = 4_096),
                warm = true)
            val identity = compactionIdentity(
                "sid-row", config, info,
                keepaliveDetail = "keepaliveState=stopped;" +
                    "keepaliveLastAgeMin=17;keepaliveLastHit=98.5;" +
                    "keepaliveLastCost=0.0123;keepalivePings=3")
            val detail = identity.detail!!
            // Full identity: component states, idle/last-main age,
            // last-ping evidence, full hashes, gate verdict.
            for (field in listOf(
                "system=same", "tools=same", "history=append(+1)",
                "routingKey=same", "wire=same", "endpoint=same",
                "model=same", "headers=same", "strip=same",
                "safety=same", "fieldOrder=same", "params=changed",
                "idleMin=", "lastMainAgeMin=", "keepaliveLastAgeMin=17",
                "keepaliveLastHit=98.5", "keepalivePings=3",
                "compactionExact=1", "requestClass=compaction",
            )) assertTrue("$field in $detail", detail.contains(field))
            assertTrue(detail, Regex("systemHashFull=[0-9a-f]{64}")
                .containsMatchIn(detail))
            assertTrue(detail, Regex("aggregateHashFull=[0-9a-f]{64}")
                .containsMatchIn(detail))
            assertTrue(identity.gate.exact)
            // Mismatch names the changed component in gate + label.
            val moved = compactionIdentity("sid-row",
                config.copy(baseUrl = "https://other.example.com/v1"), info)
            assertFalse(moved.gate.exact)
            assertTrue(moved.gate.changed.contains("endpoint"))
            assertTrue(moved.detail!!,
                moved.detail!!.contains("compactionGateChanged=endpoint") ||
                    moved.detail!!.contains("endpoint"))
            assertEquals("compactionWarmIdentityChanged+endpoint",
                compactionCacheLabel(HistoryCompactor.Path.WARM, null, null,
                    exactReplay = moved.gate.exact,
                    changedComponents = moved.gate.changed,
                    unknownComponents = moved.gate.unknown))
        } finally {
            CachePrefixLogger.resetMemoryForTest()
        }
    }
}
