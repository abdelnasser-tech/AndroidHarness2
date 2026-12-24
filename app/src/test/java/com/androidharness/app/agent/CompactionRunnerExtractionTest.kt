package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.LlmProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.ToolSchema
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Source pin + behavior tests for the compact() extraction: the fold
 * lives in CompactionRunner behind the Host seam, AgentEngine only
 * delegates with its own members as providers, and the fold steps,
 * economics literals, event order, and error strings moved verbatim —
 * no threshold, summary-prompt, or cache-prefix change may ride along
 * with the extraction.
 */
class CompactionRunnerExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun engineDelegatesWithOwnMembersAsHost() {
        val engine = source("AgentEngine.kt")
        assertTrue(engine.contains("private suspend fun compact("))
        assertTrue(engine.contains("CompactionRunner.compact(compactionHost(), provider, config, apiKey, working,"))
        assertEquals(1, Regex("CompactionRunner\\.compact\\(").findAll(engine).count())
        for (wiring in listOf(
            "providerFactory = providerFactory",
            "cavemanSettings = cavemanSettings",
            "functionalProviders = functionalProviders",
            "functionalApiKey = functionalApiKey",
            "learnContextLimit = learnContextLimit",
            "stallSettingMs = { stallSettingMs() }",
            "imageEstimateTokens = IMAGE_ESTIMATE_TOKENS",
        )) {
            assertTrue(wiring, engine.contains(wiring))
        }
        // The fold itself no longer lives in the engine.
        assertFalse(engine.contains("Summarizing earlier messages"))
        assertFalse(engine.contains("Compaction failed:"))
        // The per-image estimate the host carries is unchanged.
        assertEquals(1_024, AgentEngine.IMAGE_ESTIMATE_TOKENS)
    }

    @Test
    fun foldStepsAndEconomicsMovedVerbatim() {
        val runner = source("CompactionRunner.kt")
        val steps = listOf(
            "host.learnContextLimit(overflow.key, it)",
            "emit(AgentEvent.Notice(overflow.notice()))",
            "emit(AgentEvent.Compacting(\"Summarizing earlier messages…\"))",
            "com.androidharness.app.data.FunctionalModelResolver.resolve(",
            "ChatContextPolicy.summaryLimit(configuredContextTokens,",
            "HistoryCompactor.acceptedSummaryChars(summaryContextTokens)",
            "AutoCompaction.retainedBudgetTokens(",
            "AutoCompaction.retainedCount(",
            "HistoryCompactor.summarize(memoryProvider, memoryConfig, memoryKey, older, summaryContextTokens, sessionId,",
            "emit(AgentEvent.Compacted(summary, keepCount,",
            "listOf(ContextHygiene.summaryMessage(summary)) + working.takeLast(keepCount)",
        )
        var at = -1
        for (step in steps) {
            val next = runner.indexOf(step)
            assertTrue(step, next > at)
            at = next
        }
        for (literal in listOf(
            "host.imageEstimateTokens",
            "charsPerToken = if (sameWire) charsPerToken else 3.0",
            "cacheClass = \"compaction\"",
            "stallTimeoutMs = host.stallSettingMs()",
            "catch (e: CancellationException) { throw e }",
            "catch (e: TaskPaused) { throw e }",
        )) {
            assertTrue(literal, runner.contains(literal))
        }
    }

    private val provider = object : LlmProvider {
        override fun streamChat(
            config: ProviderConfig,
            apiKey: String,
            systemPrompt: String,
            messages: List<ChatMessage>,
            tools: List<ToolSchema>,
            options: RequestOptions,
        ): Flow<StreamEvent> = emptyFlow()
    }

    private val config = ProviderConfig(
        id = "p", name = "P", type = ProviderType.OPENAI_COMPAT,
        baseUrl = "https://example.invalid/v1", model = "m",
    )

    private fun host(
        learned: MutableList<Pair<String, Int>> = mutableListOf(),
        settings: suspend () -> AppSettings,
    ) = CompactionRunner.Host(
        providerFactory = { provider },
        cavemanSettings = settings,
        functionalProviders = { emptyList() },
        functionalApiKey = { null },
        learnContextLimit = { key, limit -> learned += key to limit },
        stallSettingMs = { 60_000L },
        imageEstimateTokens = AgentEngine.IMAGE_ESTIMATE_TOKENS,
    )

    private fun compact(
        host: CompactionRunner.Host,
        chat: Boolean,
        overflow: ContextOverflow.Recovery = ContextOverflow.Recovery(),
        events: MutableList<AgentEvent>,
    ): List<ChatMessage>? = runBlocking {
        CompactionRunner.compact(
            host, provider, config, "key",
            working = listOf(ChatMessage(Role.USER, "hi")),
            configuredContextTokens = 100_000, sessionId = "s", chat = chat,
            compactThreshold = 90_000, overflow = overflow,
        ) { events += it }
    }

    @Test
    fun forceCompactionLearnsAndNoticesBeforeCompacting() {
        val learned = mutableListOf<Pair<String, Int>>()
        val events = mutableListOf<AgentEvent>()
        val result = compact(
            host(learned) { throw IllegalStateException("boom") },
            chat = false,
            overflow = ContextOverflow.Recovery(
                learned = 50_000, forceCompaction = true, key = "p|m"),
            events = events,
        )
        assertNull(result)
        assertEquals(listOf("p|m" to 50_000), learned)
        assertEquals(3, events.size)
        val notice = events[0] as AgentEvent.Notice
        assertTrue(notice.text.startsWith("The provider accepts at most "))
        assertTrue(notice.text.endsWith("Compacting earlier messages and sending again."))
        assertEquals(AgentEvent.Compacting("Summarizing earlier messages…"), events[1])
        assertEquals(
            AgentEvent.Error(
                "Compaction failed: boom. History was kept. Retry /compact or choose another model."),
            events[2],
        )
    }

    @Test
    fun chatFailureWordingIsUnchanged() {
        val events = mutableListOf<AgentEvent>()
        val result = compact(
            host { throw IllegalStateException("boom") }, chat = true, events = events)
        assertNull(result)
        assertEquals(
            listOf(
                AgentEvent.Compacting("Summarizing earlier messages…"),
                AgentEvent.Error(
                    "Compaction failed: boom. History was kept. Try sending again or choose another model."),
            ),
            events,
        )
    }

    @Test
    fun cancellationAndPauseAreRethrown() {
        for (failure in listOf<Throwable>(CancellationException("stop"), TaskPaused("paused"))) {
            val events = mutableListOf<AgentEvent>()
            try {
                compact(host { throw failure }, chat = false, events = events)
                fail("expected ${failure.javaClass.simpleName} to propagate")
            } catch (e: Throwable) {
                assertTrue(e === failure)
            }
            // Only the Compacting announcement preceded the failure.
            assertEquals(
                listOf(AgentEvent.Compacting("Summarizing earlier messages…")), events)
        }
    }
}
