package com.androidharness.app.data

import com.androidharness.app.agent.ThinkingLevel
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionalModelsTest {
    private val main = ProviderConfig("main", "Main", ProviderType.OPENAI_COMPAT, "https://example.com/v1", "main-model")
    private val cheap = ProviderConfig("cheap", "Cheap", ProviderType.OPENAI_COMPAT, "https://cheap.example.com/v1", "cheap-model")
    private val providers = listOf(main, cheap)

    private fun resolve(
        function: FunctionalFunction,
        config: FunctionalModelsConfig,
    ) = FunctionalModelResolver.resolve(function, config, providers, main, ThinkingLevel.LOW, 4096)

    @Test
    fun `unset function inherits exactly`() {
        val resolved = resolve(FunctionalFunction.MEMORY, FunctionalModelsConfig())
        assertEquals(FunctionalSource.INHERITED, resolved.source)
        assertEquals(main, resolved.config)
        assertEquals(ThinkingLevel.LOW, resolved.thinking)
        assertEquals(4096, resolved.maxTokens)
        assertNull(resolved.temperature)
        assertTrue(resolved.fallbackChain.isEmpty())
    }

    @Test
    fun `override picks provider model thinking temperature and tokens`() {
        val config = FunctionalModelsConfig(models = mapOf(
            "memory" to FunctionalModelConfig(
                providerId = "cheap", model = "tiny", thinkingLevel = "off",
                temperature = 0.2, maxTokens = 1024, options = mapOf("k" to "v")),
        ))
        val resolved = resolve(FunctionalFunction.MEMORY, config)
        assertEquals(FunctionalSource.FUNCTIONAL, resolved.source)
        assertEquals("cheap", resolved.config.id)
        assertEquals("tiny", resolved.config.model)
        assertEquals(ThinkingLevel.OFF, resolved.thinking)
        assertEquals(0.2, resolved.temperature!!, 0.0)
        assertEquals(1024, resolved.maxTokens)
        assertEquals("v", resolved.options["k"])
    }

    @Test
    fun `model only override keeps inherited provider`() {
        val config = FunctionalModelsConfig(models = mapOf(
            "chat" to FunctionalModelConfig(model = "other-model")))
        val resolved = resolve(FunctionalFunction.CHAT, config)
        assertEquals("main", resolved.config.id)
        assertEquals("other-model", resolved.config.model)
    }

    @Test
    fun `missing provider falls back to functional fallback chain`() {
        val config = FunctionalModelsConfig(
            models = mapOf("code" to FunctionalModelConfig(providerId = "gone", model = "x")),
            fallbacks = mapOf("code" to listOf(
                FunctionalModelConfig(providerId = "also-gone"),
                FunctionalModelConfig(providerId = "cheap", model = "backup"),
            )),
        )
        val resolved = resolve(FunctionalFunction.CODE, config)
        assertEquals(FunctionalSource.FALLBACK, resolved.source)
        assertEquals("cheap", resolved.config.id)
        assertEquals("backup", resolved.config.model)
    }

    @Test
    fun `missing provider without fallback inherits`() {
        val config = FunctionalModelsConfig(models = mapOf(
            "vision" to FunctionalModelConfig(providerId = "gone")))
        val resolved = resolve(FunctionalFunction.VISION, config)
        assertEquals(FunctionalSource.INHERITED, resolved.source)
        assertEquals(main, resolved.config)
    }

    @Test
    fun `fallback chain excludes primary and unresolvable entries`() {
        val config = FunctionalModelsConfig(
            models = mapOf("planning" to FunctionalModelConfig(providerId = "main", model = "main-model")),
            fallbacks = mapOf("planning" to listOf(
                FunctionalModelConfig(providerId = "main", model = "main-model"),
                FunctionalModelConfig(providerId = "gone"),
                FunctionalModelConfig(providerId = "cheap"),
            )),
        )
        val resolved = resolve(FunctionalFunction.PLANNING, config)
        assertEquals(listOf("cheap"), resolved.fallbackChain.map { it.id })
    }

    @Test
    fun `harness json layers over settings per function`() {
        val settings = FunctionalModelsConfig(models = mapOf(
            "chat" to FunctionalModelConfig(providerId = "main"),
            "code" to FunctionalModelConfig(providerId = "main"),
        ))
        val harness = FunctionalModelsConfig.fromHarnessJson(Json.parseToJsonElement(
            """{"functional_models":{"code":{"provider_id":"cheap","model":"coder",
                "thinking_level":"high","temperature":0.1,"max_tokens":2048,
                "options":{"voice":"alloy"}}},
               "functional_fallbacks":{"code":[{"provider_id":"main"}]}}"""
        ).jsonObject)
        val merged = settings.mergedWith(harness)
        assertEquals("main", merged.forFunction(FunctionalFunction.CHAT)?.providerId)
        val code = merged.forFunction(FunctionalFunction.CODE)
        assertEquals("cheap", code?.providerId)
        assertEquals("coder", code?.model)
        assertEquals(ThinkingLevel.HIGH, code?.thinking())
        assertEquals(0.1, code?.temperature!!, 0.0)
        assertEquals(2048, code?.maxTokens)
        assertEquals("alloy", code?.options?.get("voice"))
        assertEquals(1, merged.fallbacksFor(FunctionalFunction.CODE).size)
    }

    @Test
    fun `encode decode round trip and sanitization`() {
        val config = FunctionalModelsConfig(models = mapOf(
            "audio" to FunctionalModelConfig(providerId = " groq ", model = " whisper ",
                temperature = 9.0, maxTokens = -5, thinkingLevel = "bogus")))
        val decoded = FunctionalModelsConfig.decode(FunctionalModelsConfig.encode(config))
        val audio = decoded.forFunction(FunctionalFunction.AUDIO)
        assertEquals("groq", audio?.providerId)
        assertEquals("whisper", audio?.model)
        assertEquals(2.0, audio?.temperature!!, 0.0)
        assertNull(audio?.maxTokens)
        assertNull(audio?.thinking())
        assertEquals(FunctionalModelsConfig(), FunctionalModelsConfig.decode("not json"))
        assertEquals(FunctionalModelsConfig(), FunctionalModelsConfig.decode(null))
    }

    @Test
    fun `all ten functions have stable keys`() {
        assertEquals(
            listOf("chat", "code", "audio", "vision", "web_search", "planning",
                "execution", "tool_calls", "memory", "assistant"),
            FunctionalFunction.entries.map { it.key })
    }

    private val metaSpark = ProviderConfig(
        "meta", "Meta Spark", ProviderType.OPENAI_RESPONSES,
        "https://api.meta.ai/v1", "muse-spark-1.3")

    @Test
    fun `meta aux defaults set only unset memory and assistant`() {
        val config = FunctionalModelsConfig(models = mapOf(
            "chat" to FunctionalModelConfig(providerId = "main", model = "main-model"),
            "code" to FunctionalModelConfig(providerId = "main", model = "coder"),
            "planning" to FunctionalModelConfig(providerId = "main", model = "planner"),
            "execution" to FunctionalModelConfig(providerId = "main", model = "exec"),
            "assistant" to FunctionalModelConfig(providerId = "cheap", model = "tiny"),
        ))
        val next = MetaAuxEmberDefaults.apply(config, listOf(main, metaSpark))!!
        // Unset aux defaults to Ember on the Meta provider (key reused).
        assertEquals("meta", next.forFunction(FunctionalFunction.MEMORY)?.providerId)
        assertEquals("muse-ember-1.1", next.forFunction(FunctionalFunction.MEMORY)?.model)
        // Explicit aux override preserved.
        assertEquals("cheap", next.forFunction(FunctionalFunction.ASSISTANT)?.providerId)
        assertEquals("tiny", next.forFunction(FunctionalFunction.ASSISTANT)?.model)
        // Main functions never downgraded.
        assertEquals("main-model", next.forFunction(FunctionalFunction.CHAT)?.model)
        assertEquals("coder", next.forFunction(FunctionalFunction.CODE)?.model)
        assertEquals("planner", next.forFunction(FunctionalFunction.PLANNING)?.model)
        assertEquals("exec", next.forFunction(FunctionalFunction.EXECUTION)?.model)
        // Nothing left to default on a second apply.
        assertNull(MetaAuxEmberDefaults.apply(next, listOf(main, metaSpark)))
    }

    @Test
    fun `meta aux defaults require exact meta origin`() {
        val lookalikes = listOf(
            metaSpark.copy(id = "a", baseUrl = "https://api.meta.ai.example.com/v1"),
            metaSpark.copy(id = "b", baseUrl = "http://api.meta.ai/v1"),
            metaSpark.copy(id = "c", baseUrl = "https://api.meta.ai:8443/v1"),
            metaSpark.copy(id = "d", baseUrl = "https://api.meta.ai/v2"),
            metaSpark.copy(id = "e", type = ProviderType.ANTHROPIC),
        )
        assertNull(MetaAuxEmberDefaults.apply(FunctionalModelsConfig(), lookalikes))
        // Trailing slash and explicit default port still count as Meta.
        val ok = metaSpark.copy(baseUrl = "https://api.meta.ai:443/v1/")
        val next = MetaAuxEmberDefaults.apply(FunctionalModelsConfig(), listOf(ok))!!
        assertEquals("muse-ember-1.1", next.forFunction(FunctionalFunction.ASSISTANT)?.model)
    }

    @Test
    fun `meta aux defaults prefer enabled ember provider`() {
        val disabledEmber = metaSpark.copy(
            id = "ember-off", model = "muse-ember-1.1", enabled = false)
        val enabledEmber = metaSpark.copy(id = "ember-on", model = "muse-ember-1.1")
        val picked = MetaAuxEmberDefaults.findMetaProvider(
            listOf(metaSpark, disabledEmber, enabledEmber))
        assertEquals("ember-on", picked?.id)
        assertNull(MetaAuxEmberDefaults.apply(FunctionalModelsConfig(), listOf(main, cheap)))
    }
}
