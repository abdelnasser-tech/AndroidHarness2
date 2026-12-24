package com.androidharness.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsDevTest {

    private val sample = """
    {
      "openai": {
        "id": "openai", "name": "OpenAI", "api": "https://api.openai.com/v1", "npm": "@ai-sdk/openai-compatible",
        "models": {
          "gpt-5.6": {
            "id": "gpt-5.6", "reasoning": true,
            "limit": {"context": 1048576, "output": 131072},
            "cost": {"input": 1.25, "output": 10.0, "cache_read": 0.3125, "cache_write": 1.25},
            "reasoning_options": [{"type":"effort","values":["none","low","medium","high","xhigh","max"]}]
          }
        }
      },
      "anthropic": {
        "id": "anthropic", "name": "Anthropic", "api": "https://api.anthropic.com", "npm": "@ai-sdk/anthropic",
        "models": {
          "claude-sonnet-4-5": {
            "id": "claude-sonnet-4-5", "reasoning": true,
            "cost": {"input": 3.0, "output": 15.0, "cache_read": 0.3, "cache_write": 3.75},
            "reasoning_options": [{"type":"budget_tokens","min":1024,"max":31999}]
          }
        }
      },
      "openrouter": {
        "id": "openrouter", "name": "OpenRouter", "api": "https://openrouter.ai/api/v1", "npm": "@openrouter/ai-sdk-provider",
        "models": {
          "deepseek/deepseek-v4-flash": {
            "id": "deepseek/deepseek-v4-flash", "reasoning": true,
            "cost": {"input": 0.14, "output": 0.28, "cache_read": 0.028},
            "reasoning_options": [{"type":"toggle"},{"type":"effort","values":["high","xhigh"]}]
          },
          "z-ai/glm-5.2": {
            "id": "z-ai/glm-5.2", "reasoning": true,
            "reasoning_options": [{"type":"toggle"}]
          },
          "meta-llama/llama-3.3-70b-instruct": {
            "id": "meta-llama/llama-3.3-70b-instruct", "reasoning": false,
            "reasoning_options": []
          }
        }
      }
    }
    """.trimIndent()

    @Test fun `budget minimum is retained from the catalog`() {
        assertEquals(1024, ModelsDev.parse(sample).entries.getValue("anthropic").getValue("claude-sonnet-4-5").budgetMin)
    }

    @Test
    fun `parse extracts effort vocabularies budgets toggles and non-reasoners`() {
        val parsed = ModelsDev.parse(sample).entries
        assertEquals(setOf("openai", "anthropic", "openrouter"), parsed.keys)

        with(parsed["openai"]!!.getValue("gpt-5.6")) {
            assertEquals(true, reasoning)
            assertEquals(listOf("none", "low", "medium", "high", "xhigh", "max"), effortValues)
            assertEquals(1.25, cost!!.input, 0.001)
            assertEquals(10.0, cost!!.output, 0.001)
            assertEquals(0.3125, cost!!.cacheRead!!, 0.001)
        }
        with(parsed["anthropic"]!!.getValue("claude-sonnet-4-5")) {
            assertTrue(budgetTokens)
            assertEquals(31999, budgetMax)
            assertEquals(3.0, cost!!.input, 0.001)
            assertEquals(15.0, cost!!.output, 0.001)
        }
        with(parsed["openrouter"]!!.getValue("z-ai/glm-5.2")) {
            assertTrue(toggle)
            assertNull(effortValues)
            assertNull(cost)
        }
        assertEquals(false, parsed["openrouter"]!!.getValue("meta-llama/llama-3.3-70b-instruct").reasoning)
    }

    @Test
    fun `missing or invalid cache rates parse as unknown never invented`() {
        val parsed = ModelsDev.parse(sample).entries
        // deepseek-v4-flash publishes cache_read only: write stays null,
        // not the old invented 1.0x input.
        val deepseek = parsed["openrouter"]!!.getValue("deepseek/deepseek-v4-flash").cost!!
        assertEquals(0.028, deepseek.cacheRead!!, 1e-9)
        assertNull(deepseek.cacheWrite)
        val odd = ModelsDev.parse("""
        {"p": {"id": "p", "name": "P", "models": {
          "none": {"id": "none", "cost": {"input": 2.0, "output": 4.0}},
          "zero": {"id": "zero", "cost": {"input": 2.0, "output": 4.0, "cache_read": 0, "cache_write": 0}},
          "bad": {"id": "bad", "cost": {"input": 2.0, "output": 4.0, "cache_read": -1, "cache_write": "x"}}
        }}}
        """.trimIndent()).entries.getValue("p")
        assertNull(odd.getValue("none").cost!!.cacheRead)
        assertNull(odd.getValue("none").cost!!.cacheWrite)
        // Explicit zero is a published rate, distinct from absent.
        assertEquals(0.0, odd.getValue("zero").cost!!.cacheRead!!, 0.0)
        assertEquals(0.0, odd.getValue("zero").cost!!.cacheWrite!!, 0.0)
        assertNull(odd.getValue("bad").cost!!.cacheRead)
        assertNull(odd.getValue("bad").cost!!.cacheWrite)
    }

    @Test
    fun `entry matches exact ids and vendor-prefix suffixes both ways`() {
        ModelsDev.replaceForTesting(ModelsDev.parse(sample).entries)
        try {
            // Exact hit.
            assertEquals(true, ModelsDev.entry("openai", "gpt-5.6")!!.reasoning)
            // User config carries no vendor prefix, catalog id has one.
            assertEquals("deepseek", ModelsDev.entry("openrouter", "deepseek-v4-flash")!!.let { "deepseek" })
            // User config carries a prefix the catalog key lacks.
            assertEquals(31999, ModelsDev.entry("anthropic", "anthropic/claude-sonnet-4-5")!!.budgetMax)
            // Unknown provider key or model → null (shipped table decides).
            assertNull(ModelsDev.entry(null, "gpt-5.6"))
            assertNull(ModelsDev.entry("openai", "nonexistent-model"))
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test
    fun `findCost resolves pricing from catalog and ModelPrices calculates accurately`() {
        ModelsDev.replaceForTesting(ModelsDev.parse(sample).entries)
        try {
            val cost = ModelsDev.findCost("openrouter", "deepseek-v4-flash")
            assertEquals(0.14, cost!!.input, 0.001)
            assertEquals(0.28, cost.output, 0.001)

            // 1,000,000 input tokens + 1,000,000 output tokens on deepseek-v4-flash
            val estimate = ModelPrices.estimate(
                model = "deepseek/deepseek-v4-flash",
                totalInputTokens = 1_000_000L,
                outputTokens = 1_000_000L,
                providerKey = "openrouter",
            )
            assertEquals(0.42, estimate!!, 0.001)

            // Fallback estimation for offline / unlisted models
            val fallback = ModelPrices.estimate(
                model = "claude-3-5-sonnet",
                totalInputTokens = 1_000_000L,
                outputTokens = 1_000_000L,
            )
            assertEquals(18.0, fallback!!, 0.001)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test
    fun `findCost skips a free reseller listing and prices at the first charged match`() {
        // kenari lists glm-5-3-flash at $0/$0 ahead of the paid providers in
        // catalog order; a paying user's session must not estimate to zero.
        val freeFirst = """
        {
          "kenari": {
            "id": "kenari", "name": "Kenari", "npm": "@ai-sdk/openai-compatible",
            "models": {"glm-5-3-flash": {"id": "glm-5-3-flash", "cost": {"input": 0, "output": 0}}}
          },
          "tokengo": {
            "id": "tokengo", "name": "TokenGo", "npm": "@ai-sdk/openai-compatible",
            "models": {"glm-5-3-flash": {"id": "glm-5-3-flash", "cost": {"input": 0.075, "output": 0.025, "cache_read": 0.015}}}
          }
        }
        """.trimIndent()
        ModelsDev.replaceForTesting(ModelsDev.parse(freeFirst).entries)
        try {
            val cost = ModelsDev.findCost(null, "glm-5-3-flash")!!
            assertEquals(0.075, cost.input, 1e-9)
            assertEquals(0.025, cost.output, 1e-9)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test
    fun `findCost keeps a genuine zero when every listing is free`() {
        val allFree = """
        {
          "aa": {
            "id": "aa", "name": "AA", "npm": "@ai-sdk/openai-compatible",
            "models": {"m-1": {"id": "m-1", "cost": {"input": 0, "output": 0}}}
          },
          "bb": {
            "id": "bb", "name": "BB", "npm": "@ai-sdk/openai-compatible",
            "models": {"m-1": {"id": "m-1", "cost": {"input": 0, "output": 0}}}
          }
        }
        """.trimIndent()
        ModelsDev.replaceForTesting(ModelsDev.parse(allFree).entries)
        try {
            val cost = ModelsDev.findCost(null, "m-1")!!
            assertEquals(0.0, cost.input, 1e-9)
            assertEquals(0.0, cost.output, 1e-9)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test
    fun `explicit free variants price at zero and never borrow the paid sibling`() {
        // Device evidence Dec 19, 2026: deepseek-v4.1-flash:free (Token Harbor,
        // 29.8M tokens) estimated $1.55 and z-ai/glm-5.3:free (OpenRouter,
        // 127.8k tokens) estimated $0.13, because findCost skipped zero
        // listings and suffix/substring-matched the paid models, and the
        // static table matched the deepseek-v4.1 prefix.
        val paidSiblings = """
        {
          "openrouter": {
            "id": "openrouter", "name": "OpenRouter", "npm": "@openrouter/ai-sdk-provider",
            "models": {
              "deepseek/deepseek-v4.1-flash": {"id": "deepseek/deepseek-v4.1-flash", "cost": {"input": 0.30, "output": 1.20}},
              "z-ai/glm-5.3": {"id": "z-ai/glm-5.3", "cost": {"input": 1.0, "output": 4.0}}
            }
          }
        }
        """.trimIndent()
        ModelsDev.replaceForTesting(ModelsDev.parse(paidSiblings).entries)
        try {
            assertEquals(0.0, ModelsDev.findCost(null, "deepseek-v4.1-flash:free")!!.input, 0.0)
            assertEquals(0.0, ModelsDev.findCost("openrouter", "z-ai/glm-5.3:free")!!.input, 0.0)
            assertEquals(0.0, ModelPrices.estimate("deepseek-v4.1-flash:free", 29_800_000, 100_000)!!, 0.0)
            assertEquals(0.0, ModelPrices.estimate("z-ai/glm-5.3:free", 127_800, 1_000)!!, 0.0)
            // Paid siblings still price normally.
            assertTrue(ModelPrices.estimate("deepseek-v4.1-flash", 1_000_000, 0)!! > 0.0)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
        // Even with no catalog at all, the static table must not price :free.
        assertEquals(0.0, ModelPrices.estimate("deepseek-v4.1-flash:free", 1_000_000, 1_000_000)!!, 0.0)
    }

    @Test
    fun `exact provider entry may override a free variant but other providers may not`() {
        val exactCharged = """
        {
          "tokenharbor": {
            "id": "tokenharbor", "name": "Token Harbor", "npm": "@ai-sdk/openai-compatible",
            "models": {"m-1:free": {"id": "m-1:free", "cost": {"input": 0.05, "output": 0.10}}}
          },
          "other": {
            "id": "other", "name": "Other", "npm": "@ai-sdk/openai-compatible",
            "models": {"m-1": {"id": "m-1", "cost": {"input": 9.0, "output": 9.0}}}
          }
        }
        """.trimIndent()
        ModelsDev.replaceForTesting(ModelsDev.parse(exactCharged).entries)
        try {
            assertEquals(0.05, ModelsDev.findCost("tokenharbor", "m-1:free")!!.input, 1e-9)
            assertEquals(0.0, ModelsDev.findCost(null, "m-1:free")!!.input, 0.0)
            assertEquals(0.0, ModelsDev.findCost("other", "m-1:free")!!.input, 0.0)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test
    fun `free detection is suffix scoped not substring`() {
        assertTrue(ModelsDev.isExplicitFreeModel("deepseek-v4.1-flash:free"))
        assertTrue(ModelsDev.isExplicitFreeModel("kilo-auto/free"))
        assertTrue(ModelsDev.isExplicitFreeModel("model-free"))
        assertFalse(ModelsDev.isExplicitFreeModel("freedom-model"))
        assertFalse(ModelsDev.isExplicitFreeModel("free-model"))
        assertFalse(ModelsDev.isExplicitFreeModel("deepseek-v4.1-flash"))
        assertFalse(ModelsDev.isExplicitFreeModel(null))
    }

    @Test
    fun `provider key mapping covers the major endpoints`() {
        assertEquals("openrouter", ModelsDev.providerKeyFor("https://openrouter.ai/api/v1"))
        assertEquals("anthropic", ModelsDev.providerKeyFor("https://api.anthropic.com"))
        assertEquals("google", ModelsDev.providerKeyFor("https://generativelanguage.googleapis.com/v1beta"))
        assertEquals("zhipuai", ModelsDev.providerKeyFor("https://open.bigmodel.cn/api/paas/v4"))
        assertEquals("moonshotai-cn", ModelsDev.providerKeyFor("https://api.moonshot.cn/v1"))
        assertNull(ModelsDev.providerKeyFor("http://127.0.0.1:11434/v1"))
        assertNull(ModelsDev.providerKeyFor(null))
        // Exact HTTPS origin only: http, userinfo, lookalike, and path forms
        // must not borrow a known provider identity.
        assertNull(ModelsDev.providerKeyFor("http://api.openai.com/v1"))
        assertNull(ModelsDev.providerKeyFor("http://openrouter.ai/api/v1"))
        assertNull(ModelsDev.providerKeyFor("https://api.openai.com@gateway.example.com/v1"))
        assertNull(ModelsDev.providerKeyFor("https://api.openai.com.example.com/v1"))
        assertNull(ModelsDev.providerKeyFor("https://gateway.example.com/api.openai.com/v1"))
        assertEquals("openai", ModelsDev.providerKeyFor("  https://api.openai.com/v1  "))
    }

    @Test
    fun `parse builds the searchable provider directory`() {
        val parsed = ModelsDev.parse(sample)
        val openai = parsed.providers.first { it.id == "openai" }
        assertEquals(ModelsDev.protocolFor(openai.npm), com.androidharness.app.llm.ProviderType.OPENAI_COMPAT)
        // Unsupported protocols stay off the add-provider list.
        assertNull(ModelsDev.protocolFor("@ai-sdk/amazon-bedrock"))
        assertEquals(com.androidharness.app.llm.ProviderType.ANTHROPIC, ModelsDev.protocolFor("@ai-sdk/anthropic"))
    }

    @Test
    fun `speakableProviders matches the add-provider directory filter`() {
        val parsed = ModelsDev.parse(sample)
        // openai/anthropic/openrouter are all curated brands, none speakable.
        assertEquals(emptyList<String>(), ModelsDev.speakableProviders(parsed.providers).map { it.id })
        // A gateway with a known protocol and no curated host survives.
        val extra = ModelsDev.ProviderInfo(
            id = "novagateway",
            name = "Nova Gateway",
            api = "https://api.novagateway.example.com/v1",
            npm = "@ai-sdk/openai-compatible",
            modelCount = 3,
        )
        assertEquals(
            listOf("novagateway"),
            ModelsDev.speakableProviders(parsed.providers + extra).map { it.id },
        )
        // A curated host name as a lookalike suffix or in a path is a
        // different provider and stays speakable.
        val lookalike = extra.copy(id = "lookalike", api = "https://openrouter.ai.example.com/v1")
        val inPath = extra.copy(id = "inpath", api = "https://gateway.example.com/openrouter.ai/v1")
        assertEquals(
            listOf("lookalike", "inpath"),
            ModelsDev.speakableProviders(listOf(lookalike, inPath)).map { it.id },
        )
    }

    @Test
    fun `providersFlow publishes load and replaceForTesting`() {
        ModelsDev.replaceForTesting(
            ModelsDev.parse(sample).entries,
            ModelsDev.parse(sample).providers,
        )
        try {
            assertEquals(
                ModelsDev.providers().map { it.id },
                ModelsDev.providersFlow.value.map { it.id },
            )
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
        assertEquals(emptyList<String>(), ModelsDev.providersFlow.value.map { it.id })
    }

    @Test
    fun `provider key resolves from stored display name only when unambiguous`() {
        val meta = ProviderConfig("meta", "Meta", ProviderType.OPENAI_RESPONSES,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val openai = ProviderConfig("openai", "OpenAI", ProviderType.OPENAI_COMPAT,
            "https://api.openai.com/v1", "gpt-5")
        assertEquals("openai",
            ModelsDev.providerKeyForDisplayName("OpenAI", listOf(meta, openai)))
        // A display name is not a URL: the old providerKeyFor(name)
        // call always returned null for every aggregate row.
        assertNull(ModelsDev.providerKeyFor("OpenAI"))
        // Renamed/deleted and duplicated names stay unknown.
        assertNull(ModelsDev.providerKeyForDisplayName("Gone", listOf(meta, openai)))
        val dupe = openai.copy(id = "openai-2", baseUrl = "https://openrouter.ai/api/v1")
        assertNull(ModelsDev.providerKeyForDisplayName("OpenAI", listOf(openai, dupe)))
    }
}
