package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for god-object slice 3: routed-provider and engine
 * wiring live in EngineWiring.kt as AppContainer extensions, the
 * container only delegates, and the behavior-bearing literals
 * (fallback consent, key/destination rules, snapshot dirs) moved
 * verbatim — no routing, wire, or cache-prefix change may ride
 * along with the extraction.
 */
class EngineWiringExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAndKeepsCallSites() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains(
            "fun routedProvider(): com.androidharness.app.llm.LlmProvider = buildRoutedProvider()"))
        assertTrue(app.contains("val engine: AgentEngine = buildEngine()"))
        // Delegate definition only; external call sites are unchanged.
        assertEquals(1, Regex("fun routedProvider\\(\\)").findAll(app).count())
        assertFalse(app.contains("FallbackProvider("))
        assertFalse(app.contains("prefix-snapshots"))
    }

    @Test
    fun movedWiringIsVerbatim() {
        val moved = source("EngineWiring.kt")
        for (literal in listOf(
            "internal fun AppContainer.buildRoutedProvider()",
            "internal fun AppContainer.buildEngine(): AgentEngine = AgentEngine(",
            "factory = ProviderFactory::create",
            "A configured fallback target is explicit user consent.",
            "providers.harnessApiKey()",
            "config.effectiveApiKey(providers.apiKey(config.id))",
            "HarnessProvider.pool[config.model]?.baseUrl ?: config.baseUrl",
            "StreamRetrier.stallTimeoutMs(settings.settings.first().streamStallTimeoutSeconds)",
            "providerFactory = { routedProvider() }",
            "\"prefix-snapshots\"",
            "\"keepalive-prefix\"",
            "canAccess = ::canRecallChat",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }
}
