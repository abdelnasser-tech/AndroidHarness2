package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.ConversationConfig
import com.androidharness.app.data.ConversationKind
import com.androidharness.app.data.ImageFrequency
import com.androidharness.app.data.SearchDepth
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.tools.WebFetchTool
import com.androidharness.app.tools.WebSearchTool
import com.androidharness.app.workspace.FileFs
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin + byte-equality tests for the prepareRun worldbook and
 * scoped-tool extractions: the native worldbook match / volatile tail /
 * stable ephemeral pin live in RunWorldbook and the run-scoped Chat
 * research trio in ScopedRunTools, both behind Host seams carrying the
 * engine's own dependencies. AgentEngine only delegates. The pinned
 * insertion bytes and tool schemas are frozen-prefix material, so a
 * pin-key, tail-join, match-input or tool-construction drift must fail
 * in CI, not silently re-bill warm chats.
 */
class PrepareRunPiecesExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test fun engineDelegatesAndBodiesMovedVerbatim() {
        val engine = source("AgentEngine.kt")
        val worldbook = source("RunWorldbook.kt")
        val scoped = source("ScopedRunTools.kt")

        assertEquals(1, engine.split("RunWorldbook.prepare(").size - 1)
        assertEquals(1, engine.split("ScopedRunTools.build(").size - 1)
        assertTrue(engine.contains("RunWorldbook.Host(frozenSystemCache, worldBookFallbacks)"))
        assertTrue(engine.contains("ScopedRunTools.Host(registry, chatOnlyTools)"))
        assertTrue(engine.contains("scopedTools.extra { preparedRef.visionAvailable }"))

        // Moved bodies are gone from the engine (the estimateFor scoped
        // trio is a separate call site and stays).
        assertFalse(engine.contains("WorldBook.load(workspace"))
        assertFalse(engine.contains("wb-ephemeral|"))
        assertFalse(engine.contains("dynamicEphemeral"))

        // Verbatim literals, in order, in the new homes.
        val worldbookLiterals = listOf(
            "replySettings.worldBookEnabled",
            "conversation.personalizationEnabled",
            "WorldBook.load(workspace, host.worldBookFallbacks())",
            ".takeLast(101).map { it.text }",
            "conversation.agent?.id",
            "worldBookPlan.reasons[it] != \"always\"",
            ".filter { it.isNotBlank() }.joinToString(\"\\n\\n\")",
            "host.frozenSystemCache.pinText(",
            "\"wb-ephemeral|\${injection.target}|\${injection.depth}|\"",
            "injection.entryIds.joinToString(\",\")",
        )
        var at = -1
        for (literal in worldbookLiterals) {
            val next = worldbook.indexOf(literal, at + 1)
            assertTrue("missing or out of order: $literal", next > at)
            at = next
        }
        val scopedLiterals = listOf(
            "host.registry.get(\"web_search\")",
            "?.forDepth(searchDepth,",
            "ImageFrequency.ALWAYS",
            "host.registry.get(\"web_fetch\")",
            "?.forBudget(scopedSearch?.budget())",
            "host.chatOnlyTools.firstOrNull { it.name == \"browser_read\" }",
        )
        assertTrue(scoped.contains(
            "listOfNotNull(search, fetch, browser?.forImageInput(visionAvailable))"))
        at = -1
        for (literal in scopedLiterals) {
            val next = scoped.indexOf(literal, at + 1)
            assertTrue("missing or out of order: $literal", next > at)
            at = next
        }
    }

    private fun writeEntries(root: File, alwaysContent: String) {
        val file = File(root, ".harness/skills/worldbook/entries.json")
        file.parentFile.mkdirs()
        file.writeText(
            """
            {"version":2,"groups":[{"id":"core","name":"Core","entries":[
              {"id":"always-aside","title":"Always aside","keywords":[],"always":true,
               "content":"$alwaysContent","injection_target":"assistant","injection_depth":1},
              {"id":"dragon-aside","title":"Dragon aside","keywords":["dragon"],"always":false,
               "content":"Dynamic dragon aside.","injection_target":"assistant"},
              {"id":"dragon-note","title":"Dragon note","keywords":["dragon"],"always":false,
               "content":"Dragon tail note."}
            ]}]}
            """.trimIndent(),
        )
    }

    private fun prepare(
        host: RunWorldbook.Host,
        root: File,
        agentContextEnabled: Boolean = true,
        settings: AppSettings = AppSettings(),
        conversation: ConversationConfig = ConversationConfig(kind = ConversationKind.CHAT),
    ): RunWorldbook.Plan = runBlocking {
        RunWorldbook.prepare(
            host, agentContextEnabled, settings, conversation, FileFs(root),
            listOf(ChatMessage(Role.USER, "Tell me about the dragon")), "session-1",
        )
    }

    @Test fun worldbookTailAndStablePinBytes() {
        val root = Files.createTempDirectory("prepare-run-worldbook").toFile()
        writeEntries(root, "Pinned always aside.")
        val host = RunWorldbook.Host(FrozenSystemCache(null)) { emptyList() }

        val first = prepare(host, root)
        // Dynamic assistant entry rides the volatile tail with the user
        // note; the always entry stays an anchored ephemeral insertion.
        // The always entry sits at depth 1: ephemeral sections group by
        // (target, depth), so at depth 0 it would merge into the dynamic
        // entry's injection and ride the tail with it, unpinned.
        assertTrue(first.tail.contains("Dynamic dragon aside."))
        assertTrue(first.tail.contains("Dragon tail note."))
        assertFalse(first.tail.contains("Pinned always aside."))
        assertEquals(1, first.stable.ephemeral.size)
        assertTrue(first.stable.ephemeral.single().text.contains("Pinned always aside."))
        assertEquals(listOf("always-aside"), first.stable.ephemeral.single().entryIds)

        // A rename/edit landing while the chat is warm cannot rewrite
        // the pinned insertion bytes; the unpinned plan sees new text.
        writeEntries(root, "Edited always aside.")
        val second = prepare(host, root)
        assertTrue(second.plan.ephemeral.any { it.text.contains("Edited always aside.") })
        assertEquals(first.stable.ephemeral, second.stable.ephemeral)
        assertEquals(first.tail, second.tail)
    }

    @Test fun worldbookGatesSkipLoad() {
        val root = Files.createTempDirectory("prepare-run-worldbook-gates").toFile()
        writeEntries(root, "Pinned always aside.")
        var fallbackReads = 0
        val host = RunWorldbook.Host(FrozenSystemCache(null)) { fallbackReads++; emptyList() }

        for (plan in listOf(
            prepare(host, root, agentContextEnabled = false),
            prepare(host, root, settings = AppSettings(worldBookEnabled = false)),
            prepare(host, root, conversation = ConversationConfig(
                kind = ConversationKind.CHAT, personalizationEnabled = false)),
        )) {
            assertTrue(plan.plan.entries.isEmpty())
            assertEquals("", plan.tail)
            assertTrue(plan.stable.ephemeral.isEmpty())
        }
        assertEquals(0, fallbackReads)
    }

    @Test fun scopedToolsShareBudgetAndStayChatOnly() {
        val client = OkHttpClient()
        val registry = ToolRegistry(listOf(WebSearchTool(client), WebFetchTool(client)))
        val host = ScopedRunTools.Host(registry, emptyList())

        val chat = ScopedRunTools.build(
            host, ConversationConfig(kind = ConversationKind.CHAT),
            SearchDepth.DEEP, ImageFrequency.DEFAULT,
        )
        assertEquals("web_search", chat.search?.name)
        assertEquals("web_fetch", chat.fetch?.name)
        assertNull(chat.browser)
        // Fetch shares the search tool's turn budget instance.
        assertSame(chat.search?.budget(), chat.fetch?.let { scopedFetchBudget(it) })
        assertEquals(listOf("web_search", "web_fetch"), chat.extra { true }.map { it.name })

        val code = ScopedRunTools.build(
            host, ConversationConfig(kind = ConversationKind.CODE),
            SearchDepth.DEEP, ImageFrequency.DEFAULT,
        )
        assertNull(code.search)
        assertNull(code.fetch)
        assertNull(code.browser)
        assertTrue(code.extra { true }.isEmpty())
    }

    // WebFetchTool's budget is private; identity is proven through the
    // shared SearchSourceBudget the search tool reports and the fetch
    // tool was constructed with via forBudget in the extracted body,
    // pinned verbatim above. This helper only reads the search side.
    private fun scopedFetchBudget(fetch: WebFetchTool): Any? =
        fetch.javaClass.getDeclaredField("readBudget").apply { isAccessible = true }.get(fetch)
}
