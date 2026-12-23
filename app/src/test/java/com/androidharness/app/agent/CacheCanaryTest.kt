package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.ui.chat.cachePercentage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G15 cache canary: replay one synthetic frozen prefix twice, the way two
 * consecutive requests in a warm chat do, and assert the replayed prefix
 * (system + tool schemas + history) is byte-identical while only the tail
 * appends. No network: this pins the local invariant provider prompt
 * caches depend on, plus the hit-ratio arithmetic shown to the user.
 * A failure here means a change would re-bill the whole prefix.
 */
class CacheCanaryTest {

    private fun inputs(bodiesHash: String, worldBookSystemHash: String) = SystemKeyInputs(
        isChat = false,
        cavemanInstalled = false, cavemanIntensity = "OFF", cavemanWenyan = false,
        pinnedInstructions = "", enabledSkillNames = listOf("b", "a"),
        skillCatalogHash = "c", projectConfigHash = "d", repoMapEnabled = true,
        memoryAllowed = true, workspaceDisplayPath = "/ws", searchDepth = "AUTO",
        imageFrequency = "DEFAULT", conversationHash = "conv",
        settingsHash = "settings", agentContextEnabled = true,
        bodiesHash = bodiesHash, worldBookSystemHash = worldBookSystemHash,
        templateVersion = "canary-1",
    )

    private fun tools() = listOf(
        ToolSchema("shell", "Run a shell command.", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("command", buildJsonObject { put("type", "string") }) })
        }),
        ToolSchema("read_file", "Read a file.", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("path", buildJsonObject { put("type", "string") }) })
        }),
    )

    private fun history() = listOf(
        ChatMessage(Role.USER, "Fix the parser."),
        ChatMessage(Role.ASSISTANT, "Reading it now."),
        ChatMessage(Role.TOOL, "parser.kt: 212 lines"),
    )

    private fun prefixBytes(system: String, tools: List<ToolSchema>, history: List<ChatMessage>): ByteArray =
        buildString {
            append(system).append('\n')
            tools.forEach { append(it.name).append('|').append(it.description).append('|')
                .append(it.parametersJson.toString()).append('\n') }
            history.forEach { append(it.role.name).append('|').append(it.text).append('\n') }
        }.toByteArray(Charsets.UTF_8)

    @Test
    fun `frozen prefix replays byte-identical while volatile inputs move`() = runBlocking {
        val cache = FrozenSystemCache()
        var builds = 0
        val system1 = cache.getOrBuild("canary", inputs("bodies-1", "wb-1")) {
            builds++; "CANARY SYSTEM\nstable instructions"
        }
        // Second request: file bodies and worldbook moved (volatile), the
        // frozen bytes must still serve exactly; tail appends after.
        val system2 = cache.getOrBuild("canary", inputs("bodies-2", "wb-2")) {
            builds++; "REBUILT SYSTEM - must not serve mid-session"
        }
        assertEquals(1, builds)
        assertEquals(system1, system2)

        val replay1 = prefixBytes(system1, tools(), history())
        val replay2 = prefixBytes(system2, tools(), history())
        assertTrue("prefix bytes diverged between replays", replay1.contentEquals(replay2))

        // Appending a turn extends the tail only: replay1 is a strict
        // byte-prefix of the next request.
        val next = prefixBytes(system2, tools(), history() + ChatMessage(Role.USER, "Now run tests."))
        assertTrue(next.size > replay1.size)
        assertTrue(next.copyOf(replay1.size).contentEquals(replay1))
    }

    @Test
    fun `hit ratio arithmetic matches device-shaped rows`() {
        // 431,220 of 437,348 cached (98.6% warm-restart row).
        assertEquals("98.6", cachePercentage(431_220, 437_348))
        assertEquals("100", cachePercentage(365_854, 365_854))
        assertEquals("<0.01", cachePercentage(0, 365_854))
        // Uncached share of the warm row stays within the 2% tail bound.
        val uncachedShare = (437_348 - 431_220).toDouble() / 437_348
        assertTrue(uncachedShare <= 0.02)
    }
}
