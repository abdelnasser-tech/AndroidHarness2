package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrozenSystemCacheTest {

    private fun inputs(
        model: String = "muse-ember-1.1",
        pinned: String = "",
        settingsHash: String = "a",
        conversationHash: String = "b",
    ) = SystemKeyInputs(
        isChat = false, mode = "ACT", fullAccess = false,
        cavemanInstalled = false, cavemanIntensity = "OFF", cavemanWenyan = false,
        providerId = "meta", modelId = model, baseUrl = "https://api.meta.ai/v1",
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
        assertEquals("v2", cache.getOrBuild("s1", inputs(model = "muse-spark-1.3")) { builds++; "v$builds" })
        assertEquals("v3", cache.getOrBuild("s1", inputs(pinned = "be terse")) { builds++; "v$builds" })
        assertEquals("v4", cache.getOrBuild("s1", inputs(settingsHash = "z")) { builds++; "v$builds" })
        assertEquals("v5", cache.getOrBuild("s1", inputs(conversationHash = "z")) { builds++; "v$builds" })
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
    fun `logger first diff pinpoints system tools and tail`() {
        val tool = ToolSchema("read_file", "read", buildJsonObject { put("type", "object") })
        val history = listOf(ChatMessage(Role.USER, "hi"))
        val tail = ChatMessage(Role.USER, "<harness-context>memory v1</harness-context>", ephemeral = true)
        val prev = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), history + tail)

        val sameSystemNewTail = history + tail.copy(text = "<harness-context>memory v2</harness-context>")
        val current = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), sameSystemNewTail)
        assertEquals("msg[1](USER(tail))", CachePrefixLogger.firstDiff(prev, current, sameSystemNewTail))

        val changedSystem = CachePrefixLogger.snapshot("# Rules\nchanged", listOf(tool), history + tail)
        assertEquals("system§Rules", CachePrefixLogger.firstDiff(prev, changedSystem, history + tail))

        val changedTools = CachePrefixLogger.snapshot("# Rules\nstable",
            listOf(tool.copy(description = "read v2")), history + tail)
        assertEquals("tools", CachePrefixLogger.firstDiff(prev, changedTools, history + tail))

        val appended = history + ChatMessage(Role.ASSISTANT, "hello") + tail
        val appendedSnap = CachePrefixLogger.snapshot("# Rules\nstable", listOf(tool), appended)
        assertTrue(CachePrefixLogger.firstDiff(prev, appendedSnap, appended).startsWith("msg["))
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
}
