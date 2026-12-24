package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.ui.chat.cachePercentage
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
            history.forEach { msg ->
                append(msg.role.name).append('|').append(msg.text)
                // Tool-call arguments are sent history bytes too; a
                // synthetic call changing shape rewrites the prefix
                // from its anchor on, so they belong in the canary.
                msg.toolCalls.forEach { append('|').append(it.name).append(':').append(it.argumentsJson) }
                append('\n')
            }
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
    fun `synthetic ask_user is vanilla strings and marker appends only`() {
        // Exact device shape: bounded choice as a numbered text list.
        val parsed = BoundedChoiceGuard.parse(
            "Before I change anything else, which option should I take?\n" +
                "1. Remove only the three general hosts from the blocklist, regenerate, " +
                "and re-apply. Everything else stays untouched. Reversible: yes. (recommended)\n" +
                "2. Remove those hosts and also drop IP-address drops entirely, keeping " +
                "only hosts and DNS layers.\n" +
                "3. Leave everything unchanged.\n" +
                "Reply with a number, the option text, or your own answer.",
        )
        assertTrue(parsed != null)
        val call = BoundedChoiceGuard.syntheticCall(parsed!!, "ask-user-canary")
        val args = Json.parseToJsonElement(call.argumentsJson) as JsonObject
        val options = args["options"] as JsonArray
        // Vanilla shape only: every option a plain string, description
        // folded in, no rich {label, description, recommended} objects
        // for history to teach the model.
        assertTrue(options.all { it is JsonPrimitive && it.isString })
        assertTrue(!call.argumentsJson.contains("\"label\""))
        assertTrue(!call.argumentsJson.contains("\"description\""))
        assertTrue(call.argumentsJson.contains("Reversible: yes"))
        assertTrue(call.argumentsJson.contains("\"recommended\""))

        // The synthetic call plus its answered/auto results extend the
        // sent prefix by appending; earlier bytes never move, and the
        // continuation marker rides only in the appended tool result.
        val base = history()
        val withCall = base + ChatMessage(
            Role.ASSISTANT, "", toolCalls = listOf(call),
        )
        val answered = withCall + ChatMessage(
            Role.TOOL, QuestionAutoContinue.answeredToolResult("Leave everything unchanged."),
            toolName = "ask_user",
        )
        val auto = withCall + ChatMessage(
            Role.TOOL, QuestionAutoContinue.toolResult("Leave everything unchanged."),
            toolName = "ask_user",
        )
        val system = "CANARY SYSTEM\nstable instructions"
        val baseBytes = prefixBytes(system, tools(), base)
        for (extended in listOf(withCall, answered, auto)) {
            val bytes = prefixBytes(system, tools(), extended)
            assertTrue(bytes.size > baseBytes.size)
            assertTrue(bytes.copyOf(baseBytes.size).contentEquals(baseBytes))
        }
        assertTrue(answered.last().text.endsWith(QuestionAutoContinue.CONTINUATION_MARKER))
        assertTrue(auto.last().text.endsWith(QuestionAutoContinue.CONTINUATION_MARKER))
        assertTrue(!String(baseBytes, Charsets.UTF_8).contains("continuation of the current turn"))
    }

    @Test
    fun `intentional toggle back reuses exact bytes and restart defers volatile`() = runBlocking {
        val dir = Files.createTempDirectory("cache-canary-toggle").toFile()
        var cache = FrozenSystemCache(File(dir, "frozen"))
        var builds = 0
        suspend fun serve(settingsHash: String, bodiesHash: String): String =
            cache.getOrBuild(
                "canary-toggle",
                inputs(bodiesHash, "wb-1").copy(settingsHash = settingsHash),
            ) { builds++; "SYSTEM settings=$settingsHash bodies=$bodiesHash" }

        val first = serve("settings-a", "bodies-1")
        // Volatile-only move: deferred, exact bytes, no rebuild.
        assertEquals(first, serve("settings-a", "bodies-2"))
        assertEquals(1, builds)
        // Intentional change rebuilds once; toggling back reuses the
        // earlier snapshot byte-identical instead of rebuilding.
        val second = serve("settings-b", "bodies-2")
        assertTrue(first != second)
        assertEquals(2, builds)
        assertEquals(first, serve("settings-a", "bodies-3"))
        assertEquals(2, builds)
        // Restart: fresh instance, volatile inputs moved while away,
        // persisted bytes still serve exactly.
        cache = FrozenSystemCache(File(dir, "frozen"))
        assertEquals(first, serve("settings-a", "bodies-4"))
        assertEquals(2, builds)
    }

    @Test
    fun `candidate permutation and duplication never reorder attached schemas`() = runBlocking {
        val dir = Files.createTempDirectory("cache-canary-permute").toFile()
        val store = ToolSchemaSnapshotStore(File(dir, "tools"))
        fun schema(name: String, description: String) =
            ToolSchema(name, description, JsonObject(emptyMap()))
        val candidates = listOf(
            schema("read_file", "Read a file."),
            schema("shell", "Run a shell command."),
            schema("git_diff", "Diff. " + "x".repeat(50_000)),
            schema("plugin_tool", "Plugin. " + "y".repeat(50_000)),
        )
        val first = store.resolve(
            "canary-permute", chat = false, candidates = candidates,
            loaded = emptyList(), searchLoaded = emptyList(), deferEnabled = true,
        )
        // Same catalog, reversed and duplicated, one live description
        // changed: attached names, order, and bytes stay frozen.
        val permuted = (candidates.reversed() + candidates).map {
            if (it.name == "shell") schema("shell", "Run a shell command. Revision 2.") else it
        }
        val second = store.resolve(
            "canary-permute", chat = false, candidates = permuted,
            loaded = emptyList(), searchLoaded = emptyList(), deferEnabled = true,
        )
        assertEquals(first.attached, second.attached)
        assertTrue("shell" in second.pendingSchemaChanges)
    }

    @Test
    fun `hit ratio arithmetic matches device-shaped rows`() {
        // 431,220 of 437,348 cached (98.6% warm-restart row).
        assertEquals("98.6", cachePercentage(431_220, 437_348))
        assertEquals("100", cachePercentage(365_854, 365_854))
        // A true zero is 0, never "<0.01" (that is for nonzero counts
        // too small to show at two decimals).
        assertEquals("0", cachePercentage(0, 365_854))
        assertEquals("<0.01", cachePercentage(1, 365_854))
        // Uncached share of the warm row stays within the 2% tail bound.
        val uncachedShare = (437_348 - 431_220).toDouble() / 437_348
        assertTrue(uncachedShare <= 0.02)
    }
}
