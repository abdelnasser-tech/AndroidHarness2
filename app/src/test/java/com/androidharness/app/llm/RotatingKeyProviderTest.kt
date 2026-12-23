package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class RotatingKeyProviderTest {
    private val config = ProviderConfig("pool", "Fixture", ProviderType.OPENAI_COMPAT, "https://provider.invalid", "model")
    private fun pool(rotate: Boolean = true) = ProviderKeyPool(listOf(ProviderApiKey("a", value = "alpha-key"), ProviderApiKey("b", value = "beta-key")), rotate)
    private fun provider(block: suspend FlowCollector<StreamEvent>.(String) -> Unit) = object : LlmProvider {
        override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String, messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions) = flow { block(apiKey) }
    }

    @Test fun sameSessionClassAndModelRetryTheSameKeyWithoutMutatingTheSavedPool() = runBlocking {
        val keys = mutableListOf<String>(); val saved = pool()
        val rotating = RotatingKeyProvider(provider { key -> keys += key; emit(StreamEvent.Done()) }, { saved })
        val options = RequestOptions(cacheKey = "sticky-session-1")
        repeat(3) { rotating.streamChat(config, "stale-caller-key", "sys", emptyList(), emptyList(), options).toList() }
        // Sticky, not round-robin: one key serves every retry of the scope.
        assertEquals(3, keys.size)
        assertEquals(1, keys.toSet().size)
        assertEquals(saved, pool())
    }

    @Test fun distinctSessionsSpreadAcrossThePoolAndEachStaysSticky() = runBlocking {
        val cfg = config.copy(id = "pool-spread-${System.nanoTime()}")
        val bySession = mutableMapOf<String, MutableList<String>>()
        var current = ""
        val rotating = RotatingKeyProvider(provider { key ->
            bySession.getOrPut(current) { mutableListOf() } += key; emit(StreamEvent.Done())
        }, { pool() })
        repeat(24) { i ->
            current = "session-$i"
            repeat(2) {
                rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(),
                    RequestOptions(cacheKey = current)).toList()
            }
        }
        assertTrue(bySession.values.all { it.size == 2 && it.toSet().size == 1 })
        // Hash assignment spreads scopes over both keys; no cursor needed.
        assertEquals(setOf("alpha-key", "beta-key"), bySession.values.map { it.first() }.toSet())
    }

    @Test fun failoverSuccessIsLearnedAndStartsTheNextRequest() = runBlocking {
        val cfg = config.copy(id = "pool-learn-${System.nanoTime()}")
        val keys = mutableListOf<String>(); var calls = 0
        val rotating = RotatingKeyProvider(provider { key ->
            keys += key; calls++
            if (calls == 1) emit(StreamEvent.Failure("rejected", 401))
            else emit(StreamEvent.Done())
        }, { pool() })
        val options = RequestOptions(cacheKey = "learn-session")
        rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(), options).toList()
        assertEquals(2, keys.size)
        assertTrue(keys[0] != keys[1])
        val learned = keys[1]
        keys.clear()
        rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(), options).toList()
        // The learned failover key starts directly; the rejected starter
        // is not tried first again.
        assertEquals(listOf(learned), keys)
    }

    @Test fun learnedKeyPersistsAcrossStoreReloadAndLeadsCatalogOrder() = runBlocking {
        val cfg = config.copy(id = "pool-persist-${System.nanoTime()}")
        val file = java.io.File.createTempFile("cache-state", ".tsv")
        try {
            CacheStateStore.installFile(file)
            var calls = 0; val keys = mutableListOf<String>()
            val rotating = RotatingKeyProvider(provider { key ->
                keys += key; calls++
                if (calls == 1) emit(StreamEvent.Failure("limited", 429)) else emit(StreamEvent.Done())
            }, { pool() })
            rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(),
                RequestOptions(cacheKey = "persist-session")).toList()
            val learnedValue = keys[1]
            // Simulate process death: drop memory, reload from the file.
            CacheStateStore.clearForTest()
            CacheStateStore.installFile(file)
            val ordered = RotatingKeyProvider.orderedKeys(cfg.id, pool(), cfg.baseUrl)
            assertEquals(learnedValue, ordered.first().value)
            // Catalog order is cursor-free: repeated calls agree.
            assertEquals(ordered, RotatingKeyProvider.orderedKeys(cfg.id, pool(), cfg.baseUrl))
            keys.clear()
            rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(),
                RequestOptions(cacheKey = "persist-session")).toList()
            assertEquals(listOf(learnedValue), keys)
        } finally {
            CacheStateStore.clearForTest()
            file.delete()
        }
    }

    @Test fun metaFailoverSuccessIsLearnedForNextRequest() = runBlocking {
        val cfg = config.copy(
            id = "pool-meta-${System.nanoTime()}", baseUrl = "https://api.meta.ai/v1")
        val keys = mutableListOf<String>()
        val rotating = RotatingKeyProvider(provider { key ->
            keys += key
            if (key == "alpha-key") emit(StreamEvent.Failure("rejected", 401))
            else emit(StreamEvent.Done())
        }, { pool() })
        repeat(2) {
            rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(),
                RequestOptions(cacheKey = "meta-session")).toList()
        }
        // First request fails over; success learned with no TTL, second
        // starts on the working key instead of retrying dead slot 0.
        assertEquals(listOf("alpha-key", "beta-key", "beta-key"), keys)
    }

    @Test fun metaSingleKeySuccessIsLearnedBeforeASecondKeyExists() = runBlocking {
        val cfg = config.copy(
            id = "pool-meta-single-${System.nanoTime()}", baseUrl = "https://api.meta.ai/v1")
        var currentPool = ProviderKeyPool(
            listOf(ProviderApiKey("a", value = "alpha-key")), rotate = true)
        val keys = mutableListOf<String>()
        val rotating = RotatingKeyProvider(provider { key ->
            keys += key; emit(StreamEvent.Done())
        }, { currentPool })
        val options = RequestOptions(cacheKey = "meta-single-session")
        rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(), options).toList()
        // A second key is added ahead of the warmed one; the existing
        // session must stay on the key that warmed its cache.
        currentPool = ProviderKeyPool(listOf(
            ProviderApiKey("b", value = "beta-key"),
            ProviderApiKey("a", value = "alpha-key"),
        ), rotate = true)
        rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(), options).toList()
        assertEquals(listOf("alpha-key", "alpha-key"), keys)
    }

    @Test fun metaRotationOffFailoverSuccessIsLearned() = runBlocking {
        val cfg = config.copy(
            id = "pool-meta-off-${System.nanoTime()}", baseUrl = "https://api.meta.ai/v1")
        val keys = mutableListOf<String>()
        val rotating = RotatingKeyProvider(provider { key ->
            keys += key
            if (key == "alpha-key") emit(StreamEvent.Failure("rejected", 401))
            else emit(StreamEvent.Done())
        }, { pool(false) })
        repeat(2) {
            rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(),
                RequestOptions(cacheKey = "meta-off-session")).toList()
        }
        // Rotation off does not disable Meta failover learning: the second
        // request starts on the learned key, not dead slot 0.
        assertEquals(listOf("alpha-key", "beta-key", "beta-key"), keys)
    }

    @Test fun rotationOffStartsAtFirstKeyAndLearnsNothing() = runBlocking {
        val cfg = config.copy(id = "pool-off-${System.nanoTime()}")
        val keys = mutableListOf<String>()
        val rotating = RotatingKeyProvider(provider { key ->
            keys += key
            if (key == "alpha-key") emit(StreamEvent.Failure("rejected", 403))
            else emit(StreamEvent.Done())
        }, { pool(false) })
        repeat(2) {
            rotating.streamChat(cfg, "ignored", "sys", emptyList(), emptyList(),
                RequestOptions(cacheKey = "off-session")).toList()
        }
        assertEquals(listOf("alpha-key", "beta-key", "alpha-key", "beta-key"), keys)
    }

    @Test fun authenticationAndRateLimitsCanRecoverBeforeAnyResponseOutput() = runBlocking {
        for (status in listOf(401, 402, 403, 429)) {
            val keys = mutableListOf<String>()
            val rotating = RotatingKeyProvider(provider { key ->
                keys += key
                if (key == "alpha-key") emit(StreamEvent.Failure("rejected", status))
                else { emit(StreamEvent.TextDelta("Recovered")); emit(StreamEvent.Done()) }
            }, { pool(false) })
            val events = rotating.streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).toList()
            assertEquals(listOf("alpha-key", "beta-key"), keys)
            assertEquals(1, events.filterIsInstance<StreamEvent.Retrying>().size)
            assertEquals("Recovered", events.filterIsInstance<StreamEvent.TextDelta>().single().text)
            assertTrue(events.none { it is StreamEvent.Failure })
        }
    }

    @Test fun outputAndToolOrUsageEventsPreventReplayingARequestOnAnotherKey() = runBlocking {
        for (output in listOf(StreamEvent.TextDelta("partial"), StreamEvent.ThinkingDelta("thinking"),
            StreamEvent.ToolCallDelta("call", "shell", "{}"), StreamEvent.ToolCallBatch(emptyList()), StreamEvent.Usage(1, 1), StreamEvent.Done())) {
            var calls = 0
            val rotating = RotatingKeyProvider(provider { calls++; emit(output); emit(StreamEvent.Failure("limited", 429)) }, { pool(false) })
            val events = rotating.streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).toList()
            assertEquals(1, calls)
            assertEquals(1, events.filterIsInstance<StreamEvent.Failure>().size)
            assertTrue(events.none { it is StreamEvent.Retrying })
        }
    }

    @Test fun usageIsStampedWithTheKeyThatActuallyServedAfterFailover() = runBlocking {
        val rotating = RotatingKeyProvider(provider { key ->
            if (key == "alpha-key") emit(StreamEvent.Failure("rejected", 401))
            else {
                emit(StreamEvent.Batch(listOf(StreamEvent.TextDelta("ok"), StreamEvent.Usage(10, 2))))
                emit(StreamEvent.Done())
            }
        }, { pool(false) })
        val events = rotating.streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).toList()
        val usage = events.filterIsInstance<StreamEvent.Batch>().flatMap { it.events }
            .filterIsInstance<StreamEvent.Usage>().single()
        assertEquals("b", usage.keyId)
        assertEquals(1, usage.keySlot)
    }

    @Test fun exhaustionIsBoundedAndFailureMessagesNeverRevealAnySavedKey() = runBlocking {
        var calls = 0
        val rotating = RotatingKeyProvider(provider { calls++; emit(StreamEvent.Failure("alpha-key / beta-key", 401)) }, { pool(false) })
        val events = rotating.streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).toList()
        assertEquals(2, calls)
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertFalse(failure.message.contains("alpha-key")); assertFalse(failure.message.contains("beta-key"))
        assertEquals(401, failure.code)
    }

    @Test fun disabledKeysAndMalformedRequestsDoNotTriggerRecovery() = runBlocking {
        var calls = 0
        val delegate = provider { calls++; emit(StreamEvent.Failure("bad input", 400)) }
        val off = pool().copy(keys = pool().keys.map { it.copy(enabled = false) })
        assertEquals(1, RotatingKeyProvider(delegate, { off }).streamChat(config, "stale", "", emptyList(), emptyList(), RequestOptions()).toList().size)
        assertEquals(0, calls)
        RotatingKeyProvider(delegate, { pool(false) }).streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).toList()
        assertEquals(1, calls)
    }

    @Test fun batchedFailuresRecoverOnlyWhenNoEarlierBatchedOutputExists() = runBlocking {
        for (prefix in listOf(emptyList(), listOf(StreamEvent.TextDelta("partial")), listOf(StreamEvent.ToolCallDelta("call", "shell", "{}")))) {
            var calls = 0
            val rotating = RotatingKeyProvider(provider { key ->
                calls++
                if (key == "alpha-key") emit(StreamEvent.Batch(listOf(StreamEvent.Batch(prefix + StreamEvent.Failure("limited", 429)))))
                else emit(StreamEvent.TextDelta("recovered"))
            }, { pool(false) })
            val events = rotating.streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).toList()
            assertEquals(if (prefix.isEmpty()) 2 else 1, calls)
            assertEquals(prefix.isNotEmpty(), events.any { it is StreamEvent.Failure })
            if (prefix.isNotEmpty()) assertEquals(prefix.single(), events.first { it !is StreamEvent.KeySelected })
        }
    }

    @Test fun cancellationCancelsTheActiveRequestWithoutTryingAnotherKey() = runBlocking {
        val started = CompletableDeferred<Unit>(); var cancelled = false; var calls = 0
        val rotating = RotatingKeyProvider(provider {
            calls++; started.complete(Unit)
            try { awaitCancellation() } finally { cancelled = true }
        }, { pool() })
        val job = launch { rotating.streamChat(config, "ignored", "", emptyList(), emptyList(), RequestOptions()).collect() }
        started.await(); job.cancelAndJoin()
        assertTrue(cancelled); assertEquals(1, calls)
    }

    @Test fun orderedKeysNeverAdvancesAnyCursor() {
        val providerId = "catalog-${System.nanoTime()}"
        // Meta keeps saved order; non-Meta catalog order is stable across
        // calls instead of rotating, so a refresh burns no turn.
        repeat(3) {
            assertEquals(listOf("alpha-key", "beta-key"),
                RotatingKeyProvider.orderedKeys(providerId, pool(), "https://api.meta.ai/v1").map { it.value })
            assertEquals(listOf("alpha-key", "beta-key"),
                RotatingKeyProvider.orderedKeys(providerId, pool(), "https://gateway.example.com/v1").map { it.value })
        }
    }
}
