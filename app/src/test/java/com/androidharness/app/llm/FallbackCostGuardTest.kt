package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FallbackCostGuardTest {
    private val ember = ProviderConfig("meta", "Meta", ProviderType.OPENAI_COMPAT,
        "https://api.meta.ai/v1", "muse-ember-1.1")
    private val spark = ember.copy(model = "muse-spark-1.3")
    private val wonder = ember.copy(model = "muse-wonder-1.0")
    private val unknown = ProviderConfig("x", "Mystery", ProviderType.OPENAI_COMPAT,
        "https://unknown.example/v1", "mystery-1")
    private val quota = StreamEvent.Failure("quota exhausted", 429, "insufficient_quota", false)
    // About 10k estimated tokens, so the Ember to Spark hop clears the extra-cost floor.
    private val history = listOf(ChatMessage(Role.USER, "x".repeat(40_000)))

    @Test fun `ember to spark at real context size is expensive`() {
        val assessment = FallbackCostGuard.assess(ember, spark, 343_158)
        assertTrue(assessment.expensive)
        assertEquals(1.25 / 0.07, assessment.multiplier!!, 0.01)
        assertEquals((1.25 - 0.07) * 343_158 / 1_000_000.0, assessment.extraCostUsd!!, 0.001)
        assertTrue(assessment.warningText().contains("Cost warning"))
        assertTrue(assessment.warningText().contains("cold"))
    }

    @Test fun `cheaper or tiny hops do not warn`() {
        assertFalse(FallbackCostGuard.assess(spark, ember, 343_158).needsGuard)
        assertFalse(FallbackCostGuard.assess(ember, spark, 1_000).expensive)
        assertFalse(FallbackCostGuard.assess(ember, ember.copy(), 343_158).needsGuard)
    }

    @Test fun `unknown destination price needs guard but is never guessed`() {
        val assessment = FallbackCostGuard.assess(ember, unknown, 343_158)
        assertTrue(assessment.unknownDestinationPrice)
        assertTrue(assessment.needsGuard)
        assertNull(assessment.multiplier)
        assertTrue(assessment.warningText().contains("no known list price"))
        // Unknown primary too: nothing to compare, no invented warning.
        assertFalse(FallbackCostGuard.assess(unknown, wonder, 343_158).needsGuard)
    }

    @Test fun `free local to paid is expensive without a multiplier`() {
        val local = ProviderConfig("local-model:gemma", "Local", ProviderType.OPENAI_COMPAT, "", "gemma")
        val assessment = FallbackCostGuard.assess(local, spark, 343_158)
        assertTrue(assessment.expensive)
        assertNull(assessment.multiplier)
        assertTrue(assessment.warningText().contains("free local"))
    }

    @Test fun `old policy json defaults to warn and mode round trips`() {
        val old = FallbackPolicy.decode("""{"enabled":true,"targets":[],"retries":2}""")
        assertEquals(ExpensiveFallbackMode.WARN, old.expensiveFallback)
        val confirm = old.copy(expensiveFallback = ExpensiveFallbackMode.CONFIRM)
        assertEquals(confirm, FallbackPolicy.decode(FallbackPolicy.encode(confirm)))
    }

    private fun router(requests: MutableList<String>) = FallbackProvider(
        factory = { object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> = flow {
                requests += config.model
                if (config.model == ember.model) emit(quota)
                else { emit(StreamEvent.TextDelta("continued")); emit(StreamEvent.Done()) }
            }
        } },
        resolve = { target -> ember.copy(model = target.model) },
        keyFor = { "key" },
        sleep = {},
    )

    private fun policy(mode: ExpensiveFallbackMode) = FallbackPolicy(
        enabled = true,
        targets = listOf(FallbackTarget("meta", spark.model)),
        retries = 0,
        expensiveFallback = mode,
    )

    @Test fun `warn mode switches but the notice carries the cost warning`() = runBlocking(
        FallbackRun { policy(ExpensiveFallbackMode.WARN) }) {
        val requests = mutableListOf<String>()
        val result = router(requests).streamChat(ember, "key", "system", history, emptyList(), RequestOptions()).toList()
        assertEquals(listOf(ember.model, spark.model), requests)
        val changed = result.filterIsInstance<StreamEvent.ProviderChanged>().single()
        assertTrue(changed.reason.contains("Cost warning"))
        assertTrue(changed.reason.contains("18x"))
    }

    @Test fun `confirm mode without a handler blocks the expensive hop`() = runBlocking(
        FallbackRun { policy(ExpensiveFallbackMode.CONFIRM) }) {
        val requests = mutableListOf<String>()
        val result = router(requests).streamChat(ember, "key", "system", history, emptyList(), RequestOptions()).toList()
        assertEquals(listOf(ember.model), requests)
        assertTrue(result.none { it is StreamEvent.ProviderChanged })
        val failure = result.filterIsInstance<StreamEvent.Failure>().single()
        assertTrue(failure.message.contains("was not confirmed"))
        assertFalse(failure.retryable!!)
    }

    @Test fun `confirm mode asks the handler and honors approval`() {
        var asked: FallbackCostAssessment? = null
        runBlocking(FallbackRun(confirmExpensive = { asked = it; true }) {
            policy(ExpensiveFallbackMode.CONFIRM)
        }) {
            val requests = mutableListOf<String>()
            val result = router(requests).streamChat(ember, "key", "system", history, emptyList(), RequestOptions()).toList()
            assertEquals(listOf(ember.model, spark.model), requests)
            assertTrue(result.filterIsInstance<StreamEvent.ProviderChanged>().single().reason.contains("Cost warning"))
        }
        assertNotNull(asked)
        assertTrue(asked!!.expensive)
    }

    @Test fun `allow mode keeps the silent switch`() = runBlocking(
        FallbackRun { policy(ExpensiveFallbackMode.ALLOW) }) {
        val requests = mutableListOf<String>()
        val result = router(requests).streamChat(ember, "key", "system", history, emptyList(), RequestOptions()).toList()
        assertEquals(listOf(ember.model, spark.model), requests)
        assertFalse(result.filterIsInstance<StreamEvent.ProviderChanged>().single().reason.contains("Cost warning"))
    }
}
