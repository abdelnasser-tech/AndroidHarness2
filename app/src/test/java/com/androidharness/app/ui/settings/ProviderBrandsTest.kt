package com.androidharness.app.ui.settings

import com.androidharness.app.llm.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderBrandsTest {
    private val brands = ProviderBrands.filterNotNull()

    @Test fun a2agentSitsAtTheVeryTopAndIsTheOnlyPinnedBrand() {
        assertEquals("A2Agent", brands.first().label)
        assertEquals(listOf("A2Agent"), brands.filter { it.pinned }.map { it.label })
        assertEquals("OpenRouter", brands.drop(1).first().label)
    }

    @Test fun a2agentUsesTheGatewayRootThatServesChatCompletionsAndModelsApi() {
        val a2agent = brands.single { it.label == "A2Agent" }
        assertEquals(ProviderType.OPENAI_COMPAT, a2agent.type)
        // The request URL is baseUrl + /chat/completions, so the version prefix
        // belongs in the stored base URL.
        assertEquals("https://api.a2agent.me/v1", a2agent.baseUrl)
        assertTrue(a2agent.needsKey)
        assertNotNull("A new brand needs its badge", a2agent.badge)
    }

    @Test fun metaBrandsSplitSparkAndEmber11WithPrices() {
        val spark = brands.single { it.suggestedModel == "muse-spark-1.3" }
        val ember = brands.single { it.suggestedModel == "muse-ember-1.1" }
        for (meta in listOf(spark, ember)) {
            assertEquals(ProviderType.OPENAI_RESPONSES, meta.type)
            assertEquals("https://api.meta.ai/v1", meta.baseUrl)
            assertTrue(meta.needsKey)
            assertNotNull("A new brand needs its badge", meta.badge)
        }
        assertTrue(spark.label.contains("$1.25"))
        assertTrue(ember.label.contains("$0.07"))
        assertTrue(brands.none { it.suggestedModel == "muse-ember-1.0" })
    }

    @Test fun openAiCompatibleBrandsStoreACompleteV1BaseUrl() {
        brands.filter { it.type == ProviderType.OPENAI_COMPAT }.forEach {
            assertTrue("${it.label} must end at /v1", it.baseUrl.trimEnd('/').endsWith("/v1"))
        }
    }

    @Test fun curatedBrandsStayListableDespiteTheFetchedDirectory() {
        // These are compiled in, so a fetched models.dev refresh can never
        // remove or reorder them, and every row needs a unique key.
        assertEquals(brands.size, brands.map { it.label }.distinct().size)
        assertTrue(brands.size >= 11)
    }
}
