package com.androidharness.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Cost honesty: a price is quoted only when a rate is actually known.
 * The old keyword heuristic invented rates for unknown models, and
 * Meta's own models were missing from the table entirely, so
 * muse-ember-1.1 estimated at the generic fallback instead of its
 * list rate on every surface except the cache footer.
 */
class ModelPricesHonestyTest {
    @Before fun noCatalog() { ModelsDev.replaceForTesting(emptyMap()) }

    @Test fun metaModelsPriceAtListRatesWithoutCatalog() {
        // 1M uncached input + 1M output at Ember 1.1 list rates.
        assertEquals(0.42, ModelPrices.estimate("muse-ember-1.1", 1_000_000, 1_000_000)!!, 1e-9)
        // Fully cached input bills at the cache-read rate, not a
        // generic fraction of an invented input price.
        assertEquals(0.002, ModelPrices.estimate(
            "muse-ember-1.1", 1_000_000, 0, cachedTokens = 1_000_000)!!, 1e-9)
        assertEquals(1.25, ModelPrices.costFor("muse-spark-1.3")!!.input, 1e-9)
        assertEquals(4.00, ModelPrices.costFor("muse-wonder-1.0")!!.input, 1e-9)
    }

    @Test fun ember10TierSizesOneRequestNotAnAggregate() {
        // A single 300k request crosses the long-context tier.
        assertEquals(0.09, ModelPrices.estimateAt(
            "muse-ember-1.0", 300_000, 0, atMillis = 0L)!!, 1e-9)
        // An aggregated 300k total does not prove any request crossed
        // it, so aggregates keep the standard tier.
        assertEquals(0.03, ModelPrices.estimate("muse-ember-1.0", 300_000, 0)!!, 1e-9)
        assertEquals(0.03, ModelPrices.estimateSplit("muse-ember-1.0", 300_000, 0)!!, 1e-9)
    }

    @Test fun unknownModelsHaveNoPriceInsteadOfAKeywordGuess() {
        for (model in listOf(
            "some-unlisted-model", "acme-flash-9000", "acme-opus-max",
            "tiny-mini-nano", "claude", "gpt", "o", "my-sonnet-clone",
        )) {
            assertNull(model, ModelPrices.costFor(model))
            assertNull(model, ModelPrices.estimate(model, 1_000_000, 1_000_000))
        }
    }

    @Test fun staticTableStillMatchesVendorPrefixesAndDateSuffixes() {
        assertEquals(3.0, ModelPrices.costFor("anthropic/claude-sonnet-4")!!.input, 1e-9)
        assertEquals(3.0, ModelPrices.costFor("claude-sonnet-4-20250514")!!.input, 1e-9)
        assertEquals(0.25, ModelPrices.costFor("openai/gpt-5-mini")!!.input, 1e-9)
    }

    @Test fun unpublishedCacheWriteRateIsUnknownNotFree() {
        // Meta publishes no cache-write rate; writes on Ember cannot
        // be priced, while a write-free request prices normally.
        assertNull(ModelPrices.estimate(
            "muse-ember-1.1", 100_000, 0, cacheWriteTokens = 50_000))
        assertEquals(0.007, ModelPrices.estimate("muse-ember-1.1", 100_000, 0)!!, 1e-9)
    }

    @Test fun bogusCacheSplitIsClampedToBilledInput() {
        // cached > input (legacy totals) charges at most the prompt.
        assertEquals(0.002, ModelPrices.estimate(
            "muse-ember-1.1", 1_000_000, 0, cachedTokens = 5_000_000)!!, 1e-9)
        assertEquals(0.0, ModelPrices.estimate(
            "muse-ember-1.1", -10, -10, cachedTokens = -5)!!, 1e-9)
    }

    @Test fun freeAndLocalStayZero() {
        assertEquals(0.0, ModelPrices.estimate("acme/model-x:free", 1_000_000, 1_000_000)!!, 0.0)
        assertEquals(0.0, ModelPrices.costFor("local-model:qwen-05b")!!.input, 0.0)
    }
}
