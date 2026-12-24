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

    @Test fun ember10AggregateSplitsLongContextTierSubset() {
        // Two requests: 300k input (long-context tier, 0.30/1M) and
        // 100k input (standard, 0.10/1M), 10k output each (tier
        // output 1.50/1M vs standard 0.50/1M). Blended at the
        // standard tier this read 0.05; the split prices each
        // request at the rate it actually billed.
        assertEquals(0.09 + 0.015 + 0.01 + 0.005, ModelPrices.estimateSplit(
            "muse-ember-1.0", 400_000, 20_000,
            longContextInputTokens = 300_000,
            longContextOutputTokens = 10_000)!!, 1e-9)
        // Cached long-context tokens bill at the tier cache-read
        // rate (0.012/1M), not the standard 0.004/1M.
        assertEquals(0.0036, ModelPrices.estimateSplit(
            "muse-ember-1.0", 300_000, 0, cachedTokens = 300_000,
            longContextInputTokens = 300_000,
            longContextCachedTokens = 300_000)!!, 1e-9)
        // No long-context subset: standard tier, as before.
        assertEquals(0.03, ModelPrices.estimateSplit(
            "muse-ember-1.0", 300_000, 0,
            longContextInputTokens = 0)!!, 1e-9)
        // Flat models ignore the subset entirely.
        assertEquals(0.021, ModelPrices.estimateSplit(
            "muse-ember-1.1", 300_000, 0,
            longContextInputTokens = 300_000)!!, 1e-9)
        // Unreported split stays unknown even with a tier subset.
        assertNull(ModelPrices.estimateSplit(
            "muse-ember-1.0", 400_000, 0,
            unreportedInputTokens = 100_000,
            longContextInputTokens = 300_000))
        // Cache writes in the tier subset at Meta's unpublished
        // write rate: unknown, never a partial total.
        assertNull(ModelPrices.estimateSplit(
            "muse-ember-1.0", 300_000, 0, cacheWriteTokens = 50_000,
            longContextInputTokens = 300_000,
            longContextCacheWriteTokens = 50_000))
        // Bogus subset larger than the total is clamped, not
        // double-counted.
        assertEquals(0.09, ModelPrices.estimateSplit(
            "muse-ember-1.0", 300_000, 0,
            longContextInputTokens = 900_000)!!, 1e-9)
    }

    @Test fun legacyAggregateWithoutUsageRowsProvesTierOrIsUnknown() {
        // Total at/under the threshold proves no request crossed it,
        // however many requests made the total: standard tier.
        assertEquals(0.015 + 0.005, ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 150_000, 10_000, requests = 5)!!, 1e-9)
        assertEquals(0.02, ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 200_000, 0, requests = 2)!!, 1e-9)
        // Exactly one request over the threshold billed at the tier
        // rate in full, output and cache reads included.
        assertEquals(0.09 + 0.015, ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 300_000, 10_000, requests = 1)!!, 1e-9)
        assertEquals(0.0036, ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 300_000, 0, cachedTokens = 300_000,
            requests = 1)!!, 1e-9)
        assertEquals(0.0600003, ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 200_001, 0, requests = 1)!!, 1e-9)
        // Several requests (or an unknown count) over the threshold
        // could be one tier request or many standard ones. The old
        // fallback chose standard; that invention is now unknown,
        // even when the total proves at least one request crossed.
        assertNull(ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 300_000, 0, requests = 2))
        assertNull(ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 300_000, 0, requests = 0))
        assertNull(ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 1_000_000, 0, requests = 3))
        assertNull(ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 200_001, 0, requests = 2))
        // Flat models price the aggregate as before at any size.
        assertEquals(0.021, ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.1", 300_000, 0, requests = 5)!!, 1e-9)
        // Provably-zero and unknown models keep their honesty rules.
        assertEquals(0.0, ModelPrices.estimateLegacyAggregate(
            "acme/model-x:free", 1_000_000, 1_000_000, requests = 9)!!, 0.0)
        assertNull(ModelPrices.estimateLegacyAggregate(
            "some-unlisted-model", 100_000, 0, requests = 1))
        // Unreported split and unpublished cache-write rate stay
        // unknown even where the tier itself is provable.
        assertNull(ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 300_000, 0, requests = 1,
            unreportedInputTokens = 100_000))
        assertNull(ModelPrices.estimateLegacyAggregate(
            "muse-ember-1.0", 300_000, 0, cacheWriteTokens = 50_000,
            requests = 1))
    }

    @Test fun legacySessionTotalsWithoutAttributionAreUnknownNotCurrentModel() {
        // Session totals store no model/provider and the current
        // selection is mutable, so unattributed totals are unknown
        // however priceable the selected model would be: flat-rate,
        // tier-provable, and even explicitly free selections must not
        // lend their rate to tokens another model may have served.
        assertNull(ModelPrices.estimateLegacySessionTotals(
            null, null, 300_000, 10_000, requests = 5))
        assertNull(ModelPrices.estimateLegacySessionTotals(
            null, null, 300_000, 0, cachedTokens = 300_000, requests = 1))
        assertNull(ModelPrices.estimateLegacySessionTotals(
            "", null, 100_000, 0, requests = 1))
        assertNull(ModelPrices.estimateLegacySessionTotals(
            "  ", "meta", 100_000, 0, requests = 1))
        // Bogus cached-only legacy totals still record tokens, so
        // they are unknown rather than provably zero.
        assertNull(ModelPrices.estimateLegacySessionTotals(
            null, null, 0, 0, cachedTokens = 50_000))
        // No tokens at all is the one provable case: exactly zero
        // under every model, attributed or not.
        assertEquals(0.0, ModelPrices.estimateLegacySessionTotals(
            null, null, 0, 0)!!, 0.0)
        assertEquals(0.0, ModelPrices.estimateLegacySessionTotals(
            "muse-ember-1.1", null, 0, 0, requests = 3)!!, 0.0)
        // Stored attribution prices exactly as before, Meta list
        // rates and long-context tier honesty included.
        assertEquals(0.021, ModelPrices.estimateLegacySessionTotals(
            "muse-ember-1.1", null, 300_000, 0, requests = 5)!!, 1e-9)
        assertEquals(0.09 + 0.015, ModelPrices.estimateLegacySessionTotals(
            "muse-ember-1.0", null, 300_000, 10_000, requests = 1)!!, 1e-9)
        assertNull(ModelPrices.estimateLegacySessionTotals(
            "muse-ember-1.0", null, 300_000, 0, requests = 2))
        assertEquals(0.0, ModelPrices.estimateLegacySessionTotals(
            "acme/model-x:free", null, 1_000_000, 1_000_000, requests = 9)!!, 0.0)
    }

    @Test fun unattributedRemainderCountsOnlyTokensNoRowAccountsFor() {
        // Fully row-backed totals have no legacy share.
        assertEquals(0L, ModelPrices.unattributedRemainderTokens(
            10_000, 1_000, 10_000, 1_000))
        // Legacy tokens alongside dated rows count per side.
        assertEquals(9_900L + 990L, ModelPrices.unattributedRemainderTokens(
            10_000, 1_000, 100, 10))
        assertEquals(500L, ModelPrices.unattributedRemainderTokens(
            10_000, 1_000, 10_000, 500))
        // Rows exceeding the totals invent no negative share and do
        // not offset the other side.
        assertEquals(0L, ModelPrices.unattributedRemainderTokens(
            100, 10, 10_000, 1_000))
        assertEquals(900L, ModelPrices.unattributedRemainderTokens(
            100, 1_000, 10_000, 100))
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

    @Test fun catalogEntryWithoutCacheRatesCannotPriceCachedTokens() {
        val catalog = """
        {"acme": {"id": "acme", "name": "Acme", "models": {
          "acme-1": {"id": "acme-1", "cost": {"input": 2.0, "output": 4.0}},
          "acme-2": {"id": "acme-2", "cost": {"input": 2.0, "output": 4.0, "cache_read": 0.5, "cache_write": 2.5}},
          "acme-free": {"id": "acme-free", "cost": {"input": 0, "output": 0}},
          "acme-out-only": {"id": "acme-out-only", "cost": {"input": 0, "output": 4.0, "cache_read": 0.5}}
        }}}
        """.trimIndent()
        ModelsDev.replaceForTesting(ModelsDev.parse(catalog).entries)
        try {
            // Uncached usage prices from the published input/output rates.
            assertEquals(6.0, ModelPrices.estimate(
                "acme-1", 1_000_000, 1_000_000, providerKey = "acme")!!, 1e-9)
            // Cached/write tokens at unpublished rates are unknown, not
            // the old invented 0.25x read / 1.0x write.
            assertNull(ModelPrices.estimate(
                "acme-1", 1_000_000, 0, cachedTokens = 1_000_000, providerKey = "acme"))
            assertNull(ModelPrices.estimate(
                "acme-1", 1_000_000, 0, cacheWriteTokens = 1_000_000, providerKey = "acme"))
            // Explicit cache rates price exactly: 0.5M read at 0.5 plus
            // 0.5M write at 2.5, no uncached input.
            assertEquals(1.5, ModelPrices.estimate(
                "acme-2", 1_000_000, 0, cachedTokens = 500_000,
                cacheWriteTokens = 500_000, providerKey = "acme")!!, 1e-9)
            // A zero listing stays zero even for cached tokens.
            assertEquals(0.0, ModelPrices.estimate(
                "acme-free", 1_000_000, 0, cachedTokens = 1_000_000, providerKey = "acme")!!, 0.0)
            // Positive cache-read rate on a zero-input listing cannot be
            // a multiplier of zero; unknown rather than silently free.
            assertNull(ModelPrices.estimate(
                "acme-out-only", 1_000_000, 0, cachedTokens = 1_000_000, providerKey = "acme"))
            assertEquals(4.0, ModelPrices.estimate(
                "acme-out-only", 1_000_000, 1_000_000, providerKey = "acme")!!, 1e-9)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
        }
    }

    @Test fun freeAndLocalStayZero() {
        assertEquals(0.0, ModelPrices.estimate("acme/model-x:free", 1_000_000, 1_000_000)!!, 0.0)
        assertEquals(0.0, ModelPrices.costFor("local-model:qwen-05b")!!.input, 0.0)
    }

    @Test fun metaTableMatchesVerifiedListRates() {
        // Verified per-1M list rates, 2026-12-24: input / cached / output.
        fun rates(model: String) = ModelsDev.metaCachePrices(model, 100_000)!!
        assertEquals(0.07, rates("muse-ember-1.1").input, 0.0)
        assertEquals(0.002, rates("muse-ember-1.1").read!!, 0.0)
        assertEquals(0.35, rates("muse-ember-1.1").output!!, 0.0)
        assertEquals(0.10, rates("muse-ember-1.0").input, 0.0)
        assertEquals(0.004, rates("muse-ember-1.0").read!!, 0.0)
        assertEquals(0.50, rates("muse-ember-1.0").output!!, 0.0)
        for (model in listOf("muse-spark-1.1", "muse-spark-1.2", "muse-spark-1.3")) {
            assertEquals(model, 1.25, rates(model).input, 0.0)
            assertEquals(model, 0.15, rates(model).read!!, 0.0)
            assertEquals(model, 4.25, rates(model).output!!, 0.0)
        }
        assertEquals(4.00, rates("muse-wonder-1.0").input, 0.0)
        assertEquals(0.20, rates("muse-wonder-1.0").read!!, 0.0)
        assertEquals(20.00, rates("muse-wonder-1.0").output!!, 0.0)
        // No Meta cache-write rate is published; unknown, never free.
        assertNull(rates("muse-ember-1.1").write)
    }

    @Test fun unreportedCacheSplitIsUnknownNotAnInventedMiss() {
        // Aggregate: 100k reported (90k cached) + 900k unreported.
        // Pricing the unreported share at full input invented a miss
        // the footer/dashboard call unknown.
        assertNull(ModelPrices.estimate(
            "muse-ember-1.1", 1_000_000, 0, cachedTokens = 90_000,
            unreportedInputTokens = 900_000))
        assertNull(ModelPrices.estimateSplit(
            "muse-ember-1.1", 1_000_000, 0, cachedTokens = 90_000,
            unreportedInputTokens = 900_000))
        // Live single request with no reported split: unknown.
        assertNull(ModelPrices.estimateAt(
            "muse-ember-1.1", 100_000, 0, atMillis = 0L, cacheReported = false))
        // Fully reported prices exactly as before.
        assertEquals(0.007, ModelPrices.estimateAt(
            "muse-ember-1.1", 100_000, 0, atMillis = 0L, cacheReported = true)!!, 1e-9)
        // Provably zero models stay zero whatever the split was.
        assertEquals(0.0, ModelPrices.estimate(
            "acme/model-x:free", 1_000_000, 1_000_000,
            unreportedInputTokens = 1_000_000)!!, 0.0)
    }
}
