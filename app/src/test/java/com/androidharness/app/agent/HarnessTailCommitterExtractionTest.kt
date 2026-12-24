package com.androidharness.app.agent

import com.androidharness.app.config.ConfigRunContext
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.config.HookResult
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.SuppliedMemory
import com.androidharness.app.data.ConversationConfig
import com.androidharness.app.skills.SkillStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin + byte-equality tests for the harness-context commit
 * extraction (the prepareRun/runSystemPrompt/commitHarnessContext
 * prefix-orchestration cluster's safest piece): the commit/tail body
 * lives in HarnessTailCommitter behind a one-member Host seam,
 * AgentEngine only delegates with its own universalMemory and the
 * round's tail text/stable sections, and every committed/tail byte is
 * identical to the in-engine code. Committed section bytes join the
 * cached prefix, so a wording or separator drift must fail in CI, not
 * silently re-bill every warm chat.
 */
class HarnessTailCommitterExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    private fun runContext(): ConfigRunContext {
        val dir = Files.createTempDirectory("harness-tail-test").toFile()
        return ConfigRunContext(
            HarnessConfig(),
            SkillStore(emptyMap(), dir, { null }, { emptySet() }),
        )
    }

    @Test
    fun engineDelegatesWithOwnUniversalMemoryAsHost() {
        val engine = source("AgentEngine.kt")
        assertEquals(
            1,
            Regex("HarnessTailCommitter\\.Host\\(universalMemory\\)")
                .findAll(engine).count(),
        )
        assertTrue(engine.contains("round.tailText, round.stableSections"))
        assertEquals(1, Regex("fun commitHarnessContext\\(").findAll(engine).count())
        // The commit/tail body no longer lives in the engine.
        assertFalse(engine.contains("HookEvents.PROMPT"))
        assertFalse(engine.contains("appendIfChanged(working"))
        assertFalse(engine.contains("var volatileTailText = round"))
        val committer = source("HarnessTailCommitter.kt")
        val literals = listOf(
            "PromptBlocks.loopTail(loopStage, loopNote)",
            "hook(com.androidharness.app.config.HookEvents.PROMPT",
            "put(\"agent\", runContext.agent); put(\"iteration\", iterations)",
            "host.universalMemory?.promptBlock(sessionId, memoryQuery,",
            "maxChars = memoryChars(), countUse = countMemoryUse()) else null",
            "(\"memory\" to PromptBlocks.stableBlock(conversation.isChat, memoryBlock))",
            "HarnessContext.appendIfChanged(working, section, text)",
            "HookTailText.build(startNotes, runContext.drainInstructions(), before.instructions, firstRound = iterations == 1)",
            "text = \"<harness-context>\\n\${it.trimStart()}\\n</harness-context>\", ephemeral = true",
        )
        var at = -1
        for (literal in literals) {
            val next = committer.indexOf(literal)
            assertTrue("missing or out of order: $literal", next > at)
            at = next
        }
    }

    @Test
    fun disabledContextTailBytesAreExactAndNothingCommits() = runBlocking {
        val working = mutableListOf(ChatMessage(role = Role.USER, text = "hi"))
        val notices = mutableListOf("early")
        val suppliedIn = listOf(SuppliedMemory("1", "fact"))
        var hookCalls = 0
        var memoryEvals = 0
        val events = mutableListOf<AgentEvent>()
        val tail = HarnessTailCommitter.commitHarnessContext(
            host = HarnessTailCommitter.Host(null),
            roundTailText = "A",
            stableSections = listOf("env" to "ENV-BYTES"),
            loopStage = LoopGuardStage.ANSWER_ONLY,
            loopNote = "note",
            pendingTailNotes = "P",
            pendingNudgeTail = "N",
            agentContextEnabled = false,
            hooksActive = true,
            hook = { _, _ -> hookCalls++; HookResult() },
            earlyNotices = notices,
            conversation = ConversationConfig(),
            sessionId = "s",
            memoryQuery = "q",
            memoryChars = { memoryEvals++; 100 },
            countMemoryUse = { memoryEvals++; true },
            working = working,
            worldBookTail = "WB",
            startNotes = "\n\nSTART",
            runContext = runContext(),
            iterations = 1,
            suppliedMemoriesIn = suppliedIn,
        ) { events += it }
        val expected = "A\n\n# Loop guard\nnote" +
            " Give the substantive final answer now from evidence already gathered, leading with the outcome, findings, changes, and verification, and state what remains unverified. Task list status is at most one short trailing line; never status only. Do not call tools other than a final todo_write to close the task list silently; any other tool call this round will stop the turn." +
            "PN"
        assertEquals(expected, tail.text)
        assertEquals(Role.USER, tail.message?.role)
        assertEquals("<harness-context>\n$expected\n</harness-context>", tail.message?.text)
        assertEquals(true, tail.message?.ephemeral)
        assertEquals(suppliedIn, tail.suppliedMemories)
        assertEquals(1, working.size)
        assertEquals(listOf("early"), notices)
        assertEquals(0, hookCalls)
        assertEquals(0, memoryEvals)
        assertTrue(events.isEmpty())
    }

    @Test
    fun blankTailHasNoMessage() = runBlocking {
        val tail = HarnessTailCommitter.commitHarnessContext(
            host = HarnessTailCommitter.Host(null),
            roundTailText = "",
            stableSections = emptyList(),
            loopStage = LoopGuardStage.NONE,
            loopNote = "",
            pendingTailNotes = "",
            pendingNudgeTail = "",
            agentContextEnabled = false,
            hooksActive = false,
            hook = { _, _ -> HookResult() },
            earlyNotices = mutableListOf(),
            conversation = ConversationConfig(),
            sessionId = "s",
            memoryQuery = "",
            memoryChars = { 0 },
            countMemoryUse = { false },
            working = mutableListOf(),
            worldBookTail = "",
            startNotes = "",
            runContext = runContext(),
            iterations = 1,
            suppliedMemoriesIn = emptyList(),
        ) {}
        assertEquals("", tail.text)
        assertNull(tail.message)
    }

    @Test
    fun enabledContextCommitsSectionOnceWithExactBytes() = runBlocking {
        val working = mutableListOf(ChatMessage(role = Role.USER, text = "hi"))
        val notices = mutableListOf("early")
        var memoryEvals = 0
        val events = mutableListOf<AgentEvent>()
        suspend fun commit(): HarnessTailCommitter.HarnessTail =
            HarnessTailCommitter.commitHarnessContext(
                host = HarnessTailCommitter.Host(null),
                roundTailText = "TAIL",
                stableSections = listOf("env" to "ENV-BYTES"),
                loopStage = LoopGuardStage.NONE,
                loopNote = "",
                pendingTailNotes = "",
                pendingNudgeTail = "",
                agentContextEnabled = true,
                hooksActive = false,
                hook = { _, _ -> HookResult() },
                earlyNotices = notices,
                conversation = ConversationConfig(),
                sessionId = "s",
                memoryQuery = "q",
                // Safe-call arguments: with no memory repository these
                // must not evaluate, exactly as in the engine.
                memoryChars = { memoryEvals++; 100 },
                countMemoryUse = { memoryEvals++; true },
                working = working,
                worldBookTail = "WB",
                startNotes = "\n\nSTART",
                runContext = runContext(),
                iterations = 1,
                suppliedMemoriesIn = listOf(SuppliedMemory("1", "fact")),
            ) { events += it }
        val tail = commit()
        assertEquals("TAIL\n\nWB\n\nSTART", tail.text)
        assertEquals(
            "<harness-context>\nTAIL\n\nWB\n\nSTART\n</harness-context>",
            tail.message?.text,
        )
        // Supplied memories reset when the context path runs.
        assertTrue(tail.suppliedMemories.isEmpty())
        assertEquals(0, memoryEvals)
        assertTrue(notices.isEmpty())
        assertEquals(2, working.size)
        val committed = working[1]
        assertEquals(Role.SYSTEM, committed.role)
        assertEquals(
            "[Harness context v1 section=env sha256=${FrozenSystemCache.sha256("ENV-BYTES")}]\n" +
                "Stable harness context (env). Where this conflicts with an earlier env harness context message, this newer one wins.\n" +
                "<harness-context>\nENV-BYTES\n</harness-context>",
            committed.text,
        )
        assertEquals(
            listOf<AgentEvent>(
                AgentEvent.Notice("early"),
                AgentEvent.ToolMessageCommitted(committed),
            ),
            events,
        )
        // Same section bytes again: no re-commit, no new event.
        events.clear()
        commit()
        assertEquals(2, working.size)
        assertTrue(events.isEmpty())
    }

    @Test
    fun promptHookFiresWithAgentAndIterationAndStartNotesAreRoundOneOnly() = runBlocking {
        var hookName: String? = null
        var hookEvent: JsonObject? = null
        val tail = HarnessTailCommitter.commitHarnessContext(
            host = HarnessTailCommitter.Host(null),
            roundTailText = "TAIL",
            stableSections = emptyList(),
            loopStage = LoopGuardStage.NONE,
            loopNote = "",
            pendingTailNotes = "",
            pendingNudgeTail = "",
            agentContextEnabled = true,
            hooksActive = true,
            hook = { name, event ->
                hookName = name
                hookEvent = event
                HookResult(instructions = "HOOKNOTE")
            },
            earlyNotices = mutableListOf(),
            conversation = ConversationConfig(),
            sessionId = "s",
            memoryQuery = "",
            memoryChars = { 0 },
            countMemoryUse = { false },
            working = mutableListOf(),
            worldBookTail = "",
            startNotes = "\n\nSTART",
            runContext = runContext(),
            iterations = 2,
            suppliedMemoriesIn = emptyList(),
        ) {}
        assertEquals(com.androidharness.app.config.HookEvents.PROMPT, hookName)
        assertEquals("{\"agent\":\"default\",\"iteration\":2}", hookEvent.toString())
        assertEquals("TAIL\n\nHOOKNOTE", tail.text)
    }
}
