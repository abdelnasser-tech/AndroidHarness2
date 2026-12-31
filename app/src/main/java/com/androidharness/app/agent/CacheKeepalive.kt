package com.androidharness.app.agent

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.androidharness.app.AppContainer
import com.androidharness.app.HarnessApp
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ModelsDev
import com.androidharness.app.llm.PolicyBlock
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderErrorCapture
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.ProviderKeyPool
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.ResponsesInputDedupe
import com.androidharness.app.llm.StreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Pure economics and eligibility rules for Meta cache keepalive. */
internal object CacheKeepalivePolicy {
    const val MIN_CONTEXT_TOKENS = 100_000
    const val MAX_PING_COST_USD = 0.01
    const val MAX_TOTAL_COST_USD = 0.05
    /** Double-rounding slack for cap comparisons; a nanodollar, not money. */
    const val COST_EPSILON_USD = 1e-12
    /**
     * 30h duration wall for one idle period. The old 10h wall was
     * written for 25/30m spacing, where the 16-ping budget ran out
     * at 475m; the retention-probe ladder (30/45/60/90/120m) now
     * stretches the same 16 full-hit pings to a last ping at
     * 1,570m (26.2h), so a 10h wall stopped pinging with half the
     * budget unspent and the chat went cold overnight anyway
     * (2026-12-24 device: 848 idle minutes, prior stop
     * keepaliveDurationCapReached10hIdlePeriod, 872,609 tokens
     * billing ~$0.0611 cold vs ~$0.0017 per cached ping). Raising
     * the wall does not raise any spend ceiling: the per-chat
     * budget (50 percent of the cold-miss saving, at most
     * [MAX_TOTAL_COST_USD]), the ping-count cap, the eviction
     * stop, and the global cap below all bind exactly as before;
     * the wall only lets the already-budgeted pings land at probe
     * spacing across a 14-24h overnight gap. Incremental spend
     * versus stopping at 10h is at most the unspent half of the
     * budget (25 percent of one cold-miss saving), so it pays in
     * expectation when the chance of returning warm inside the
     * extended window exceeds that fraction. 30h, not unbounded:
     * past the last budgeted probe ping (~26.2h) plus Doze slack
     * there is nothing left to buy, and an abandoned chat must
     * stop. Where evidence caps spacing short (e.g. 30m proven),
     * the budget still binds first (~8h) on purpose: 24h at 30m
     * spacing is 48 pings costing 141 percent of the cold-miss
     * saving, which loses money even if the return is certain.
     */
    const val MAX_DURATION_MS = 30L * 60L * 60L * 1_000L
    /**
     * Rolling window for the global spend cap, deliberately NOT
     * [MAX_DURATION_MS]: lengthening one idle period must not
     * lengthen the window over which [MAX_GLOBAL_CACHED_COST_USD]
     * is rationed across chats, or a longer overnight window
     * would silently tighten the global rate and block other
     * chats for a day. The rate stays $0.15 per rolling 10h.
     */
    const val GLOBAL_SPEND_WINDOW_MS = 10L * 60L * 60L * 1_000L
    val INTERVALS = listOf(10, 15, 25, 30, 45, 60)
    /**
     * First ping lands this many idle minutes in, whatever shorter
     * interval was configured (a longer configured base is kept).
     * The old 10/15 warmup spent 6 pings in the first ~105 minutes;
     * device evidence shows the prefix survives 30m spacing, and at
     * the 1:34 cached/cold price ratio the cheapest coverage is the
     * longest interval that still beats the eviction TTL.
     */
    const val START_INTERVAL_MINUTES = 15
    const val DENSE_INTERVAL_MINUTES = 15
    const val DENSE_PHASE_MINUTES = 120
    const val DENSE_FALLBACK_MINUTES = 10
    const val EVIDENCE_CAP_FLOOR_MINUTES = 5
    const val USER_SPARSE_MIN_MINUTES = 30
    const val PROTECT_MAX_PINGS = 8
    const val MAX_REPOPULATIONS_PER_IDLE = 1
    const val PROTECTION_WINDOW_MS = 2L * 60L * 60L * 1_000L
    /** Interval after one full hit; never stretches past this. */
    const val BACKOFF_CAP_MINUTES = 30
    /**
     * Ping output cap: 16 tokens, the sole generation-param
     * difference from the captured main turn (thinking/summary
     * replay exactly for params parity). Costs at most 16 output
     * tokens per ping even at thinking Max. See
     * cacheKeepaliveOptions.
     */
    const val PING_MAX_OUTPUT_TOKENS = 16
    /**
     * A ping at or above this cached share counts as a full hit for
     * backoff. The ping appends a tiny uncached tail, so a literal
     * 100.0 percent is not required; anything visibly partial is not
     * proof the prefix is comfortably warm and resets the streak.
     */
    const val FULL_HIT_PERCENT = 99.5
    /**
     * Below this cached share the ping proved partial eviction and
     * repopulated the prefix; stop the idle period instead of paying
     * repeated partial-cold pings. At 400k Ember tokens a 99 percent
     * ping costs 1.34x a cached ping (noise, continue), 95 percent
     * costs 2.70x (borderline), and 90 percent costs 4.40x — a 10
     * percent loss signals active server-side trimming, and paying
     * more pings right before a likely 0 percent cliff burns money.
     */
    const val EVICTION_STOP_HIT_PERCENT = 95.0
    val MAX_PINGS = listOf(4, 8, 12, 24, 36)
    const val MAX_COVERED_CHATS = 3
    const val MAX_GLOBAL_CACHED_COST_USD = 0.15

    data class Economics(
        /** Input cost of one ping when the prefix hits, at the cache-read price. */
        val cachedPingCostUsd: Double,
        /** Extra input cost of one ping when the prefix has evicted, over a hit. */
        val coldMissExtraUsd: Double,
        val breakEvenPings: Double,
        /**
         * Cost of one ping that misses: the whole input at the full
         * input price plus the 16-token ping output. Named for the
         * tail-risk arithmetic and the global ledger, not reserved
         * per-chat: reserving it collapsed coverage to one ping.
         */
        val coldPingCostUsd: Double = 0.0,
        /** Output cost of one ping at [PING_MAX_OUTPUT_TOKENS]. */
        val maxOutputCostUsd: Double = 0.0,
    ) {
        /** Worst case cost of one ping that hits, output included. */
        val worstCachedPingCostUsd: Double get() = cachedPingCostUsd + maxOutputCostUsd
    }

    /**
     * [finalTurnBoundTokens] bounds the final assistant reply the
     * captured main input could not contain, so ping input is priced
     * at input + that bound. Ping output itself is capped at
     * [PING_MAX_OUTPUT_TOKENS], priced separately.
     */
    /**
     * Ember 1.1 family match, alias/version tolerant: provider
     * prefix, separators, and dated/variant suffixes still qualify
     * (meta/muse-ember-1.1, muse-ember-1.1-20261201, ember_1.1).
     * muse-ember-1.10 / 1.0 / spark never match. Pricing uses the
     * canonical 1.1 rates; the wire model id is sent unchanged.
     */
    fun isEmber11Family(model: String): Boolean {
        val id = model.trim().lowercase().substringAfterLast('/')
        return Regex("""^(muse[-_ ]?)?ember[-_ ]?1\.1($|[-_:.].*)""").matches(id)
    }

    fun economics(model: String, inputTokens: Int, finalTurnBoundTokens: Int = 128): Economics? {
        // Default-on background spending is deliberately Ember 1.1 only.
        // Spark break-even is much tighter and Wonder is far more expensive;
        // unknown or tiered prices never qualify. An unknown output price
        // also disqualifies: ping cost could not be bounded.
        if (!isEmber11Family(model) || inputTokens < MIN_CONTEXT_TOKENS) return null
        val prices = ModelsDev.metaCachePrices("muse-ember-1.1", inputTokens.toLong()) ?: return null
        val outputPrice = prices.output ?: return null
        // Ping input is the captured main input plus the final assistant
        // reply that request could not contain, bounded by the captured
        // max output. Price the bound, not the main input alone.
        val pingInputTokens = inputTokens.toLong() + finalTurnBoundTokens.coerceAtLeast(0)
        val cached = pingInputTokens * (prices.read ?: prices.input) / 1_000_000.0
        val coldExtra = pingInputTokens * (prices.input - (prices.read ?: prices.input)) / 1_000_000.0
        if (cached <= 0.0 || cached > MAX_PING_COST_USD || coldExtra < cached * 10.0) return null
        val maxOutputCost = PING_MAX_OUTPUT_TOKENS * outputPrice / 1_000_000.0
        val coldPing = pingInputTokens * prices.input / 1_000_000.0 + maxOutputCost
        return Economics(cached, coldExtra, coldExtra / cached, coldPing, maxOutputCost)
    }

    fun eligible(config: ProviderConfig, inputTokens: Int, finalTurnBoundTokens: Int = 128): Boolean =
        ineligibilityReason(config, inputTokens, finalTurnBoundTokens) == null

    /**
     * Why keepalive will not schedule, naming the exact gate, or null
     * when eligible. Silence was the bug report (0 pings in 46 idle
     * minutes, no reason anywhere): every gate that can stop a ping
     * must be observable in the status detail and identity proof
     * instead of collapsing into "not eligible".
     */
    fun ineligibilityReason(
        config: ProviderConfig,
        inputTokens: Int,
        finalTurnBoundTokens: Int = 128,
    ): String? = when {
        !PromptCachePolicy.isMeta(config.baseUrl) ->
            "not eligible: provider is not the exact Meta endpoint"
        config.type !in setOf(ProviderType.OPENAI_COMPAT, ProviderType.OPENAI_RESPONSES) ->
            "not eligible: protocol ${config.type.name} has no Meta cache keepalive"
        !isEmber11Family(config.model) ->
            "not eligible: keepalive is muse-ember-1.1 family only, model is ${config.model}"
        inputTokens < MIN_CONTEXT_TOKENS ->
            "not eligible: context $inputTokens tokens is below the " +
                "$MIN_CONTEXT_TOKENS token keepalive minimum"
        else -> {
            val prices = ModelsDev.metaCachePrices("muse-ember-1.1", inputTokens.toLong())
            val pingInputTokens = inputTokens.toLong() + finalTurnBoundTokens.coerceAtLeast(0)
            val cached = if (prices == null) 0.0 else
                pingInputTokens * (prices.read ?: prices.input) / 1_000_000.0
            val coldExtra = if (prices == null) 0.0 else
                pingInputTokens * (prices.input - (prices.read ?: prices.input)) / 1_000_000.0
            when {
                prices == null || prices.output == null ->
                    "not eligible: unknown price, ping cost cannot be bounded"
                cached <= 0.0 || cached > MAX_PING_COST_USD ->
                    "not eligible: one cached ping costs over the " +
                        "$$MAX_PING_COST_USD cap"
                coldExtra < cached * 10.0 ->
                    "not eligible: break-even is under 10 pings at this context size"
                else -> null
            }
        }
    }

    fun intervalMinutes(value: Int): Int = value.takeIf { it in INTERVALS } ?: START_INTERVAL_MINUTES

    /** Stored 10/15/25/invalid are auto (dense); valid >=30 is sparse opt-out. */
    fun startingIntervalMinutes(configured: Int): Int =
        intervalMinutes(configured).takeIf { it >= USER_SPARSE_MIN_MINUTES }
            ?: START_INTERVAL_MINUTES
    fun maxPings(value: Int): Int = value.takeIf { it in MAX_PINGS } ?: 24

    fun isFullHit(cachedTokens: Int, inputTokens: Int): Boolean =
        inputTokens > 0 &&
            cachedTokens.toLong() * 100.0 / inputTokens >= FULL_HIT_PERCENT

    /**
     * A ping only measures retention when the provider reported a
     * possible cache split. Unreported usage carries cached=0 by
     * construction, which read as a proven eviction: it stopped the
     * idle period, set a retention ceiling, and claimed "cache had
     * evicted" on no evidence. Invalid splits (cached > input) are
     * likewise not a measurement, in either direction.
     */
    fun isMeasuredPing(
        cacheReported: Boolean,
        inputTokens: Int,
        cachedTokens: Int,
        cacheWriteTokens: Int,
    ): Boolean = cacheReported && inputTokens > 0 &&
        cachedTokens in 0..inputTokens &&
        cacheWriteTokens in 0..(inputTokens - cachedTokens)

    /**
     * Ledger cost of one ping from observed usage, clamped to the
     * prompt actually billed (cached > input must not charge for
     * tokens never sent). Cache writes price at the full input rate:
     * Meta publishes no write rate, and the ledger is a spend cap,
     * so it reserves the known rate rather than assuming writes are
     * free. Unreported splits keep cached=0 and therefore reserve
     * full input -- conservative for the cap, while [isMeasuredPing]
     * keeps them out of retention evidence.
     */
    fun pingCostUsd(
        prices: ModelsDev.CachePrices,
        inputTokens: Int,
        cachedTokens: Int,
        outputTokens: Int,
    ): Double {
        val input = inputTokens.coerceAtLeast(0)
        val cached = cachedTokens.coerceIn(0, input)
        val fresh = input - cached
        return fresh * prices.input / 1_000_000.0 +
            cached * (prices.read ?: prices.input) / 1_000_000.0 +
            outputTokens.coerceAtLeast(0) * (prices.output ?: 0.0) / 1_000_000.0
    }

    /**
     * What one ping charges the GLOBAL protection ledger (4.1-171).
     * The global cap rations forward protection spend, mirroring the
     * per-chat budget baseline: a first measured eviction is a sunk
     * cold repopulation (~$0.035 at 500k tokens), and charging it to
     * the $0.15/10h global cap let roughly four cold pings anywhere
     * starve every other chat of cheap ~$0.001 hit pings for hours
     * (Dec 30, 2026: idle 268m, pings 0, cold return). So a first
     * repopulation charges only its cached-equivalent cost, what the
     * ping would have cost as a hit; the fresh-input premium is sunk
     * and excluded. Every other ping charges full actual cost: hit
     * pings still ration at the cap, a second eviction (which stops
     * the idle period) still counts, and unmeasured usage keeps the
     * conservative full charge.
     */
    fun globalLedgerCostUsd(
        prices: ModelsDev.CachePrices,
        inputTokens: Int,
        cachedTokens: Int,
        outputTokens: Int,
        measured: Boolean,
        priorRepopulations: Int,
    ): Double {
        val full = pingCostUsd(prices, inputTokens, cachedTokens, outputTokens)
        val input = inputTokens.coerceAtLeast(0)
        if (!measured || priorRepopulations > 0 || input == 0) return full
        val hitPercent = cachedTokens.coerceIn(0, input) * 100.0 / input
        if (hitPercent >= EVICTION_STOP_HIT_PERCENT) return full
        return input * (prices.read ?: prices.input) / 1_000_000.0 +
            outputTokens.coerceAtLeast(0) * (prices.output ?: 0.0) / 1_000_000.0
    }

    /** Consecutive full hits after this ping; a miss or partial resets. */
    fun nextFullHitStreak(previousStreak: Int, cachedTokens: Int, inputTokens: Int): Int =
        if (isFullHit(cachedTokens, inputTokens)) previousStreak.coerceAtLeast(0) + 1 else 0

    /**
     * Option C interval: first ping at [startingIntervalMinutes]
     * (25m unless a longer base was configured), then 30m after one
     * full hit. A base at or above the cap never stretches and never
     * shortens: the user chose that spacing. A miss or partial hit
     * resets the streak, so the next interval is the start again.
     *
     * Why not the old 10 -> 15 -> 25 -> 30 ladder: it spent 6 pings
     * in the first ~105 idle minutes ($0.0048 at 400k tokens) where
     * 25 -> 30 spends 3 ($0.0024), halving coverage per budget
     * dollar. Device evidence (26 consecutive ~100 percent hits,
     * including 30m spacing) proves the prefix survives 30m gaps
     * under quiet load; if telemetry later measures a shorter
     * eviction TTL, the interval should sit just under it, not
     * warm up densely. Expected cost, not worst case, is the
     * objective: reserving a full cold ping before every send
     * bounded spend but collapsed coverage to one ping, which loses
     * money in every regime where pinging resets an inactivity TTL.
     */
    fun backoffIntervalMinutes(baseIntervalMinutes: Int, fullHitStreak: Int): Int =
        nextIntervalMinutes(
            baseIntervalMinutes,
            idleElapsedMinutes = minOf(fullHitStreak.coerceAtLeast(0), 8) * DENSE_INTERVAL_MINUTES,
            fullHitStreak = fullHitStreak,
            evidence = Evidence(), now = 0L)

    /**
     * Minutes from idle start until the [pings]-th ping lands when
     * every ping is a full hit: first ping one starting interval
     * in, then backoff gaps. Fixture arithmetic for the coverage
     * claim above, not a runtime gate.
     */
    fun backoffCoverageMinutes(baseIntervalMinutes: Int, pings: Int): Int {
        if (pings <= 0) return 0
        var total = startingIntervalMinutes(baseIntervalMinutes)
        for (ping in 1 until pings) {
            total += backoffIntervalMinutes(baseIntervalMinutes, ping)
        }
        return total
    }

    /**
     * Retention-probe ladder. Keepalive only ever runs with Meta
     * 24h retention on (schedule and ping both gate on it), and
     * retention itself is free, so a fixed 25/30m ping cadence
     * pays twice whenever retention alone would have held the
     * prefix: every ping bills cached input plus output to
     * re-prove a gap retention may already cover. But retention
     * is a hint, not a guarantee — device evidence has a return
     * at 0 cached after a 341m unpinged gap with retention on,
     * a 227m gap that hit, and a 20m gap that missed, so neither
     * "retention suffices" nor any fixed TTL is proven. The only
     * measurement that separates them is real cached_tokens
     * after a known idle gap, which every ping already returns.
     *
     * So spacing probes: consecutive full hits stretch the gap
     * 30 -> 45 -> 60 -> 90 -> 120m. A full hit at gap g proves
     * retention held g minutes and is persisted as evidence; an
     * eviction (<95% cached) at a gap beyond everything proven
     * records a ceiling and caps all future spacing at the
     * largest proven gap, so the expensive probe failure (one
     * cold repopulating ping, ~34x a cached ping on Ember) is
     * paid at most once per ceiling, not once per idle period.
     * 120m caps the probe: at that spacing the 16-ping budget
     * already outlasts the old 10h duration cap, and probing toward
     * the proven-dead 341m risks a cold return for savings the
     * budget no longer needs. Evidence older than 30 days is
     * stale (Meta can change eviction under us) and re-probes
     * from the ladder instead of trusting or capping forever.
     */
    val PROBE_LADDER_MINUTES = listOf(20, 25, 30, 45)
    const val PROBE_CAP_MINUTES = 45
    const val LARGE_PREFIX_TOKENS = 250_000
    const val EVIDENCE_STALE_MS = 30L * 24L * 60L * 60L * 1_000L
    /** Single-eviction ceiling is provisional; decays/retests after this. */
    const val PROVISIONAL_CEILING_TTL_MS = 7L * 24L * 60L * 60L * 1_000L
    const val CEILING_CONFIRMATIONS_TO_LOCK = 2

    /** Persisted retention-survival evidence, numbers only. */
    data class Evidence(
        /** Largest idle gap (minutes) a ping proved retention held, full hit. */
        val provenSurvivalMinutes: Int = 0,
        /** Smallest gap beyond [provenSurvivalMinutes] that evicted; 0 = none. */
        val evictionCeilingMinutes: Int = 0,
        val fullHitProbes: Int = 0,
        val evictions: Int = 0,
        val updatedAt: Long = 0L,
        /** Evictions confirming [evictionCeilingMinutes]; <2 = provisional. */
        val ceilingEvictions: Int = 0,
        val ceilingUpdatedAt: Long = 0L,
    ) {
        fun fresh(now: Long): Evidence {
            if (updatedAt <= 0 || now - updatedAt > EVIDENCE_STALE_MS) {
                return Evidence()
            }
            // One transient eviction must not lock spacing for 30d:
            // a provisional ceiling decays after 7d and retests.
            val ceilingAt = ceilingUpdatedAt.takeIf { it > 0 } ?: updatedAt
            return if (evictionCeilingMinutes > 0 &&
                ceilingEvictions < CEILING_CONFIRMATIONS_TO_LOCK &&
                now - ceilingAt > PROVISIONAL_CEILING_TTL_MS) {
                copy(evictionCeilingMinutes = 0, ceilingEvictions = 0,
                    ceilingUpdatedAt = 0L)
            } else this
        }
    }

    /**
     * Fold one ping observation (idle gap, real cached share)
     * into the evidence. Full hits raise the proven horizon.
     * Evictions only set a ceiling when the gap exceeded the
     * proven horizon: evicting inside it is pressure eviction
     * (the 20m device miss), which no spacing prevents and which
     * must not shrink the cap below a gap already proven. The
     * 95-99.5% partial band is ambiguous (tail trimming vs
     * eviction) and records neither.
     */
    fun recordEvidence(
        evidence: Evidence,
        idleGapMinutes: Int,
        hitPercent: Double,
        now: Long,
    ): Evidence {
        val current = evidence.fresh(now)
        val gap = idleGapMinutes.coerceAtLeast(0)
        return when {
            hitPercent >= FULL_HIT_PERCENT -> current.copy(
                provenSurvivalMinutes = maxOf(current.provenSurvivalMinutes, gap),
                fullHitProbes = current.fullHitProbes + 1,
                updatedAt = now,
                // A full hit at/past the ceiling disproves it.
                evictionCeilingMinutes = if (current.evictionCeilingMinutes > 0 &&
                    gap >= current.evictionCeilingMinutes) 0
                    else current.evictionCeilingMinutes,
                ceilingEvictions = if (current.evictionCeilingMinutes > 0 &&
                    gap >= current.evictionCeilingMinutes) 0
                    else current.ceilingEvictions,
                ceilingUpdatedAt = if (current.evictionCeilingMinutes > 0 &&
                    gap >= current.evictionCeilingMinutes) 0L
                    else current.ceilingUpdatedAt,
            )
            hitPercent < EVICTION_STOP_HIT_PERCENT -> {
                val setsCeiling = gap > current.provenSurvivalMinutes
                // Confirm only near the known ceiling; a far-larger
                // gap evicting does not prove the tight ceiling.
                val confirms = setsCeiling &&
                    (current.evictionCeilingMinutes <= 0 ||
                        gap <= current.evictionCeilingMinutes + 15)
                current.copy(
                    evictionCeilingMinutes = if (setsCeiling) {
                        if (current.evictionCeilingMinutes > 0) {
                            minOf(current.evictionCeilingMinutes, gap)
                        } else gap
                    } else current.evictionCeilingMinutes,
                    evictions = current.evictions + 1,
                    updatedAt = now,
                    ceilingEvictions = if (confirms) {
                        current.ceilingEvictions + 1
                    } else current.ceilingEvictions,
                    ceilingUpdatedAt = if (confirms) now
                        else current.ceilingUpdatedAt,
                )
            }
            else -> current
        }
    }

    /**
     * Spacing cap the evidence allows: the largest proven gap
     * once a ceiling is known (never re-probe a gap that already
     * evicted), else the probe cap. Never below the old 30m
     * backoff spacing, which device evidence already proved.
     */
    fun evidenceCapMinutes(evidence: Evidence, now: Long): Int {
        val current = evidence.fresh(now)
        if (current.evictionCeilingMinutes <= 0) return PROBE_CAP_MINUTES
        // Strictly below the evicting gap, with margin: ceiling 23
        // caps at 18, ceiling 20 at 15, ceiling 15 at 10, ceiling
        // 6-10 at the 5m evidence floor. Below ceiling 6 the floor
        // itself would re-probe the evicting gap, so cap at
        // ceiling-1 (minimum 1m) instead of guaranteeing a miss.
        val belowCeiling = current.evictionCeilingMinutes - 5
        val provenCap = current.provenSurvivalMinutes.takeIf { it > 0 }
            ?: belowCeiling
        val floor = minOf(EVIDENCE_CAP_FLOOR_MINUTES,
            (current.evictionCeilingMinutes - 1).coerceAtLeast(1))
        return maxOf(minOf(provenCap, belowCeiling, PROBE_CAP_MINUTES), floor)
    }

    /**
     * Next interval after [fullHitStreak] consecutive full hits:
     * the probe ladder, capped by evidence. A configured base at
     * or above 30m is the user's chosen spacing and is kept
     * exactly, as before. With proven survival at or past the
     * next ladder step, jump straight to the proven gap instead
     * of re-climbing 30/45/60 every idle period and paying for
     * gaps retention already proved it holds.
     */
    /**
     * Next interval seam. Auto (stored 25 or less): dense 15m while
     * idle elapsed <120m, then ladder 20/25/30/45/60/90/120 capped
     * by evidence. User base >=30 is sparse opt-out, kept exact.
     * Protection interval (10/15) wins while protecting.
     * Dense cadence is a chosen spacing from one diagnostic
     * eviction observation plus break-even math; no provider TTL
     * duration is claimed.
     */
    fun nextIntervalMinutes(
        configuredIntervalMinutes: Int,
        idleElapsedMinutes: Int,
        fullHitStreak: Int,
        evidence: Evidence,
        now: Long,
        protectionIntervalMinutes: Int = 0,
        noRetention: Boolean = false,
        prefixTokens: Int = 0,
        budgetFraction: Double = 1.0,
    ): Int {
        if (protectionIntervalMinutes > 0) return minOf(
            protectionIntervalMinutes, evidenceCapMinutes(evidence, now))
            .coerceAtLeast(1)
        val configured = intervalMinutes(configuredIntervalMinutes)
        if (configured >= USER_SPARSE_MIN_MINUTES) return configured
        if (noRetention || idleElapsedMinutes.coerceAtLeast(0) < DENSE_PHASE_MINUTES) {
            val cap = evidenceCapMinutes(evidence, now)
            // Large prefix with proven 25m+ survival: dense 15m
            // front-loads the ping budget and cliffs it before an
            // overnight return (Dec 31, 2026: 600k tokens, 21 pings
            // at 15m, budget out at 537m, return at 756m cold).
            // Spreading the same budget at proven 25m dense spacing
            // saves pings for the ladder; evidence cap still binds,
            // and unproven large prefixes stay dense.
            val dense = if (!noRetention &&
                prefixTokens >= LARGE_PREFIX_TOKENS &&
                evidence.fresh(now).provenSurvivalMinutes >= 25) 25
                else DENSE_INTERVAL_MINUTES
            return minOf(dense, cap).coerceAtLeast(1)
        }
        val current = evidence.fresh(now)
        val ladderIndex = (fullHitStreak.coerceAtLeast(0) - 8)
            .coerceIn(0, PROBE_LADDER_MINUTES.lastIndex)
        val ladder = PROBE_LADDER_MINUTES[ladderIndex]
        val proven = minOf(current.provenSurvivalMinutes, PROBE_CAP_MINUTES)
        val interval = minOf(maxOf(ladder, proven), evidenceCapMinutes(current, now))
        // Large prefixes: budget-aware spreading, never dense
        // front-loading. The old cap dropped to 15m exactly when
        // the overnight tranche unlocked (fraction 0.65), spending
        // the extension at the densest spacing and cliffing the
        // budget at 537m on the Dec 31, 2026 600k chat (return
        // 756m cold). Same total budget, wider spacing covers the
        // overnight window: cap 25m in the base tranche, ladder /
        // proven spacing up to the 45m probe cap in the overnight
        // tranche. Evidence cap already binds inside [interval],
        // so a known ceiling still caps spacing short; capFraction
        // and every spend ceiling are unchanged.
        return if (prefixTokens >= LARGE_PREFIX_TOKENS) {
            // Cap 25m only while survival past 25m is unproven;
            // proven spacing stretches to the proven gap (max the
            // 45m probe cap) in every tranche, and the overnight
            // tranche allows the ladder probe to 45m. Never below
            // 25m when the overnight fraction is unlocked.
            val provenCap = maxOf(25, minOf(current.provenSurvivalMinutes,
                PROBE_CAP_MINUTES))
            val cap = if (budgetFraction > 0.50) PROBE_CAP_MINUTES else provenCap
            minOf(interval, cap).coerceAtLeast(1)
        } else interval.coerceAtLeast(1)
    }

    fun adaptiveIntervalMinutes(
        baseIntervalMinutes: Int,
        fullHitStreak: Int,
        evidence: Evidence,
        now: Long,
    ): Int = nextIntervalMinutes(
        baseIntervalMinutes,
        idleElapsedMinutes = minOf(fullHitStreak.coerceAtLeast(0), 8) * DENSE_INTERVAL_MINUTES,
        fullHitStreak = fullHitStreak, evidence = evidence, now = now)

    fun adaptiveFirstIntervalMinutes(
        baseIntervalMinutes: Int,
        evidence: Evidence,
        now: Long,
    ): Int = nextIntervalMinutes(baseIntervalMinutes, 0, 0, evidence, now)

    /**
     * Idle minutes until the [pings]-th ping lands on the probe
     * ladder with no prior evidence, every ping a full hit.
     * Fixture arithmetic: 7 pings pass the old 16-ping/475m
     * coverage point, and the full 16-ping budget lands its last
     * ping at 1,570m (26.2h), inside the 30h duration cap: the
     * same spend that used to stop at 10h now covers overnight.
     */
    fun probeCoverageMinutes(pings: Int): Int {
        if (pings <= 0) return 0
        var total = START_INTERVAL_MINUTES
        for (ping in 1 until pings) {
            total += nextIntervalMinutes(25, total, ping, Evidence(), 0L)
        }
        return total
    }

    /**
     * Cached-spend budget for one idle period: 50 percent of the
     * cold-miss saving, capped at 5 cents. The price ratio is
     * scale-invariant (cold extra / cached ping = 34 at every
     * prefix size on Ember 1.1), so this buys 16 full-hit pings at
     * any size once the 16-token output is reserved; at probe
     * spacing (25m, then 30/45/60/90/120m after full hits) the
     * last lands at 1,570 idle minutes (26.2h), so the 50 percent
     * budget itself now spans an overnight gap and the duration
     * wall only needs to not cut it short. The old 75 percent
     * needed a >75 percent chance of returning warm to break
     * even; 50 percent needs >50 percent within the covered
     * window. Where proven spacing is 45m or less that window
     * ends before an overnight return (16 pings at 45m end at
     * 720m), so a gated extension tranche raises the fraction
     * to 65 percent late in a full-hit idle period; see
     * [OVERNIGHT_BUDGET_FRACTION] for the marginal math and why
     * 30m/25m spacing is still not bought all the way overnight.
     * Tail risk is accepted on
     * purpose: an eviction mid-streak can still total ~1.5x the
     * cold-miss extra, but bounding that worst case collapsed
     * coverage to one ping and lost more in expectation.
     */
    /** Base budget fraction of the cold-miss saving. See below. */
    const val BASE_BUDGET_FRACTION = 0.50
    const val DENSE_BUDGET_FRACTION = 0.25
    const val EARLY_BUDGET_FRACTION = 0.40
    /**
     * Overnight extension tranche: fraction cap once the gates in
     * [budgetFraction] all hold. Incremental spend over the base
     * budget is at most 15 percent of one cold-miss saving (at
     * most 6 extra full-hit pings: 16 -> 22, total spend at most
     * 64.7 percent of the saving once output is reserved), and
     * it is only spent ping by ping while idle persists, so a
     * return early in the tranche spends less. Marginally, the
     * tranche pays in expectation when the chance of returning
     * warm inside the extended window, given the chat already
     * stayed idle and full-hit into it, exceeds the incremental
     * fraction actually spent (at most ~17.6 percent over base;
     * the last 5 points over the old 0.60 cap buy about 2 pings
     * for ~5.9 percent of one miss, Dec 31, 2026 756m return),
     * not the 65 percent total: the base spend is already sunk
     * at that decision point. The absolute [MAX_TOTAL_COST_USD] cap and
     * the global cap still bind on top, so for very large
     * prefixes where the absolute cap binds first there is no
     * extension at all.
     */
    const val OVERNIGHT_BUDGET_FRACTION = 0.65
    /** Idle minutes before the extension can unlock (7h). */
    const val OVERNIGHT_MIN_IDLE_MINUTES = 420
    /**
     * Extension only where spacing is this short or less: at
     * 60m+ spacing the base 16-ping budget already covers 16h+,
     * so there is no overnight shortfall to buy. At 45m the
     * extension moves last-ping coverage 720m -> 900m (warm
     * return window to 945m, covering the 848m device return);
     * at 30m, 480m -> 600m (window to 630m). Covering 848m at
     * 30m spacing would need 28 pings (82 percent of the
     * saving) and at 25m 33 pings (97 percent): that loses in
     * expectation unless return is near-certain, so short
     * proven spacing still binds before a full overnight by
     * design, just later and with bounded incremental spend.
     */
    const val OVERNIGHT_MAX_SPACING_MINUTES = 45
    /**
     * Consecutive full hits required to unlock: a partial-hit
     * reset (95-99.5 percent, possible active trimming) must
     * rebuild proof the prefix is comfortably warm before any
     * extra spend. An eviction (<95 percent) still stops the
     * idle period outright; the extension never overrides it.
     */
    const val OVERNIGHT_MIN_FULL_HIT_STREAK = 8

    /**
     * Budget fraction for the next ping decision. The extension
     * is a function of state already observed (idle elapsed,
     * current spacing, full-hit streak), never of a forecast:
     * it cannot unlock early in an idle period, at wide
     * spacing, or after a partial hit, and unknown spacing
     * (0, e.g. a legacy record) never unlocks it.
     */
    fun budgetFraction(
        idleMinutes: Int,
        spacingMinutes: Int,
        fullHitStreak: Int,
        evidence: Evidence = Evidence(),
        now: Long = 0L,
        noRetention: Boolean = false,
    ): Double {
        val current = evidence.fresh(now)
        val overnightProven = !noRetention &&
            current.provenSurvivalMinutes >= spacingMinutes &&
            spacingMinutes > 0 &&
            current.evictionCeilingMinutes !in 1..current.provenSurvivalMinutes
        return when {
            idleMinutes >= OVERNIGHT_MIN_IDLE_MINUTES &&
                spacingMinutes in 1..OVERNIGHT_MAX_SPACING_MINUTES &&
                fullHitStreak >= OVERNIGHT_MIN_FULL_HIT_STREAK &&
                overnightProven -> OVERNIGHT_BUDGET_FRACTION
            // Boundary: at exactly 120 the next (ladder) ping unlocks .40
            idleMinutes < DENSE_PHASE_MINUTES -> DENSE_BUDGET_FRACTION
            noRetention -> BASE_BUDGET_FRACTION
            idleMinutes <= 240 -> EARLY_BUDGET_FRACTION
            else -> BASE_BUDGET_FRACTION
        }
    }

    fun maxTotalCostUsd(economics: Economics): Double =
        minOf(MAX_TOTAL_COST_USD, economics.coldMissExtraUsd * BASE_BUDGET_FRACTION)

    /** Budget at a ping decision point, extension gates applied. */
    fun maxTotalCostUsd(
        economics: Economics,
        idleMinutes: Int,
        spacingMinutes: Int,
        fullHitStreak: Int,
        evidence: Evidence = Evidence(),
        now: Long = 0L,
        noRetention: Boolean = false,
    ): Double = minOf(
        MAX_TOTAL_COST_USD,
        economics.coldMissExtraUsd *
            budgetFraction(idleMinutes, spacingMinutes, fullHitStreak, evidence, now, noRetention),
    )

    /**
     * Idle minutes until the [pings]-th ping lands at fixed
     * spacing (evidence-capped or user-chosen), first ping at
     * [firstIntervalMinutes]. Fixture arithmetic for the
     * spacing/budget table, not a runtime gate.
     */
    fun fixedSpacingCoverageMinutes(
        firstIntervalMinutes: Int,
        spacingMinutes: Int,
        pings: Int,
    ): Int = if (pings <= 0) 0 else
        firstIntervalMinutes.coerceAtLeast(0) +
            (pings - 1) * spacingMinutes.coerceAtLeast(0)

    /**
     * What the next ping must reserve against the budget: the cached
     * price, or the last ping's actual cost when that was higher
     * (partial hit, fresh final-turn tokens, reasoning output). The
     * budget check used to price every next ping as a clean cache
     * hit, so repeated partial hits each overshot before the check
     * noticed. With the reserve, a repeating cost can never push
     * total spend past the budget; only a sudden cost jump (an
     * eviction) on the final ping can, which is the accepted
     * expected-cost tail risk above.
     */
    fun nextPingReserveUsd(economics: Economics, lastPingCostUsd: Double): Double {
        // Cap last-cost at the 95%-hit price: partial repeats reserve
        // real cost, a cold repopulation never reserves cold again.
        val thresholdCost = economics.cachedPingCostUsd +
            (1.0 - EVICTION_STOP_HIT_PERCENT / 100.0) * economics.coldMissExtraUsd +
            economics.maxOutputCostUsd
        return maxOf(economics.cachedPingCostUsd,
            minOf(lastPingCostUsd.coerceAtLeast(0.0), thresholdCost))
    }

    /** Forward spend: sunk repopulation cost excluded via baseline. */
    fun forwardSpentUsd(totalCostUsd: Double, budgetBaselineUsd: Double): Double =
        (totalCostUsd - budgetBaselineUsd.coerceAtLeast(0.0)).coerceAtLeast(0.0)

    /**
     * What one ping reserves against the global 10h cap: the
     * expected cost (cached price or last ping's actual), not the
     * cold worst case. Reserving cold for up to 3 chats blocked
     * coverage the $0.15 cap was never going to spend; actual spend
     * lands in the persisted ledger after every ping, so a miss
     * stops later pings in the window instead of pre-blocking them.
     */
    fun globalReserveUsd(economics: Economics, lastPingCostUsd: Double): Double =
        nextPingReserveUsd(economics, lastPingCostUsd)

    fun shouldContinue(
        pingsSent: Int,
        maxPings: Int,
        startedAt: Long,
        now: Long,
        spentUsd: Double,
        nextPingCostUsd: Double,
        maxTotalCostUsd: Double = MAX_TOTAL_COST_USD,
    ): Boolean = pingsSent < maxPings(maxPings) &&
        now - startedAt <= MAX_DURATION_MS &&
        spentUsd + nextPingCostUsd <= maxTotalCostUsd + COST_EPSILON_USD

    /** Which cap stopped the idle period, naming the gate, or null to continue. */
    fun shouldContinueReason(
        pingsSent: Int,
        maxPings: Int,
        startedAt: Long,
        now: Long,
        spentUsd: Double,
        nextPingCostUsd: Double,
        maxTotalCostUsd: Double = MAX_TOTAL_COST_USD,
    ): String? = when {
        pingsSent >= maxPings(maxPings) ->
            "max pings cap reached ($pingsSent of ${maxPings(maxPings)})"
        now - startedAt > MAX_DURATION_MS ->
            "keepalive duration cap reached (30h idle period)"
        spentUsd + nextPingCostUsd > maxTotalCostUsd + COST_EPSILON_USD ->
            "keepalive cached-spend budget reached"
        else -> null
    }
}

/**
 * Pre-fire likely-cold / budget gate. Returns stop detail or null.
 * Skipping here spends $0 and preserves the stored prefix.
 */
internal fun keepalivePreFireGateReason(
    economics: CacheKeepalivePolicy.Economics?,
    pingsSent: Int,
    maxPings: Int,
    startedAt: Long,
    now: Long,
    totalCostUsd: Double,
    budgetBaselineUsd: Double,
    lastPingCostUsd: Double,
    spacingMinutes: Int,
    fullHitStreak: Int,
    evidence: CacheKeepalivePolicy.Evidence,
    idleGapMinutes: Int,
    repopulations: Int,
    protectionEndsAt: Long,
    protectionPingsRemaining: Int,
    appVersionChanged: Boolean,
    noRetention: Boolean = false,
    trailingHitPercent: Double = 0.0,
    protectionGraduated: Boolean = false,
): String? {
    // Protection-cliff fix (4.1-150): an exhausted tranche is not
    // a stop when the trailing ping was a full hit. The prefix is
    // proven warm, so graduate into the normal regime and let the
    // ordinary caps (maxPings, 30h, per-chat budget with reserve,
    // global cap at the caller) bind instead. repopulations stays
    // 1: the one repopulation this idle period already spent is
    // never refunded, so a later eviction is still the second
    // eviction and stops. A partial trailing hit keeps the
    // exhausted stop: active trimming may be under way and extra
    // spend is not proven worthwhile.
    val protectionExhausted = repopulations > 0 && !protectionGraduated &&
        (protectionPingsRemaining <= 0 ||
            (protectionEndsAt > 0 && now > protectionEndsAt))
    if (protectionExhausted &&
        trailingHitPercent < CacheKeepalivePolicy.FULL_HIT_PERCENT) {
        return "repopulation protection exhausted; awaiting next main turn"
    }
    // Graduated (or graduating on this gate): normal caps, but the
    // spent repopulation still counts for the eviction ceiling.
    val inProtection = repopulations > 0 && !protectionGraduated &&
        !protectionExhausted
    val current = evidence.fresh(now)
    if (current.evictionCeilingMinutes > 0 &&
        idleGapMinutes > current.evictionCeilingMinutes &&
        repopulations >= CacheKeepalivePolicy.MAX_REPOPULATIONS_PER_IDLE &&
        !protectionExhausted && !protectionGraduated) {
        return "likely cold past learned eviction ceiling; awaiting next main turn"
    }
    if (appVersionChanged &&
        idleGapMinutes > maxOf(if (noRetention) 0 else current.provenSurvivalMinutes,
            CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES)) {
        return "likely cold after app update; awaiting next main turn"
    }
    if (economics == null || economics.coldMissExtraUsd <= 0.0) return null
    val forward = CacheKeepalivePolicy.forwardSpentUsd(totalCostUsd, budgetBaselineUsd)
    val budget = CacheKeepalivePolicy.maxTotalCostUsd(
        economics, ((now - startedAt).coerceAtLeast(0L) / 60_000L).toInt(),
        spacingMinutes, fullHitStreak, evidence, now, noRetention)
    val affordable = if (economics.worstCachedPingCostUsd > 0.0) {
        ((budget - forward) / economics.worstCachedPingCostUsd).toInt()
    } else 0
    if (!inProtection && !protectionExhausted && !protectionGraduated &&
        idleGapMinutes > maxOf(if (noRetention) 0 else current.provenSurvivalMinutes, spacingMinutes) + 30 &&
        affordable < 4) {
        return "likely cold and protection unaffordable; awaiting next main turn"
    }
    // In protection, tranche caps replace ping/duration caps.
    if (inProtection) {
        val reserve = CacheKeepalivePolicy.nextPingReserveUsd(economics, lastPingCostUsd)
        val protectBudget = minOf(budget,
            CacheKeepalivePolicy.PROTECT_MAX_PINGS * economics.worstCachedPingCostUsd)
        return if (forward + reserve >
            protectBudget + CacheKeepalivePolicy.COST_EPSILON_USD) {
            "keepalive cached-spend budget reached"
        } else null
    }
    return CacheKeepalivePolicy.shouldContinueReason(
        pingsSent, maxPings, startedAt, now, forward,
        CacheKeepalivePolicy.nextPingReserveUsd(economics, lastPingCostUsd),
        budget)
}

internal data class KeepaliveAfterPingDecision(
    val stopDetail: String?,
    val detail: String,
    val repopulations: Int,
    val budgetBaselineUsd: Double,
    val protectionEndsAt: Long,
    val protectionPingsRemaining: Int,
    val protectionIntervalMinutes: Int,
    val globalRetryAt: Long?,
    val capFraction: Double,
    val protectionGraduated: Boolean = false,
)

/** Post-ping decision seam: first eviction protects, second stops. */
internal fun keepaliveAfterPingDecision(
    measured: Boolean,
    hitPercent: Double,
    idleGapMinutes: Int,
    evidence: CacheKeepalivePolicy.Evidence,
    provenSurvivalMinutesBefore: Int,
    pingsSentAfter: Int,
    maxPingsSetting: Int,
    startedAt: Long,
    now: Long,
    totalCostUsdAfter: Double,
    lastCostUsd: Double,
    economics: CacheKeepalivePolicy.Economics,
    nextIntervalMinutes: Int,
    fullHitStreak: Int,
    priorRepopulations: Int,
    priorBudgetBaselineUsd: Double,
    priorProtectionEndsAt: Long,
    priorProtectionPingsRemaining: Int,
    globalEntries: List<Pair<Long, Double>>,
    pingDetail: String,
    noRetention: Boolean = false,
    priorProtectionGraduated: Boolean = false,
): KeepaliveAfterPingDecision {
    val idleElapsed = ((now - startedAt).coerceAtLeast(0L) / 60_000L).toInt()
    val capFraction = CacheKeepalivePolicy.budgetFraction(
        idleElapsed, nextIntervalMinutes, fullHitStreak, evidence, now, noRetention)
    var graduated = priorProtectionGraduated
    fun done(stop: String?, detail: String, repop: Int, baseline: Double,
             ends: Long, remaining: Int, interval: Int, retry: Long? = null) =
        KeepaliveAfterPingDecision(stop, detail, repop, baseline, ends,
            remaining, interval, retry, capFraction, graduated)
    if (!measured) return done(
        "ping usage did not report cache; stopping keepalive rather than guessing retention",
        "ping usage did not report cache; stopping keepalive rather than guessing retention",
        priorRepopulations, priorBudgetBaselineUsd, priorProtectionEndsAt,
        priorProtectionPingsRemaining, 0)
    val evicted = hitPercent < CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT
    if (evicted && priorRepopulations >= CacheKeepalivePolicy.MAX_REPOPULATIONS_PER_IDLE) {
        val d = "cache evicted again after repopulation, ping repopulated it; stopping keepalive"
        return done(d, d, priorRepopulations, priorBudgetBaselineUsd,
            priorProtectionEndsAt, priorProtectionPingsRemaining, 0)
    }
    var repopulations = priorRepopulations
    var baseline = priorBudgetBaselineUsd
    var ends = priorProtectionEndsAt
    var remaining = priorProtectionPingsRemaining
    var interval = 0
    var detail = pingDetail
    if (evicted) {
        graduated = false
        repopulations = priorRepopulations + 1
        baseline = totalCostUsdAfter
        ends = now + CacheKeepalivePolicy.PROTECTION_WINDOW_MS
        remaining = CacheKeepalivePolicy.PROTECT_MAX_PINGS
        interval = minOf(
            if (idleGapMinutes <= 20) {
                CacheKeepalivePolicy.DENSE_FALLBACK_MINUTES
            } else CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES,
            CacheKeepalivePolicy.evidenceCapMinutes(evidence, now))
        detail = if (!noRetention && evidence.evictionCeilingMinutes > 0 &&
            idleGapMinutes > provenSurvivalMinutesBefore) {
            "retention probe evicted at ${idleGapMinutes}m idle, ping repopulated it; " +
                "protecting repopulated prefix, future pings capped at " +
                "${CacheKeepalivePolicy.evidenceCapMinutes(evidence, now)}m spacing"
        } else {
            "cache had evicted, ping repopulated it; protecting repopulated prefix"
        }
    } else if (priorRepopulations > 0 && !priorProtectionGraduated) {
        remaining = (priorProtectionPingsRemaining - 1).coerceAtLeast(0)
        interval = nextIntervalMinutes
        if (remaining <= 0 || (ends > 0 && now > ends)) {
            if (hitPercent < CacheKeepalivePolicy.FULL_HIT_PERCENT) {
                val d = "repopulation protection exhausted; awaiting next main turn"
                return done(d, d, repopulations, baseline, ends, remaining, 0)
            }
            // Trailing full hit at tranche expiry: the repopulated
            // prefix is proven warm, so do not cliff-stop. Graduate
            // to the normal caps below (maxPings, 30h, budget plus
            // reserve, global) while repopulations stays 1, so a
            // later eviction is still the second eviction and
            // stops instead of repopulating again. The baseline
            // stays, so forward spend excludes the sunk
            // repopulation ping; that undercount is bounded by the
            // same per-chat and global caps that bind from here.
            graduated = true
            ends = 0L
            remaining = 0
        }
    } else if (priorRepopulations > 0) {
        // Already graduated: normal regime, repopulation spent.
        interval = nextIntervalMinutes
        ends = 0L
        remaining = 0
    }
    val forward = CacheKeepalivePolicy.forwardSpentUsd(totalCostUsdAfter, baseline)
    val budget = CacheKeepalivePolicy.maxTotalCostUsd(
        economics, idleElapsed, nextIntervalMinutes, fullHitStreak, evidence, now, noRetention)
    val stop = if (repopulations > 0 && !graduated) {
        val protectBudget = minOf(budget,
            CacheKeepalivePolicy.PROTECT_MAX_PINGS * economics.worstCachedPingCostUsd)
        if (forward + CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCostUsd) >
            protectBudget + CacheKeepalivePolicy.COST_EPSILON_USD) {
            "keepalive cached-spend budget reached"
        } else null
    } else {
        CacheKeepalivePolicy.shouldContinueReason(
            pingsSentAfter, maxPingsSetting, startedAt, now, forward,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCostUsd), budget)
    } ?: if (keepaliveGlobalSpendUsd(globalEntries, now) +
        CacheKeepalivePolicy.globalReserveUsd(economics, lastCostUsd) >
        CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD +
        CacheKeepalivePolicy.COST_EPSILON_USD) {
        "global keepalive cost cap reached"
    } else null
    if (stop == "global keepalive cost cap reached") {
        val retryAt = keepaliveGlobalCapRetryAt(
            globalEntries, now,
            CacheKeepalivePolicy.globalReserveUsd(economics, lastCostUsd), startedAt)
        val usable = retryAt?.takeIf {
            repopulations == 0 || graduated || ends <= 0 || it <= ends }
        if (usable != null) {
            return done(null,
                "global keepalive cost cap reached; rechecking when the spend window slides",
                repopulations, baseline, ends, remaining, interval, usable)
        }
    }
    return done(stop, stop ?: detail, repopulations, baseline, ends, remaining, interval)
}

internal fun keepalivePhase(
    record: KeepaliveRecord, now: Long,
    noRetention: Boolean = record.noRetention,
): String = when {
    record.repopulations > 0 && !record.protectionGraduated &&
        record.protectionPingsRemaining > 0 &&
        (record.protectionEndsAt <= 0 || now <= record.protectionEndsAt) -> "protect"
    noRetention || (record.startedAt > 0 && now - record.startedAt <
        CacheKeepalivePolicy.DENSE_PHASE_MINUTES * 60_000L) -> "dense"
    else -> "ladder"
}

/** Delay until the next ping, anchored to last activity, never restart time. */
internal fun keepaliveDelayMs(lastActivityAt: Long, intervalMinutes: Int, now: Long): Long {
    val interval = CacheKeepalivePolicy.startingIntervalMinutes(intervalMinutes)
    val next = lastActivityAt + TimeUnit.MINUTES.toMillis(interval.toLong())
    return (next - now).coerceAtLeast(0L)
}

/**
 * Coverage slots: the most recently used chat is guaranteed a
 * slot, remaining slots go to the largest eligible chats.
 * Largest-first alone queued the chat the user had just used
 * behind older, bigger chats, so the return chat — the one
 * most likely to be reopened — was exactly the one left
 * uncovered (2026-12-24: keepaliveChats=1, coveredNow=0 on a
 * 342k return after 339 idle minutes). Recency is last main
 * activity, never last ping: pinging chats must not perpetuate
 * their own priority. Bounded to avoid ping storms.
 */
internal data class KeepaliveCandidate(
    val sessionId: String,
    val contextTokens: Int,
    val lastMainAt: Long,
    val queued: Boolean = false,
    val queuedSince: Long = 0L,
    val nextPingAt: Long = 0L,
    val pingsSent: Int = 0,
)

internal fun selectKeepaliveSessions(
    candidates: List<KeepaliveCandidate>,
    maxChats: Int = CacheKeepalivePolicy.MAX_COVERED_CHATS,
    now: Long = System.currentTimeMillis(),
): List<String> {
    val cap = maxChats.coerceAtLeast(0)
    if (cap == 0 || candidates.isEmpty()) return emptyList()
    val mostRecent = candidates.maxWithOrNull(
        compareBy<KeepaliveCandidate> { it.lastMainAt }.thenBy { it.contextTokens })
        ?: return emptyList()
    val rest = candidates.filter { it.sessionId != mostRecent.sessionId }
    // Fairness aging: a queued chat whose ping is due outranks
    // larger covered chats whose next ping is not yet due, however
    // many pings it already sent. Zero-ping-only aging starved a
    // chat demoted after its first ping: selection is deterministic,
    // so the same larger chats won every promoteQueued pass and the
    // demoted chat sat overdue-queued for the whole idle period
    // while its prefix went cold. A due ping executed now beats
    // holding a slot for a not-yet-due chat; after it pings, its
    // nextPingAt moves out and the larger chat re-wins the slot.
    val overdueQueued = rest
        .filter { it.queued && it.nextPingAt in 1..now }
        .sortedWith(compareBy<KeepaliveCandidate> {
            it.queuedSince.takeIf { q -> q > 0 } ?: it.nextPingAt
        }.thenBy { it.nextPingAt })
    val largest = rest.filter { it !in overdueQueued }
        .sortedWith(compareByDescending<KeepaliveCandidate> { it.contextTokens }
            .thenByDescending { it.lastMainAt })
    return (listOf(mostRecent) + overdueQueued + largest)
        .distinctBy { it.sessionId }.take(cap).map { it.sessionId }
}

/**
 * Whether a finished turn should arm keepalive for its chat. A main
 * request that reached the provider warmed the prefix whatever the
 * turn outcome — error, pause, loop-guard stop, or user cancel
 * after the request all leave a warm prefix worth holding, and the
 * chat just used is the one most likely reopened. Arming only on
 * clean completion left exactly that chat with no record at all
 * (2026-12-24: keepaliveState=none, keepaliveChats=2,
 * coveredNow=0 on a 586k return, while two other chats were armed).
 * The one exclusion is a policy block: a ping would resend the
 * blocked history unchanged, which risks the API key, so a blocked
 * turn never arms. No main usage means nothing was warmed.
 */
internal fun keepaliveShouldArmAfterTurn(
    lastMainInputTokens: Int,
    policyBlocked: Boolean,
): Boolean = lastMainInputTokens > 0 && !policyBlocked

/**
 * Stop reasons that end coverage for a reason that can pass on
 * its own — the global spend window slides, the user re-enables
 * keepalive/retention, a worker or network failure clears, a
 * provider/key/price/eligibility gate is fixed in settings — as
 * opposed to terminal stops (budget/duration/ping caps, eviction,
 * chat deleted or truncated, new user turn, exact-prefix identity
 * change) where re-arming would either overspend or replay a
 * prefix whose scope changed. Re-arming a transient stop only
 * schedules a ping; the ping re-checks every provider, model,
 * key, price, eligibility, and running-chat gate before billing,
 * so a still-broken gate stops again unbilled instead of sending
 * on the wrong scope. "disabled in settings" and "24h retention
 * is off" are terminal while the toggle is off (no retry is ever
 * scheduled under them, see [keepaliveShouldScheduleFailureRetry])
 * and re-arm only when the user turns the toggle back on. A
 * policy failure is never transient: re-arming would resend the
 * blocked history unchanged and risk the API key.
 */
internal fun keepaliveTransientStop(detail: String): Boolean {
    if (PolicyBlock.isPolicyText(detail)) return false
    val text = detail.trim()
    return text.startsWith("global keepalive cost cap reached") ||
        text.startsWith("keepalive worker failed") ||
        text.startsWith("ping failed") ||
        text.startsWith("arming failed") ||
        text.startsWith("provider was removed") ||
        text.startsWith("provider or model changed") ||
        text.startsWith("captured generation params changed") ||
        text.startsWith("recorded provider key unavailable or changed") ||
        text.startsWith("unknown or uneconomical price") ||
        text.startsWith("not eligible") ||
        text.startsWith("chat became active") ||
        text == "disabled in settings" ||
        text == "24h retention is off"
}

/**
 * Bounded self-retry for one failed ping or gate check. A single
 * failure (one HTTP 400 of any non-policy kind, a network drop, a
 * temporarily missing key/provider/price) used to stop the chat
 * until the next foreground, so an idle phone stayed uncovered
 * for the whole idle period and returned cold. The failure now
 * schedules its own retry after a bounded backoff instead of
 * stopping; only exhausting the retry budget, a cap, or a
 * terminal/policy reason stops the idle period. The retry ping
 * re-runs every gate and cap check before billing, and a billed
 * failure still counts against the ping/budget caps, so the
 * series cannot overspend. Foreground/update/turn-end re-arm
 * resets the counter: a user-visible trigger earns a fresh
 * bounded series, never an unbounded one.
 */
internal const val KEEPALIVE_MAX_CONSECUTIVE_FAILURE_RETRIES = 3

/** Backoff before failure retry [consecutiveFailures] (0-based): 5m, 10m, 20m, capped 30m. */
internal fun keepaliveFailureBackoffMs(consecutiveFailures: Int): Long {
    val shift = consecutiveFailures.coerceIn(0, 3)
    return minOf(5L shl shift, 30L) * 60_000L
}

/**
 * Whether this failure schedules its own backoff retry rather
 * than stopping. Explicit prefix list, not "any transient stop":
 * user-disabled and retention-off must never self-retry (the user
 * said off), the global cap already defers to the spend-window
 * slide, and an arming failure has no schedule to retry from
 * (foreground re-arm covers it).
 */
internal fun keepaliveShouldScheduleFailureRetry(
    detail: String,
    consecutiveFailures: Int,
): Boolean {
    if (consecutiveFailures >= KEEPALIVE_MAX_CONSECUTIVE_FAILURE_RETRIES) {
        return false
    }
    if (!keepaliveTransientStop(detail)) return false
    val text = detail.trim()
    return text.startsWith("ping failed") ||
        text.startsWith("keepalive worker failed") ||
        text.startsWith("provider was removed") ||
        text.startsWith("provider or model changed") ||
        text.startsWith("captured generation params changed") ||
        text.startsWith("recorded provider key unavailable or changed") ||
        text.startsWith("unknown or uneconomical price") ||
        text.startsWith("not eligible") ||
        text.startsWith("chat became active")
}

/**
 * When the global spend window will have slid enough for one
 * more ping reserving [reserveUsd], or null when that moment is
 * past this idle period's duration cap (terminal: the chat will
 * be cold by then anyway and the next main turn re-arms). The
 * global cap used to stop the chat permanently even though the
 * ledger is a rolling 10h window: a chat blocked at hour one
 * stayed uncovered for the remaining nine hours its own budget
 * still allowed, with no trigger ever re-checking.
 */
internal fun keepaliveGlobalCapRetryAt(
    entries: List<Pair<Long, Double>>,
    now: Long,
    reserveUsd: Double,
    startedAt: Long,
): Long? {
    val deadline = (if (startedAt > 0) startedAt else now) +
        CacheKeepalivePolicy.MAX_DURATION_MS
    if (now > deadline) return null
    val spent = keepaliveGlobalSpendUsd(entries, now)
    val excess = spent + reserveUsd.coerceAtLeast(0.0) -
        CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD
    if (excess <= CacheKeepalivePolicy.COST_EPSILON_USD) return now
    var freed = 0.0
    val inWindow = entries
        .filter { it.first >= now - CacheKeepalivePolicy.GLOBAL_SPEND_WINDOW_MS && it.second > 0.0 }
        .sortedBy { it.first }
    for ((at, cost) in inWindow) {
        freed += cost
        if (freed + CacheKeepalivePolicy.COST_EPSILON_USD >= excess) {
            val retryAt = at + CacheKeepalivePolicy.GLOBAL_SPEND_WINDOW_MS
            return retryAt.takeIf { it <= deadline }
        }
    }
    return null
}

/**
 * Whether a stopped record may re-arm on foreground without a
 * new main turn. Only transient stops, only with the exact
 * prefix identity still recorded (the ping re-verifies stored
 * bytes or reconstruction by hash before billing; exactOptions
 * only bounds reconstruction, so it no longer blocks re-arm
 * when stored bytes survive the stop), only inside the idle
 * period's duration/budget/ping caps, and only while the user
 * has keepalive and retention on. Anything else stays stopped
 * until the next main turn arms it fresh.
 */
internal fun keepaliveShouldRearmTransient(
    record: KeepaliveRecord,
    now: Long,
    enabled: Boolean,
    retentionOn: Boolean,
    maxPings: Int,
    evidence: CacheKeepalivePolicy.Evidence = CacheKeepalivePolicy.Evidence(),
): Boolean {
    if (!enabled || !retentionOn) return false
    if (record.state != "stopped") return false
    if (!keepaliveTransientStop(record.detail)) return false
    if (record.systemHash.isNullOrBlank()) return false
    val economics = CacheKeepalivePolicy.economics(
        record.model.orEmpty(), record.contextTokens, record.maxOutputTokens)
        ?: return false
    val startedAt = if (record.startedAt > 0) record.startedAt else record.lastMainAt
    if (startedAt <= 0) return false
    if (record.repopulations > 0 && !record.protectionGraduated &&
        (record.protectionPingsRemaining <= 0 ||
            (record.protectionEndsAt > 0 && now > record.protectionEndsAt))) {
        return false
    }
    val forward = CacheKeepalivePolicy.forwardSpentUsd(
        record.totalCostUsd, record.budgetBaselineUsd)
    val budget = CacheKeepalivePolicy.maxTotalCostUsd(
        economics, ((now - startedAt) / 60_000L).toInt(),
        record.currentIntervalMinutes, record.consecutiveFullHits, evidence, now)
    if (record.repopulations > 0 && !record.protectionGraduated) {
        return forward + CacheKeepalivePolicy.nextPingReserveUsd(
            economics, record.lastCostUsd) <= minOf(budget,
            CacheKeepalivePolicy.PROTECT_MAX_PINGS *
                economics.worstCachedPingCostUsd) +
            CacheKeepalivePolicy.COST_EPSILON_USD
    }
    return CacheKeepalivePolicy.shouldContinueReason(
        record.pingsSent, maxPings, startedAt, now, forward,
        CacheKeepalivePolicy.nextPingReserveUsd(economics, record.lastCostUsd),
        budget,
    ) == null
}

/**
 * How long a ping may stay in flight before foreground recovery
 * treats it as dead (process killed mid-ping). Measured from the
 * ping's own start stamp, never from last main/ping activity:
 * the idle gap before a ping is one full interval (25m+), so
 * ageing a live ping from lastMainAt/lastPingAt read every
 * in-flight ping as stale and any activity resume during it
 * flipped it back to scheduled and REPLACE-enqueued a second
 * worker, cancelling the running ping (possibly after it billed,
 * with no usage recorded) and billing a replacement ping.
 */
internal const val KEEPALIVE_PING_STALE_MS = 15 * 60_000L

internal fun keepalivePingingStale(record: KeepaliveRecord, now: Long): Boolean =
    record.state == "pinging" &&
        // No stamp: a record written by a build predating the
        // stamp, so the process that was pinging is gone by
        // construction (this code only runs in a newer process).
        (record.pingStartedAt <= 0L ||
            now - record.pingStartedAt > KEEPALIVE_PING_STALE_MS)

/**
 * Next ping time when foreground re-arms a stopped record. The
 * interval runs from the last activity that warmed the prefix —
 * the last ping when there is one, not only the last main turn.
 * Anchoring to lastMainAt alone fired an immediate extra ping
 * minutes after a successful one whenever the stop landed right
 * after a ping (global-cap stop, toggle off/on), spending a ping
 * and budget for no extra coverage. A failure stop at its due
 * time still retries immediately: its anchor is the previous
 * ping plus one interval, already past.
 */
internal fun keepaliveRearmNextPingAt(record: KeepaliveRecord, now: Long): Long {
    val interval = record.currentIntervalMinutes.takeIf { it > 0 }
        ?: CacheKeepalivePolicy.START_INTERVAL_MINUTES
    val lastWarmAt = maxOf(record.lastMainAt, record.lastPingAt)
    // A failure stop also waits out its bounded backoff from the
    // stop itself: foreground churn a minute after a failed ping
    // must not re-fire it immediately, and repeated gate stops
    // cannot cycle faster than the backoff. The floor is anchored
    // to stoppedAt, so a stop from hours ago is already past it
    // and re-arms due now; it never pushes a re-arm indefinitely.
    val failureFloor = if (record.stoppedAt > 0 &&
        (record.detail.startsWith("ping failed") ||
            record.detail.startsWith("keepalive worker failed") ||
            record.detail.startsWith("arming failed"))
    ) {
        record.stoppedAt +
            keepaliveFailureBackoffMs(record.consecutivePingFailures)
    } else 0L
    return maxOf(now, lastWarmAt + interval * 60_000L, failureFloor)
}

/**
 * Next ping when foreground re-arms a transient stop. After an app
 * update the ping is due now, exactly like an armed record's
 * update re-arm: the new build's routing may differ, so waiting
 * out the old interval leaves the return request cold while a
 * due CONNECTED ping could have re-warmed it. Without a version
 * change the interval still anchors to last warm activity.
 */
internal fun keepaliveTransientRearmNextPingAt(
    record: KeepaliveRecord,
    now: Long,
    appVersionChanged: Boolean,
): Long = if (appVersionChanged) now else keepaliveRearmNextPingAt(record, now)

/**
 * Why this chat is or is not armed, as one bounded token for
 * identity diagnostics. chats=0/coveredNow=0/queued=0 alone
 * cannot separate a chat that was never eligible (gate stop,
 * named in keepaliveStop) from a registration bug (eligible,
 * transiently stopped, foreground already ran, still not
 * re-armed) or from no record at all (arming never landed).
 * A new-user-turn stop is judged by the prior detail it
 * preserved, suffixed BeforeTurn, because diagnostics run after
 * that cancel overwrote the detail.
 */
internal fun keepaliveArmDiagnostic(record: KeepaliveRecord?): String {
    if (record == null) return "noneNoRecord"
    if (record.coveredBeforeTurn) return "armedBeforeTurn"
    when (record.state) {
        "scheduled", "pinging" -> return "armed"
        "queued" -> return "queued"
    }
    val fromPrior = record.detail == "new user turn" &&
        record.priorDetail.isNotBlank()
    val detail = if (fromPrior) record.priorDetail else record.detail
    val base = when {
        detail.startsWith("not eligible") ||
        detail.startsWith("likely cold after app update") -> "notEligible"
        detail == "disabled in settings" ||
            detail == "24h retention is off" -> "disabled"
        keepaliveTransientStop(detail) -> "transientNotRearmed"
        detail.startsWith("awaiting next main turn") ->
            "transientNotRearmed"
        else -> "stoppedTerminal"
    }
    return if (fromPrior) base + "BeforeTurn" else base
}

/**
 * An arming throw after the scheduled record already landed
 * (WorkManager enqueue, promotion) must not overwrite it with a
 * stopped gate record: the record is the registration, and
 * foreground recovery re-enqueues its work. Only a throw before
 * any live record exists records the transient gate stop.
 */
internal fun keepaliveArmingFailureKeepsRecord(
    record: KeepaliveRecord?,
): Boolean = record != null &&
    (record.state == "scheduled" || record.state == "queued")

/**
 * Foreground recovery runs on every activity resume — rotation,
 * activity transitions, returning from a system screen — and
 * each pass re-enqueues every scheduled chat with REPLACE,
 * rewrites overdue details, and launches orphan/transient
 * sweeps. Unthrottled, resume churn could repeatedly cancel an
 * overdue worker before it ran and hammered prefs/WorkManager
 * on the main thread. One pass a minute is far inside the 25m+
 * ping interval; the process-start pass (lastRecoverAt = 0) and
 * the first return after a long background gap always run, and
 * a backwards clock never blocks recovery.
 */
internal const val KEEPALIVE_FOREGROUND_RECOVER_MIN_INTERVAL_MS = 60_000L

internal fun keepaliveForegroundRecoverDue(lastRecoverAt: Long, now: Long): Boolean =
    lastRecoverAt <= 0L || now < lastRecoverAt ||
        now - lastRecoverAt >= KEEPALIVE_FOREGROUND_RECOVER_MIN_INTERVAL_MS

/**
 * Whether an overdue scheduled record's detail should be
 * replaced by the generic recovered-on-foreground note. Not
 * when it already says that (the rewrite saved records on every
 * resume), and not over a specific re-arm or global-cap reason,
 * which the generic force-stopped claim would erase and may
 * misstate (Doze or a metered connection also delay work).
 */
internal fun keepaliveShouldMarkRecoveredOnForeground(detail: String): Boolean =
    detail != "recovered on foreground; background work cannot run while force-stopped" &&
        !detail.startsWith("rearmed") &&
        !detail.startsWith("global keepalive cost cap reached")

/** Selection candidate: recency is last main turn, not last ping. */
internal fun keepaliveCandidate(
    record: KeepaliveRecord,
): KeepaliveCandidate = KeepaliveCandidate(
    sessionId = record.sessionId,
    contextTokens = record.contextTokens,
    lastMainAt = record.lastMainAt.takeIf { it > 0 } ?: record.capturedAt,
    queued = record.state == "queued",
    queuedSince = record.queuedSince,
    nextPingAt = record.nextPingAt,
    pingsSent = record.pingsSent,
)

/**
 * Global keepalive spend ledger entries (timestamp to USD), persisted
 * across idle periods. The global cap used to sum current records
 * only, but scheduling a new idle period overwrites a chat's record
 * and erased its earlier spend from the window, so cycling chats
 * could exceed the global cap. The ledger survives record
 * replacement, process death, and app update. Entries are forward
 * protection spend only: first-repopulation sunk cost is excluded by
 * [CacheKeepalivePolicy.globalLedgerCostUsd] (4.1-171).
 */
internal fun keepaliveGlobalSpendUsd(
    entries: List<Pair<Long, Double>>,
    now: Long,
): Double = entries
    .filter { it.first >= now - CacheKeepalivePolicy.GLOBAL_SPEND_WINDOW_MS }
    .sumOf { it.second.coerceAtLeast(0.0) }

internal fun appendKeepaliveSpend(
    entries: List<Pair<Long, Double>>,
    now: Long,
    costUsd: Double,
): List<Pair<Long, Double>> = (entries
    .filter { it.first >= now - CacheKeepalivePolicy.GLOBAL_SPEND_WINDOW_MS } +
    (now to costUsd.coerceAtLeast(0.0)))
    .takeLast(4096)

/**
 * Final-turn tail a ping may append after the captured prefix,
 * in estimated tokens. The tail bills at the full input price on
 * the first ping (it was never in the warmed prefix), while the
 * reserve prices the bound at the cached rate, so an unbounded
 * tail — a huge tool result committed after the last main
 * request, before a cancel — could blow the per-chat budget and
 * the global ceiling in one ping. Past the bound the tail is
 * dropped: the captured prefix still re-warms, and the next main
 * turn pays the tail fresh once, exactly as it would after an
 * eviction. Image tails drop too; image tokens are unpriced here.
 */
internal const val KEEPALIVE_MAX_TAIL_TOKENS = 4_096

internal fun cacheKeepaliveMessages(
    captured: List<ChatMessage>,
    persistedAfterCapture: List<ChatMessage>,
    maxTailChars: Int = KEEPALIVE_MAX_TAIL_TOKENS * 4,
): List<ChatMessage> {
    val stable = captured.filterNot { it.ephemeral }
    val capturedIds = stable.map { it.id }.toSet()
    val tail = persistedAfterCapture.filter { it.id !in capturedIds }
    val tailChars = tail.sumOf { it.text.length + it.thinking.length }
    val finalTurn = if (tail.any { it.images.isNotEmpty() } ||
        tailChars > maxTailChars.coerceAtLeast(0)) {
        emptyList()
    } else tail
    return stable + finalTurn + ChatMessage(
        role = Role.USER,
        text = "Cache keepalive. Reply OK. Do not call tools.",
        ephemeral = true,
    )
}

/**
 * Ping options: exact prefix, minimal generation. System, tools,
 * history, routing class, key, strip level, and retention replay
 * the captured main request exactly, because those decide which
 * cached prefix the ping touches. Cache-relevant generation
 * params replay too: thinking level, reasoning summary, force-off
 * flag, and custom reasoning mappings match the captured main
 * turn exactly, so paramsHash parity holds. The sole documented
 * difference is maxOutputTokens=16, bounding output cost even at
 * thinking Max; no evidence shows cache identity buckets by
 * output cap. Only the cache labels change
 * besides: diagnostics and usage record "keepalive", while the
 * wire routing class stays pinned to the captured main class so
 * the Meta prompt_cache_key matches the main turn exactly.
 * Retention is requested explicitly; the manager only schedules
 * and pings while the user toggle is on. The debug group and
 * attempt are reset so the ping is its own debug-console request,
 * stamped with the recorded key slot it actually sends on.
 */
/**
 * Duplicate-item 400s are recoverable: dedupe, retry once, keep
 * schedule. Only when the first attempt reported no usage: a
 * failure after usage already billed, and retrying would bill a
 * second ping whose predecessor cost no ledger recorded, leaking
 * past the per-chat budget and the global ceiling.
 */
internal fun shouldRetryKeepaliveDuplicate(
    failure: String?,
    attempt: Int,
    usageReceived: Boolean = false,
): Boolean =
    attempt == 1 && !usageReceived &&
        ResponsesInputDedupe.isDuplicateItemError(failure)

internal fun keepalivePingDetail(
    ping: Int, idleMinutes: Int, hitPercent: Double,
    dedupedCount: Int, recovered: Boolean,
    nextIntervalMinutes: Int = 0, baseIntervalMinutes: Int = 0,
    fullHitStreak: Int = 0,
    fallbackLabels: List<String> = emptyList(),
): String = buildString {
    append("ping $ping after ${idleMinutes}m idle, ${"%.1f".format(hitPercent)}% cached")
    if (dedupedCount > 0) append(", deduped $dedupedCount duplicate item(s)")
    if (recovered) append(", retry recovered")
    if (fallbackLabels.isNotEmpty()) {
        append(", 400 fallback recovered (${fallbackLabels.joinToString(",")})")
    }
    if (nextIntervalMinutes > 0) {
        append(", next ping in ${nextIntervalMinutes}m")
        if (baseIntervalMinutes > 0 && nextIntervalMinutes > baseIntervalMinutes) {
            append(" (backoff after $fullHitStreak consecutive full hits)")
        }
    }
}

/**
 * Structured name of the cap in a stop detail, for identity proof.
 * The free-text detail camelized and truncated read as a generic
 * "pingDurationOrCostCapReached" on device, which hid that the
 * cached-spend budget, not the duration or ping-count cap, was the
 * binding limit. Exact cap or "none", never a merged label.
 */
internal fun keepaliveStopCap(detail: String): String {
    val text = detail.lowercase()
    return when {
        "cached-spend budget" in text -> "cachedSpendBudget"
        "duration cap" in text -> "durationCap"
        "max pings cap" in text -> "maxPingsCap"
        "hard cost cap" in text -> "hardCostCap"
        "global keepalive cost cap" in text -> "globalCostCap"
        else -> "none"
    }
}

/**
 * Persisted ping-failure stop detail. The provider error is parsed
 * into structured fields and rendered sanitized at a generous cap
 * (see ProviderErrorCapture): the raw JSON used to persist verbatim
 * and identity diagnostics then truncated it mid-message at 48
 * camel chars, losing the reason entirely. This detail is saved in
 * the keepalive record (detail, then priorDetail), so the full
 * reason survives process death and app update.
 */
internal fun keepaliveFailureDetail(
    failure: String, dedupedCount: Int, recovered: Boolean,
    fallbackLabels: List<String> = emptyList(),
    noRetryReason: String? = null,
): String = buildString {
    append(when {
        fallbackLabels.isNotEmpty() ->
            "ping failed after ${fallbackLabels.size} 400 fallback(s) " +
                "(${fallbackLabels.joinToString(",")}): "
        recovered -> "ping failed after dedupe retry: "
        noRetryReason != null -> "ping failed, not retried ($noRetryReason): "
        else -> "ping failed, not retried: "
    })
    append(ProviderErrorCapture.capture(failure).render())
    if (dedupedCount > 0) append(" (deduped $dedupedCount duplicate item(s))")
}

/**
 * Identity stop token for a persisted detail. A captured provider
 * error names itself structurally (pingFailedHttp400 plus the error
 * type) instead of camelizing the whole detail into a 48-char
 * truncation that cuts mid-word; the full type/code/param/message
 * ride in their own keepaliveStop* identity fields. Other details
 * keep the bounded camel token.
 */
internal fun keepaliveStopToken(detail: String): String {
    val captured = ProviderErrorCapture.parseRendered(detail)
        ?: return keepaliveStopReasonToken(detail)
    val type = captured.type?.let { keepaliveStopReasonToken(it) }
        ?.takeIf { it != "none" }
        ?.replaceFirstChar { it.uppercase() }
    return ("pingFailedHttp${captured.httpCode}" + type.orEmpty()).take(48)
}

/**
 * Structured identity fields for the captured provider error in
 * [detail] or [priorDetail] (the failure moves to priorDetail when
 * a new turn overwrites detail), or empty when neither carries one.
 * Values are bounded camel/numeric tokens only, per identity rules;
 * the message token is capped well past the old 48-char truncation
 * so the reason itself is readable in diagnostics after a restart.
 */
internal fun keepaliveStopErrorFields(detail: String, priorDetail: String): List<String> {
    val captured = ProviderErrorCapture.parseRendered(detail)
        ?: ProviderErrorCapture.parseRendered(priorDetail)
        ?: return emptyList()
    fun token(value: String?, max: Int = 48): String? = value
        ?.let { keepaliveStopReasonToken(it, max) }?.takeIf { it != "none" }
    return listOfNotNull(
        captured.httpCode?.let { "keepaliveStopHttp=$it" },
        token(captured.type)?.let { "keepaliveStopErrorType=$it" },
        (token(captured.code) ?: if (captured.codeWasNull) "null" else null)
            ?.let { "keepaliveStopErrorCode=$it" },
        token(captured.param)?.let { "keepaliveStopErrorParam=$it" },
        token(captured.message, max = 240)?.let { "keepaliveStopMessage=$it" },
    )
}

/**
 * One compact, sanitized telemetry row per ping/return, to measure
 * the eviction curve: hit rate vs idle-since-last-touch separates a
 * resettable inactivity TTL (sharp cliff; set interval just under
 * it) from pressure-only eviction (smooth decay; keepalive loses
 * money and should go off). Numbers and booleans only — no session
 * id, prompt text, or key material can enter by construction.
 */
/**
 * Bounded camel token for a stop reason; free text can never enter a
 * row as-is. Secret-shaped substrings (keys, bearer values, URLs,
 * emails, long opaque ids) are redacted before camelizing, because
 * camelizing alone would keep a key's characters and only strip its
 * punctuation. The cap is [CacheDiagnostics.MAX_STOP_REASON_CHARS],
 * the same bound the identity sanitizer allows, so a full provider
 * error sentence survives instead of the old 48-char prefix that
 * ended mid-word at "...ErrorCodeNullMessageM". Single token, so
 * single-line by construction.
 */
internal fun keepaliveStopReasonToken(
    reason: String?,
    maxChars: Int = CacheDiagnostics.MAX_STOP_REASON_CHARS,
): String {
    val redacted = reason.orEmpty()
        .replace(Regex("""(?i)\bhttps?://\S+"""), "redacted")
        .replace(Regex("""\b\S+@\S+\.\S+\b"""), "redacted")
        .replace(Regex("""(?i)\b(bearer)\s+\S+"""), "$1 redacted")
        .replace(
            Regex("""(?i)\b(api[_-]?key|access[_-]?token|password|secret)\s*[:=]\s*\S+"""),
            "$1 redacted")
        .replace(Regex("""\b(?:sk|pk)-[A-Za-z0-9_-]{8,}\b"""), "redacted")
        .replace(Regex("""\b[A-Za-z0-9_-]{40,}\b"""), "redacted")
    return redacted.lowercase()
        .replace(Regex("[^a-z0-9]+"), " ").trim().split(" ")
        .filter { it.isNotBlank() }
        .mapIndexed { index, word ->
            if (index == 0) word else word.replaceFirstChar { it.uppercase() }
        }
        .joinToString("")
        .take(maxChars)
        .ifBlank { "none" }
}

internal fun keepaliveTelemetryRow(
    event: String,
    idleSinceLastTouchMin: Int,
    prefixTokens: Int,
    cachedTokens: Int,
    outputTokens: Int,
    intervalMin: Int,
    appVersionChanged: Boolean,
    hitPercent: Double? = null,
    costUsd: Double? = null,
    stopReason: String? = null,
    phase: String? = null,
    scheduledGapMin: Int? = null,
    actualGapMin: Int? = null,
    repopulated: Boolean? = null,
    repopulations: Int? = null,
    forwardSpentUsd: Double? = null,
    capFraction: Double? = null,
    noRetention: Boolean? = null,
): String = "event=${when (event) { "return", "stop" -> event else -> "ping" }}" +
    " idleSinceLastTouchMin=${idleSinceLastTouchMin.coerceAtLeast(0)}" +
    " prefixTokens=${prefixTokens.coerceAtLeast(0)}" +
    " cachedTokens=${cachedTokens.coerceAtLeast(0)}" +
    " outputTokens=${outputTokens.coerceAtLeast(0)}" +
    " intervalMin=${intervalMin.coerceAtLeast(0)}" +
    " appVersionChanged=${if (appVersionChanged) 1 else 0}" +
    (hitPercent?.takeIf { it.isFinite() }?.let {
        " hitPercent=${"%.1f".format(java.util.Locale.US, it.coerceIn(0.0, 100.0))}"
    } ?: "") +
    (costUsd?.takeIf { it.isFinite() }?.let {
        " costUsd=${"%.6f".format(java.util.Locale.US, it.coerceAtLeast(0.0))}"
    } ?: "") +
    (phase?.takeIf { it in setOf("dense", "ladder", "protect") }
        ?.let { " phase=$it" } ?: "") +
    (scheduledGapMin?.let { " scheduledGapMin=${it.coerceAtLeast(0)}" } ?: "") +
    (actualGapMin?.let { " actualGapMin=${it.coerceAtLeast(0)}" } ?: "") +
    (repopulated?.let { " repopulated=${if (it) 1 else 0}" } ?: "") +
    (repopulations?.let { " repopulations=${it.coerceAtLeast(0)}" } ?: "") +
    (forwardSpentUsd?.takeIf { it.isFinite() }?.let {
        " forwardSpentUsd=${"%.6f".format(java.util.Locale.US, it.coerceAtLeast(0.0))}"
    } ?: "") +
    (capFraction?.takeIf { it.isFinite() }?.let {
        " capFraction=${"%.3f".format(java.util.Locale.US, it.coerceAtLeast(0.0))}"
    } ?: "") +
    (noRetention?.let { " noRetention=${if (it) 1 else 0}" } ?: "") +
    (stopReason?.let { " stopReason=${keepaliveStopReasonToken(it)}" } ?: "")

internal fun cacheKeepaliveOptions(
    captured: RequestOptions,
    keySlot: Int = captured.debugKeySlot,
    registryStrip: Int = 0,
): RequestOptions = captured.copy(
    cacheClass = "keepalive",
    cacheRoutingClass = captured.cacheRoutingClass ?: captured.cacheClass,
    // Never reset the strip level: if the main turn only succeeded after
    // stripping cache fields, or the downgrade registry has since
    // recorded a strip, the ping must send the same stripped field set
    // first. Resending known-rejected fields would waste the ping on a
    // 400 the bounded fallback in KeepalivePingRetry then has to spend
    // one of its two attempts re-learning.
    cacheStrip = maxOf(captured.cacheStrip, registryStrip).coerceIn(0, 3),
    metaCacheRetention24h = true,
    // Params parity: thinking, reasoning summary, force-off flag,
    // and custom reasoning mappings replay the captured main turn
    // exactly, so paramsHash matches main. Only maxOutputTokens
    // differs (16): output cost stays bounded even at thinking
    // Max, and no evidence shows the provider buckets cache
    // identity by output cap. A 400 naming reasoning/summary/max
    // output is handled by the bounded ping-retry fallbacks.
    maxOutputTokens = CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS,
    debugGroup = null,
    debugAttempt = 1,
    debugKeySlot = keySlot,
)

/** Full diagnostic prefix identity: system, tools, and every message hash. */
internal fun keepaliveFullPrefixHash(
    systemHash: String?,
    toolsHash: String?,
    messageHashes: List<String>,
): String {
    if (systemHash.isNullOrBlank() || toolsHash.isNullOrBlank() ||
        messageHashes.isEmpty() || messageHashes.any { it.isBlank() }) return ""
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    fun part(value: String) {
        digest.update(value.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    part("ah2-keepalive-full-prefix-v1")
    part(systemHash)
    part(toolsHash)
    part(messageHashes.size.toString())
    messageHashes.forEach(::part)
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun keepalivePrefixExact(record: KeepaliveRecord): Boolean =
    record.lastInputTokens > 0 && record.lastPrefixHash.isNotEmpty() &&
        record.lastMismatchBucket == "none" &&
        record.lastFirstDiffOffset < 0
// Deduped count no longer breaks exact: the main serializer dedupes
// duplicate Responses items the same way, so a deduped ping prefix
// is the main wire prefix. Dec 30, 2026 double-cold read
// prefixExact=0 with firstDiff=-1 bucket=none purely from
// deduped=1, hiding that the ping was exact and the miss was
// provider-side eviction or cold routing (4.1-169).

/** Why the last ping gap was what it was, bounded token. */
internal fun keepaliveGapRule(
    scheduledGapMin: Int,
    intervalBeforePingMin: Int,
    phaseAtSend: String,
    configuredIntervalMin: Int,
): String = when {
    scheduledGapMin < 0 -> "unknown"
    phaseAtSend == "protect" -> "protect"
    scheduledGapMin == configuredIntervalMin &&
        (configuredIntervalMin >= 30 ||
            (configuredIntervalMin > CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES &&
                phaseAtSend !in setOf("ladder", "dense", "protect"))) -> "sparseUser"
    scheduledGapMin in CacheKeepalivePolicy.PROBE_LADDER_MINUTES &&
        scheduledGapMin != intervalBeforePingMin -> "ladder"
    scheduledGapMin == intervalBeforePingMin &&
        intervalBeforePingMin > 0 -> "interval"
    scheduledGapMin == CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES -> "dense"
    else -> "carried"
}

internal fun keepaliveRecentFullPrefixMatch(
    record: KeepaliveRecord,
    now: Long,
): Boolean {
    if (record.lastPingAt <= 0 || now - record.lastPingAt >= 15 * 60_000L) {
        return false
    }
    val recordedMessages = record.messageHashes.split(",")
        .filter { it.isNotBlank() }
    val expected = keepaliveFullPrefixHash(
        record.systemHash, record.toolsHash, recordedMessages)
    return expected.isNotEmpty() && record.lastPrefixHash == expected &&
        record.lastToolsHash == record.toolsHash
}

/**
 * Hash-only identity of the exact prefix a keepalive ping must replay.
 * Recorded at schedule time so a worker that runs after process death or
 * an app update can reconstruct the prefix from the frozen-system and
 * tool-schema disk snapshots plus DB history, then verify it byte for
 * byte by hash before pinging. No prompt text persists here.
 */
internal data class KeepalivePrefixRecord(
    val systemHash: String,
    val toolsHash: String,
    val messageHashes: List<String>,
    val chat: Boolean,
    val wireMessageHashes: List<String> = emptyList(),
)

internal fun keepalivePrefixRecord(
    side: SideContext,
    chat: Boolean,
): KeepalivePrefixRecord {
    val snapshot = CachePrefixLogger.snapshot(
        side.systemPrompt, side.tools, side.messages,
        side.config.type.name + "|" + side.config.baseUrl + "|" + side.config.model,
    )
    return KeepalivePrefixRecord(
        systemHash = snapshot.systemHash,
        toolsHash = snapshot.toolsHash,
        messageHashes = snapshot.messageHashes,
        chat = chat,
        wireMessageHashes = snapshot.wireMessageHashes,
    )
}

/**
 * True when [candidate] is the recorded prefix, allowing messages
 * committed after capture (the final answer) to append after it. Any
 * early difference, a rebuilt system prompt, a changed tool list, or a
 * hygiene rewrite stops the ping instead of billing a cold call.
 */
internal fun keepalivePrefixMatches(
    record: KeepalivePrefixRecord,
    systemPrompt: String,
    tools: List<com.androidharness.app.llm.ToolSchema>,
    messages: List<ChatMessage>,
    identity: String,
): Boolean {
    val candidate = CachePrefixLogger.snapshot(systemPrompt, tools, messages, identity)
    // Hash-format boundary (4.1-74 deep-sorted tool/reasoning hashes):
    // a record written by an older build carries legacy-format hashes
    // of the same wire bytes. Accepting only the current format
    // stopped keepalive as "(tools diverged)" across the update and
    // let the prefix evict during the idle gap (device 113->118).
    return candidate.systemHash == record.systemHash &&
        CachePrefixLogger.toolsHashMatches(record.toolsHash, candidate) &&
        candidate.messageHashes.size >= record.messageHashes.size &&
        CachePrefixLogger.historyPrefixEquivalent(
            record.messageHashes, candidate.messageHashes,
            candidate.legacyMessageHashes) &&
        (record.wireMessageHashes.isEmpty() ||
            CachePrefixLogger.historyPrefixEquivalent(
                record.wireMessageHashes, candidate.wireMessageHashes,
                candidate.legacyWireMessageHashes))
}

/**
 * Which recorded component a reconstructed candidate diverges at, for
 * the stop detail. "Exact prefix unavailable" alone hid whether the
 * system snapshot, tool snapshot, or one history message failed to
 * reconstruct, so the device row could not name the broken piece.
 */
internal fun keepalivePrefixMismatch(
    record: KeepalivePrefixRecord,
    systemPrompt: String,
    tools: List<com.androidharness.app.llm.ToolSchema>,
    messages: List<ChatMessage>,
    identity: String,
): String {
    val candidate = CachePrefixLogger.snapshot(systemPrompt, tools, messages, identity)
    return when {
        candidate.systemHash != record.systemHash -> "system"
        !CachePrefixLogger.toolsHashMatches(record.toolsHash, candidate) -> "tools"
        candidate.messageHashes.size < record.messageHashes.size -> "msgCount"
        else -> {
            val index = record.messageHashes.indices.firstOrNull {
                candidate.messageHashes[it] != record.messageHashes[it] &&
                    candidate.legacyMessageHashes.getOrNull(it) != record.messageHashes[it]
            }
            if (index != null) "msg[$index]"
            else if (record.wireMessageHashes.isNotEmpty() &&
                !CachePrefixLogger.historyPrefixEquivalent(
                    record.wireMessageHashes, candidate.wireMessageHashes,
                    candidate.legacyWireMessageHashes)) {
                val wireIndex = record.wireMessageHashes.indices.firstOrNull {
                    candidate.wireMessageHashes.getOrNull(it) !=
                        record.wireMessageHashes[it] &&
                        candidate.legacyWireMessageHashes.getOrNull(it) !=
                            record.wireMessageHashes[it]
                }
                "wireMsg[${wireIndex ?: -1}]"
            } else "none"
        }
    }
}

/** Restart ping requires exact captured options; stored bytes alone cannot restore custom reasoning maps. */
internal fun keepaliveRestartOptionsExact(record: KeepaliveRecord): Boolean =
    record.exactOptions

/**
 * Whether stored exact bytes may replay for [record] after process
 * restart or app update. Binding is content plus routing, never
 * generation or app version: generation equality used to be the
 * only key, and the exactOptions gate ran before the store was
 * even read, so a restamp, a crash between record and prefix
 * save, a hash-format change, or a capture with custom reasoning
 * discarded a persisted prefix whose system, tools, and routing
 * were unchanged (device: idle 535m across an update, keepalive
 * stopped exactPrefixUnavailable, return request 0% cached
 * despite the 8-chat/24MB store). Acceptance requires every
 * proof that can still be checked:
 * - kind and routing identity, when the file carries them, equal
 *   the record's (legacy files prove routing via hashes below);
 * - system hash equals the recorded system hash (or its SHA-256);
 * - tools hash matches in either hash format;
 * - messages are the recorded prefix by hash, or, when hashes
 *   cannot prove it (format change, truncated/empty hash list,
 *   exactOptions=false capture), the stored message ids are an
 *   exact prefix of the persisted DB ids, proving the stored
 *   head is still this chat's head.
 * Any changed system, tool list, route, or history head rejects.
 */
internal fun keepaliveStoredPrefixAcceptable(
    record: KeepaliveRecord,
    stored: KeepalivePrefixStore.Stored,
    identity: String,
    persistedMessageIds: List<String?>,
): Boolean {
    if (stored.chat != null && stored.chat != record.chat) return false
    fun routeMatches(storedValue: String?, recordValue: String?): Boolean =
        storedValue == null || storedValue == recordValue
    if (!routeMatches(stored.providerId, record.providerId) ||
        !routeMatches(stored.model, record.model) ||
        !routeMatches(stored.baseUrl, record.baseUrl) ||
        !routeMatches(stored.protocol, record.protocol) ||
        !routeMatches(stored.cacheRoutingClass, record.cacheRoutingClass)
    ) return false
    val snapshot = CachePrefixLogger.snapshot(
        stored.systemPrompt, stored.tools, stored.messages, identity)
    val systemMatches =
        (!record.systemHash.isNullOrBlank() &&
            snapshot.systemHash == record.systemHash) ||
            (!record.systemSha256.isNullOrBlank() &&
                FrozenSystemCache.sha256(stored.systemPrompt) ==
                record.systemSha256)
    if (!systemMatches) return false
    if (!CachePrefixLogger.toolsHashMatches(
            record.toolsHash.orEmpty(), snapshot)) return false
    val prefixRecord = KeepalivePrefixRecord(
        systemHash = record.systemHash.orEmpty(),
        toolsHash = record.toolsHash.orEmpty(),
        messageHashes = record.messageHashes.split(",")
            .filter { it.isNotBlank() },
        chat = record.chat,
        wireMessageHashes = record.wireMessageHashes.split(",")
            .filter { it.isNotBlank() },
    )
    if (prefixRecord.messageHashes.isNotEmpty() &&
        keepalivePrefixMatches(
            prefixRecord, stored.systemPrompt, stored.tools,
            stored.messages, identity)) return true
    // Id-head rescue: every stored message that carries a DB id
    // must sit at the same index in the persisted history.
    // Synthetic captured messages (compaction summary, injected
    // notes) carry no id; requiring ALL ids non-blank let one
    // such message kill the rescue and discard exact bytes whose
    // system, tools, and routing had already verified above.
    // At least one anchor is required, and an edited/truncated
    // head still mismatches at its first anchored index.
    val storedIds = stored.messages.map { it.id }
    val anchors = storedIds.withIndex()
        .filter { !it.value.isNullOrBlank() }
    return anchors.isNotEmpty() &&
        persistedMessageIds.size >= storedIds.size &&
        anchors.all { persistedMessageIds[it.index] == it.value }
}

/**
 * Whether a stop/cancel/gate reason keeps the stored exact
 * prefix. Everything keeps it except the reasons that make the
 * bytes themselves impermissible to resend: the chat was
 * deleted, its history was truncated, or a policy block forbids
 * resending the history. Replay re-verifies system, tools,
 * routing, and the history id head before billing
 * (keepaliveStoredPrefixAcceptable), and the store is bounded
 * (8 chats / 24MB, LRU), so retained bytes cannot bill a cold
 * call and cannot grow without limit. Purging on the other
 * stops forfeited the whole prefix whenever the reason later
 * cleared on its own: a failed ping, a key temporarily
 * unavailable after an update, a provider removed and re-added,
 * an unknown model price fixed by a catalog update, keepalive
 * toggled off and back on, or a new user turn whose own turn
 * then failed before re-arming. Each of those read at return as
 * chats0/covered0/pings0 with system, tools, and routing
 * unchanged, and the returning request billed fully cold.
 */
internal fun keepaliveStopKeepsStoredPrefix(reason: String): Boolean =
    !PolicyBlock.isPolicyText(reason) &&
        reason != "session deleted" &&
        reason != "history truncated"

/**
 * A chat stopped before an app update for a reason the update
 * itself may have fixed gets one re-arm under the new build:
 * exact-prefix acceptance (generation/version binding, hash
 * format), a key or provider the old build could not resolve,
 * an unknown model price, an eligibility or captured-params
 * verdict from old code. The ping still verifies
 * system/tools/routing and every cap before billing, so a
 * still-broken registration stops again without a cold call.
 * Stamping the current version at re-arm makes it once per
 * upgrade, never a foreground loop. Terminal-by-design stops
 * never re-arm here: caps and eviction (spend already decided),
 * a new user turn (the turn re-arms itself), deletion,
 * truncation, and policy blocks.
 */
internal fun keepaliveLegacyEvictionStop(record: KeepaliveRecord): Boolean =
    record.repopulations == 0 && record.budgetBaselineUsd == 0.0 &&
        (record.detail.startsWith("cache had evicted, ping repopulated it") ||
            record.detail.startsWith("retention probe evicted at "))

internal fun keepaliveShouldRearmAfterUpdate(
    record: KeepaliveRecord,
    appVersionChanged: Boolean,
    now: Long = 0L,
): Boolean {
    if (!appVersionChanged || record.state != "stopped") return false
    if (record.systemHash.isNullOrBlank()) return false
    val detail = record.detail
    if (PolicyBlock.isPolicyText(detail)) return false
    // Legacy repopulate-stop re-arms once after update, only while
    // the repopulated prefix may still be warm (2h protection window).
    if (keepaliveLegacyEvictionStop(record)) {
        val anchor = maxOf(record.lastPingAt, record.stoppedAt)
        return now > 0 && anchor > 0 &&
            now - anchor <= CacheKeepalivePolicy.PROTECTION_WINDOW_MS
    }
    return detail.startsWith("exact prefix unavailable") ||
        detail.startsWith("exact prefix changed") ||
        detail.startsWith("captured generation params changed") ||
        detail.startsWith("recorded provider key unavailable") ||
        detail.startsWith("provider was removed") ||
        detail.startsWith("provider or model changed") ||
        detail.startsWith("unknown or uneconomical price") ||
        detail.startsWith("not eligible")
}

internal fun keepaliveShouldRearmExactUnavailableAfterUpdate(
    record: KeepaliveRecord,
    appVersionChanged: Boolean,
): Boolean = appVersionChanged &&
    record.state == "stopped" &&
    record.detail.startsWith("exact prefix unavailable") &&
    !record.systemHash.isNullOrBlank()

/** Captured generation options rebuilt from the schedule-time record. */
internal fun reconstructedKeepaliveOptions(
    sessionId: String,
    maxOutputTokens: Int,
    thinking: ThinkingLevel,
    metaReasoningSummary: com.androidharness.app.data.MetaReasoningSummary,
    cacheClass: String,
    cacheRoutingClass: String,
    temperature: Double?,
    forceThinkingOff: Boolean,
    cacheStrip: Int,
    modelCatalogs: Map<String, List<com.androidharness.app.llm.ModelEntry>> = emptyMap(),
): RequestOptions = RequestOptions(
    maxOutputTokens = maxOutputTokens,
    thinking = thinking,
    cacheKey = sessionId,
    cacheClass = cacheClass,
    cacheRoutingClass = cacheRoutingClass,
    metaReasoningSummary = metaReasoningSummary,
    cacheStrip = cacheStrip.coerceIn(0, 3),
    metaCacheRetention24h = true,
    modelCatalogs = modelCatalogs,
    forceThinkingOff = forceThinkingOff,
    temperature = temperature,
)

/** The recorded identity of the key a keepalive ping must reuse. Never the key value. */
internal data class KeepaliveKeyIdentity(val keyId: String, val slot: Int)

/**
 * Identifies [apiKey] in the provider key pool by its stable key id and its
 * slot among enabled keys (the RotatingKeyProvider slot numbering). Null
 * when the key is blank or not in the pool: identity that cannot be named
 * cannot be reused, and guessing the first enabled key could ping on a
 * different key or team scope than the main turn warmed.
 */
internal fun keepaliveKeyIdentity(pool: ProviderKeyPool, apiKey: String): KeepaliveKeyIdentity? {
    if (apiKey.isBlank()) return null
    val enabled = pool.keys.filter { it.enabled }
    val slot = enabled.indexOfFirst { it.value == apiKey }
    return if (slot < 0) null else KeepaliveKeyIdentity(enabled[slot].id, slot)
}

/** Identity by saved-key id, for the key rotation reported as successful. */
internal fun keepaliveKeyIdentityById(pool: ProviderKeyPool, keyId: String?): KeepaliveKeyIdentity? {
    if (keyId.isNullOrBlank()) return null
    val enabled = pool.keys.filter { it.enabled }
    val slot = enabled.indexOfFirst { it.id == keyId }
    return if (slot < 0) null else KeepaliveKeyIdentity(enabled[slot].id, slot)
}

/**
 * The key value and current enabled slot to ping with, or null to stop.
 * Reuse is by recorded key id: the key must still exist, still be enabled,
 * and still hold the captured value. A pool reorder changes only the slot,
 * which is restamped; a replaced value under the same id is a different
 * key and stops the ping.
 */
internal fun keepaliveKeyForReuse(
    pool: ProviderKeyPool,
    recordedKeyId: String?,
    capturedApiKey: String,
    recordedKeyHash: String? = null,
): Pair<String, Int>? {
    if (recordedKeyId.isNullOrBlank()) return null
    val enabled = pool.keys.filter { it.enabled }
    val slot = enabled.indexOfFirst { it.id == recordedKeyId }
    if (slot < 0) return null
    // The recorded identity is the key that actually served the main
    // request, which after failover is not the captured starting key in
    // side.apiKey. Comparing the pool value against that starter made
    // every failover keepalive stop as "key changed". Verify against
    // the hash of the successful key recorded at schedule time instead;
    // a replaced value under the same id still stops the ping. Records
    // from older builds carry no hash and keep the starter comparison.
    val matches = if (!recordedKeyHash.isNullOrBlank()) {
        keepaliveKeyHash(enabled[slot].value) == recordedKeyHash
    } else {
        capturedApiKey.isNotBlank() && enabled[slot].value == capturedApiKey
    }
    if (!matches) return null
    return enabled[slot].value to slot
}

/** Hash of a key value for schedule-time identity records. Never the value. */
internal fun keepaliveKeyHash(apiKey: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest("ah2-keepalive-key-v1\u0000$apiKey".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

data class CacheKeepaliveStatus(
    val state: String = "idle",
    val sessionId: String? = null,
    val model: String? = null,
    val pingsSent: Int = 0,
    val lastPingAt: Long = 0L,
    val lastInputTokens: Int = 0,
    val lastCachedTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val totalCostUsd: Double = 0.0,
    val nextPingAt: Long = 0L,
    val detail: String = "",
) {
    val lastHitPercent: Double
        get() = if (lastInputTokens > 0) lastCachedTokens * 100.0 / lastInputTokens else 0.0
}


/** Durable per-chat keepalive record. Hashes and ids only, never prompt text or key values. */
internal data class KeepaliveRecord(
    val sessionId: String,
    val generation: String = "",
    val state: String = "idle",
    val model: String? = null,
    val providerId: String? = null,
    val baseUrl: String? = null,
    val protocol: String? = null,
    val keyId: String? = null,
    val keySlot: Int = -1,
    val keyHash: String? = null,
    val maxOutputTokens: Int = 32768,
    val thinking: String = "OFF",
    val metaReasoningSummary: String = "DETAILED",
    val cacheClass: String = "main",
    val cacheRoutingClass: String = "main",
    val hasTemperature: Boolean = false,
    val temperature: Float = 0f,
    val forceThinkingOff: Boolean = false,
    val cacheStrip: Int = 0,
    val noRetention: Boolean = false,
    val exactOptions: Boolean = false,
    val chat: Boolean = false,
    val systemHash: String? = null,
    val systemSha256: String? = null,
    val toolsHash: String? = null,
    val messageHashes: String = "",
    val wireMessageHashes: String = "",
    val capturedUserIds: String = "",
    val contextLimit: Int = 0,
    val capturedAt: Long = 0L,
    val lastMainAt: Long = 0L,
    val startedAt: Long = 0L,
    val contextTokens: Int = 0,
    val pingsSent: Int = 0,
    val lastPingAt: Long = 0L,
    val lastInputTokens: Int = 0,
    val lastCachedTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val totalCostUsd: Double = 0.0,
    val nextPingAt: Long = 0L,
    val detail: String = "",
    /**
     * Why the previous idle period did not ping (gate stop, overdue
     * schedule), preserved when a newer stop reason overwrites
     * [detail]. A new user turn arriving after 46 silent minutes used
     * to replace the gate/overdue trace with stop=newUserTurn alone,
     * so the silence itself became unexplainable.
     */
    val priorDetail: String = "",
    /** Consecutive full-hit pings this idle period; drives backoff. */
    val consecutiveFullHits: Int = 0,
    /** Effective interval to the next ping, base or backed off; 0 unset. */
    val currentIntervalMinutes: Int = 0,
    /** When this idle period stopped, so identity can age the stop. */
    val stoppedAt: Long = 0L,
    /**
     * versionCode that scheduled this idle period; 0 = legacy record.
     * Ping/stop telemetry compares it with the running build so a
     * ping that lands after an app update no longer logs
     * appVersionChanged=0 by construction.
     */
    val appVersionCode: Int = 0,
    /**
     * This chat was armed (scheduled/pinging/queued) when the current
     * user turn cancelled keepalive. Captured at cancel time because
     * identity diagnostics run after that cancel: without it, a cold
     * first request after a frozen-system rebuild reads as
     * keepalive-covered whenever any OTHER chat is armed, and a
     * genuinely covered chat reads as uncovered. Cleared on re-arm
     * and on any non-turn stop.
     */
    val coveredBeforeTurn: Boolean = false,
    /**
     * When the in-flight ping started; 0 unless state is
     * "pinging". Foreground stale-ping recovery ages from this,
     * not from last main/ping activity (see
     * [keepalivePingingStale]).
     */
    val pingStartedAt: Long = 0L,
    val queuedSince: Long = 0L,
    /**
     * Consecutive ping/gate failures this idle period; bounds the
     * self-scheduled backoff retry series (see
     * [keepaliveShouldScheduleFailureRetry]). Reset by a
     * successful ping and by a foreground/update/turn-end re-arm.
     */
    val consecutivePingFailures: Int = 0,
    val repopulations: Int = 0,
    val budgetBaselineUsd: Double = 0.0,
    val protectionEndsAt: Long = 0L,
    val protectionPingsRemaining: Int = 0,
    /** Tranche exhausted on a trailing full hit: normal caps bind,
     *  but the spent repopulation is not refunded. */
    val protectionGraduated: Boolean = false,
    val lastPingRepopulated: Boolean = false,
    val lastScheduledGapMin: Int = -1,
    val lastActualGapMin: Int = -1,
    val capFraction: Double = 0.0,
    val lastDedupedCount: Int = 0,
    val lastPingAppVersionCode: Int = 0,
    val lastPrefixChars: Int = 0,
    val lastPrefixHash: String = "",
    val lastFirstDiffOffset: Int = -1,
    val lastMismatchBucket: String = "",
    val lastPendingSchemaCount: Int = 0,
    val lastToolsHash: String = "",
    val lastPingStartedAt: Long = 0L,
    val lastPingFinishedAt: Long = 0L,
    val lastProviderRequestId: String = "",
    /** Ping vs main identity hashes (16 hex), diagnostic only. */
    val lastPingRoutingKeyHash: String = "",
    val lastPingParamsHash: String = "",
    val lastPingParamsNormalizedHash: String = "",
    val lastPingEndpointHash: String = "",
    val lastGapRule: String = "",
    val lastPhaseAtSend: String = "",
    val lastIntervalBeforePingMin: Int = -1,
    val lastConfiguredIntervalMin: Int = -1,
) {
    fun status(): CacheKeepaliveStatus = CacheKeepaliveStatus(
        state = state, sessionId = sessionId, model = model, pingsSent = pingsSent,
        lastPingAt = lastPingAt, lastInputTokens = lastInputTokens,
        lastCachedTokens = lastCachedTokens, lastCostUsd = lastCostUsd,
        totalCostUsd = totalCostUsd, nextPingAt = nextPingAt, detail = detail,
    )
    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        put("sessionId", sessionId); put("generation", generation); put("state", state)
        put("model", model ?: org.json.JSONObject.NULL); put("providerId", providerId ?: org.json.JSONObject.NULL)
        put("baseUrl", baseUrl ?: org.json.JSONObject.NULL); put("protocol", protocol ?: org.json.JSONObject.NULL)
        put("keyId", keyId ?: org.json.JSONObject.NULL); put("keySlot", keySlot)
        put("keyHash", keyHash ?: org.json.JSONObject.NULL); put("maxOutputTokens", maxOutputTokens)
        put("thinking", thinking); put("metaReasoningSummary", metaReasoningSummary)
        put("cacheClass", cacheClass); put("cacheRoutingClass", cacheRoutingClass)
        put("hasTemperature", hasTemperature); put("temperature", temperature.toDouble())
        put("forceThinkingOff", forceThinkingOff); put("cacheStrip", cacheStrip)
        put("noRetention", noRetention)
        put("exactOptions", exactOptions); put("chat", chat)
        put("systemHash", systemHash ?: org.json.JSONObject.NULL)
        put("systemSha256", systemSha256 ?: org.json.JSONObject.NULL)
        put("toolsHash", toolsHash ?: org.json.JSONObject.NULL)
        put("messageHashes", messageHashes); put("wireMessageHashes", wireMessageHashes)
        put("capturedUserIds", capturedUserIds)
        put("contextLimit", contextLimit); put("capturedAt", capturedAt)
        put("lastMainAt", lastMainAt); put("startedAt", startedAt)
        put("contextTokens", contextTokens); put("pingsSent", pingsSent)
        put("lastPingAt", lastPingAt); put("lastInputTokens", lastInputTokens)
        put("lastCachedTokens", lastCachedTokens); put("lastCostUsd", lastCostUsd)
        put("totalCostUsd", totalCostUsd); put("nextPingAt", nextPingAt); put("detail", detail)
        put("priorDetail", priorDetail)
        put("consecutiveFullHits", consecutiveFullHits)
        put("currentIntervalMinutes", currentIntervalMinutes)
        put("stoppedAt", stoppedAt)
        put("appVersionCode", appVersionCode)
        put("coveredBeforeTurn", coveredBeforeTurn)
        put("pingStartedAt", pingStartedAt); put("queuedSince", queuedSince)
        put("consecutivePingFailures", consecutivePingFailures)
        put("repopulations", repopulations)
        put("budgetBaselineUsd", budgetBaselineUsd.takeIf { it.isFinite() } ?: 0.0)
        put("protectionEndsAt", protectionEndsAt)
        put("protectionPingsRemaining", protectionPingsRemaining)
        put("protectionGraduated", protectionGraduated)
        put("lastPingRepopulated", lastPingRepopulated)
        put("lastScheduledGapMin", lastScheduledGapMin)
        put("lastActualGapMin", lastActualGapMin)
        put("capFraction", capFraction.takeIf { it.isFinite() } ?: 0.0)
        put("lastDedupedCount", lastDedupedCount)
        put("lastPingAppVersionCode", lastPingAppVersionCode)
        put("lastPrefixChars", lastPrefixChars)
        put("lastPrefixHash", lastPrefixHash)
        put("lastFirstDiffOffset", lastFirstDiffOffset)
        put("lastMismatchBucket", lastMismatchBucket)
        put("lastPendingSchemaCount", lastPendingSchemaCount)
        put("lastToolsHash", lastToolsHash)
        put("lastPingStartedAt", lastPingStartedAt)
        put("lastPingFinishedAt", lastPingFinishedAt)
        put("lastProviderRequestId", lastProviderRequestId)
        put("lastPingRoutingKeyHash", lastPingRoutingKeyHash)
        put("lastPingParamsHash", lastPingParamsHash)
        put("lastPingParamsNormalizedHash", lastPingParamsNormalizedHash)
        put("lastPingEndpointHash", lastPingEndpointHash)
        put("lastGapRule", lastGapRule)
        put("lastPhaseAtSend", lastPhaseAtSend)
        put("lastIntervalBeforePingMin", lastIntervalBeforePingMin)
        put("lastConfiguredIntervalMin", lastConfiguredIntervalMin)
    }
    companion object {
        fun fromJson(o: org.json.JSONObject): KeepaliveRecord? {
            // optString on an explicit JSON null yields the string
            // "null", so legacy/null fields go through isNull guards.
            fun raw(name: String): String = if (o.isNull(name)) "" else o.optString(name)
            fun rawOr(name: String, fallback: String): String =
                if (o.isNull(name)) fallback else o.optString(name, fallback)
            val sessionId = raw("sessionId").takeIf { it.isNotBlank() } ?: return null
            fun str(name: String): String? = raw(name).takeIf { it.isNotBlank() }
            return KeepaliveRecord(
                sessionId = sessionId, generation = raw("generation"),
                state = rawOr("state", "idle"), model = str("model"),
                providerId = str("providerId"), baseUrl = str("baseUrl"), protocol = str("protocol"),
                keyId = str("keyId"), keySlot = o.optInt("keySlot", -1), keyHash = str("keyHash"),
                maxOutputTokens = o.optInt("maxOutputTokens", 32768),
                thinking = rawOr("thinking", "OFF"),
                metaReasoningSummary = rawOr("metaReasoningSummary", "DETAILED"),
                cacheClass = rawOr("cacheClass", "main"),
                cacheRoutingClass = rawOr("cacheRoutingClass", "main"),
                hasTemperature = o.optBoolean("hasTemperature"), temperature = o.optDouble("temperature", 0.0).toFloat(),
                forceThinkingOff = o.optBoolean("forceThinkingOff"), cacheStrip = o.optInt("cacheStrip"),
                noRetention = o.optBoolean("noRetention", o.optInt("cacheStrip") >= 1),
                exactOptions = o.optBoolean("exactOptions"), chat = o.optBoolean("chat"),
                systemHash = str("systemHash"), systemSha256 = str("systemSha256"), toolsHash = str("toolsHash"),
                messageHashes = raw("messageHashes"),
                wireMessageHashes = raw("wireMessageHashes"),
                capturedUserIds = raw("capturedUserIds"),
                contextLimit = o.optInt("contextLimit"), capturedAt = o.optLong("capturedAt"),
                lastMainAt = o.optLong("lastMainAt"), startedAt = o.optLong("startedAt"),
                contextTokens = o.optInt("contextTokens").coerceAtLeast(0), pingsSent = o.optInt("pingsSent").coerceAtLeast(0),
                lastPingAt = o.optLong("lastPingAt"), lastInputTokens = o.optInt("lastInputTokens"),
                lastCachedTokens = o.optInt("lastCachedTokens").coerceAtLeast(0),
                lastCostUsd = o.optDouble("lastCostUsd", 0.0)
                    .takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0,
                totalCostUsd = o.optDouble("totalCostUsd", 0.0)
                    .takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0, nextPingAt = o.optLong("nextPingAt"),
                detail = raw("detail"), priorDetail = raw("priorDetail"),
                // Legacy records predate backoff: streak and interval
                // load as 0, which reads as base interval, no stretch.
                consecutiveFullHits = o.optInt("consecutiveFullHits").coerceAtLeast(0),
                currentIntervalMinutes = o.optInt("currentIntervalMinutes").coerceAtLeast(0),
                stoppedAt = o.optLong("stoppedAt"),
                appVersionCode = o.optInt("appVersionCode").coerceAtLeast(0),
                coveredBeforeTurn = o.optBoolean("coveredBeforeTurn"),
                pingStartedAt = o.optLong("pingStartedAt").coerceAtLeast(0L),
                queuedSince = o.optLong("queuedSince").coerceAtLeast(0L),
                // Legacy records predate failure retries: no series
                // in progress, so the first failure may retry.
                consecutivePingFailures =
                    o.optInt("consecutivePingFailures").coerceAtLeast(0),
                repopulations = o.optInt("repopulations").coerceIn(0, 1),
                budgetBaselineUsd = o.optDouble("budgetBaselineUsd", 0.0)
                    .takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0,
                protectionEndsAt = o.optLong("protectionEndsAt").coerceAtLeast(0L),
                protectionPingsRemaining =
                    o.optInt("protectionPingsRemaining").coerceIn(0, 8),
                protectionGraduated = o.optBoolean("protectionGraduated"),
                lastPingRepopulated = o.optBoolean("lastPingRepopulated"),
                lastScheduledGapMin = o.optInt("lastScheduledGapMin", -1),
                lastActualGapMin = o.optInt("lastActualGapMin", -1),
                capFraction = o.optDouble("capFraction", 0.0)
                    .takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0,
                lastDedupedCount = o.optInt("lastDedupedCount").coerceAtLeast(0),
                lastPingAppVersionCode = o.optInt("lastPingAppVersionCode").coerceAtLeast(0),
                lastPrefixChars = o.optInt("lastPrefixChars").coerceAtLeast(0),
                lastPrefixHash = raw("lastPrefixHash"),
                lastFirstDiffOffset = o.optInt("lastFirstDiffOffset", -1),
                lastMismatchBucket = raw("lastMismatchBucket"),
                lastPendingSchemaCount = o.optInt("lastPendingSchemaCount").coerceAtLeast(0),
                lastToolsHash = raw("lastToolsHash"),
                lastPingStartedAt = o.optLong("lastPingStartedAt").coerceAtLeast(0L),
                lastPingFinishedAt = o.optLong("lastPingFinishedAt").coerceAtLeast(0L),
                lastProviderRequestId = raw("lastProviderRequestId"),
                lastPingRoutingKeyHash = raw("lastPingRoutingKeyHash"),
                lastPingParamsHash = raw("lastPingParamsHash"),
                lastPingParamsNormalizedHash = raw("lastPingParamsNormalizedHash"),
                lastPingEndpointHash = raw("lastPingEndpointHash"),
                lastGapRule = raw("lastGapRule"),
                lastPhaseAtSend = raw("lastPhaseAtSend"),
                lastIntervalBeforePingMin = o.optInt("lastIntervalBeforePingMin", -1),
                lastConfiguredIntervalMin = o.optInt("lastConfiguredIntervalMin", -1),
            )
        }
    }
}

/** Live keepalive states: armed to ping this chat's exact prefix. */
internal fun keepaliveIsLive(state: String): Boolean =
    state == "scheduled" || state == "pinging" || state == "queued"

/**
 * Whether THIS chat's prefix was keepalive-covered for the request
 * being diagnosed. Live now, or armed when the current turn's cancel
 * landed ([KeepaliveRecord.coveredBeforeTurn]). Never derived from
 * other chats' coverage: the 2026-12-24 cold request reported
 * keepaliveState=none with keepaliveCoveredNow=1 because a different
 * chat was armed, which sent diagnosis after a rebuild-orphans-
 * keepalive theory for a chat that had no record at all.
 */
internal fun keepaliveCoveredForTurn(record: KeepaliveRecord?): Boolean =
    record != null && (keepaliveIsLive(record.state) || record.coveredBeforeTurn)

/**
 * Record transition for a per-session cancel. A new-user-turn cancel
 * preserves whether the chat was armed into
 * [KeepaliveRecord.coveredBeforeTurn] (idempotent across a repeated
 * cancel in the same turn); every other reason clears it, so stale
 * coverage never leaks into a later turn's diagnostics. The frozen
 * rebuild itself is deliberately not deferred for a covered chat:
 * volatile inputs already defer in FrozenSystemCache, and the
 * remaining rebuild triggers are intentional (settings, pinned
 * instructions, conversation) whose new bytes must apply; the
 * rebuilt prefix is re-armed by scheduleAfterMainTurn.
 */
internal fun keepaliveAfterCancel(
    record: KeepaliveRecord,
    reason: String,
    now: Long,
): KeepaliveRecord = record.copy(
    state = "stopped", nextPingAt = 0L, detail = reason, pingStartedAt = 0L,
    priorDetail = keepalivePriorDetail(record, reason, now),
    stoppedAt = if (record.state == "stopped" && record.stoppedAt > 0) {
        record.stoppedAt
    } else now,
    coveredBeforeTurn = reason == "new user turn" &&
        (keepaliveIsLive(record.state) || record.coveredBeforeTurn),
)

/**
 * Multi-chat Meta cache keepalive. The exact request prefix lives in
 * SideContexts memory while the process survives. Persisted state
 * contains ids, counts, times, cost, and hash-only prefix identity,
 * never prompt text or credentials. If Android kills the process or the
 * app updates before the ping, the worker reconstructs the prefix from
 * the frozen-system and tool-schema disk snapshots plus DB history and
 * verifies it against the recorded hashes; any mismatch stops instead
 * of billing a cold call.
 */
/**
 * Network policy for ping execution. Future background pings stay
 * unmetered-only: each re-uploads the whole prefix, and metered
 * data can cost more than the API saving. But unmetered-only also
 * meant a due ping on 5G sat scheduled-and-overdue with 0 pings
 * sent while the record said "due now". So a ping already due at
 * enqueue time (foreground recovery) may use any connected
 * network, and a future ping gets one metered fallback 30 minutes
 * after its due time. Metered execution is therefore bounded to
 * at most one ping per interval per chat, only after the cheap
 * unmetered path had its chance, and only while the expected
 * cold-miss saving still dwarfs one cached ping.
 */
internal fun keepalivePrimaryNetworkType(nextPingAt: Long, now: Long): NetworkType =
    if (nextPingAt in 1..now) NetworkType.CONNECTED else NetworkType.UNMETERED

internal fun keepaliveMeteredFallbackDelayMs(
    nextPingAt: Long, now: Long, spacingMinutes: Int = 0,
): Long? = if (nextPingAt > now) {
    // Dense/protect spacing: due+5 keeps gap near intended spacing.
    // Ladder spacing: due+30 protects metered data.
    val extra = if (spacingMinutes in 1..45) 5L else 30L
    (nextPingAt - now) + extra * 60L * 1_000L
} else null

/**
 * Delay for a queued chat's promotion work. Future due time: fire
 * then. Already due: promoteQueued has just run selection and this
 * chat lost, so an immediate worker would only re-run the same
 * selection in a busy loop; recheck after a bounded interval
 * instead (a covered chat stopping or finishing a ping re-runs
 * promotion sooner). Without the recheck, the consumed promotion
 * worker left a losing queued chat with no work at all, and the
 * enqueue signature dedupe blocked re-arming it.
 */
internal const val KEEPALIVE_PROMOTION_RECHECK_MS = 30L * 60L * 1_000L

internal fun keepalivePromotionDelayMs(nextPingAt: Long, now: Long): Long =
    if (nextPingAt > now) nextPingAt - now else KEEPALIVE_PROMOTION_RECHECK_MS

/**
 * Sessions inside a manual compaction, for the no-double-send
 * coordination in [CacheKeepaliveManager.withManualCompaction].
 * Enter returns true only for the outermost entry, so a nested
 * call runs under the outer coordination instead of cancelling
 * and waiting again.
 */
internal class ManualCompactionGuard {
    private val sessions = mutableSetOf<String>()
    @Synchronized fun enter(sessionId: String): Boolean = sessions.add(sessionId)
    @Synchronized fun exit(sessionId: String) { sessions.remove(sessionId) }
    @Synchronized fun active(sessionId: String): Boolean = sessionId in sessions
}

class CacheKeepaliveManager(
    private val context: Context,
    private val container: AppContainer,
) {
    private val prefs = context.getSharedPreferences("cache_keepalive", Context.MODE_PRIVATE)
    private val prefixStore = KeepalivePrefixStore(
        java.io.File(context.noBackupFilesDir, "keepalive-prefix"),
    )
    // One lock for every record/global-spend load-modify-save.
    // Individual load/save calls were @Synchronized before, but the
    // composite sequences (cancel, promote, gate stop, schedule,
    // worker failure) raced each other across the up-to-3 ping
    // workers plus main-thread schedule/cancel: lost updates could
    // erase a chat's totalCostUsd, resurrect a stopped record, or
    // undercount the global spend ledger. Never held across a
    // network or suspend call; synchronized monitors are reentrant,
    // so nested load/save/promote calls under the lock are fine.
    private val recordsLock = Any()
    private val enqueuedSignatures = mutableMapOf<String, String>()
    // One ping at a time across chats: the global ceiling check
    // reads the spend ledger, then the network call bills, then
    // the ledger records it. Three workers racing that sequence
    // each checked the same pre-spend ledger and could all bill
    // past the ceiling. Serializing makes each check see the
    // previous ping's actual spend; a queued ping re-checks every
    // cap when it runs, so lateness never becomes overspend.
    private val pingMutex = Mutex()
    // Sessions inside a manual compaction. A ping for one of these
    // must never start: it would re-send the pre-fold prefix beside
    // the summary request (double-send) and re-warm bytes the fold
    // is about to replace.
    private val manualCompactionGuard = ManualCompactionGuard()
    // Foreground orphan sweep (see recoverOnForeground): session
    // existence is a suspend DB read, so it cannot run under
    // recordsLock or on the caller's thread.
    private val sweepScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Last foreground-recovery pass, guarded by recordsLock:
    // recoverOnForeground is called on every activity resume.
    private var lastForegroundRecoverAt = 0L
    // One transient re-arm sweep at a time; resume churn used to
    // pile up settings reads behind the records lock.
    private val transientSweepInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private var cachedRecordsRaw: String? = null
    private var cachedRecords: Map<String, KeepaliveRecord>? = null
    private val mutableStatus = MutableStateFlow(loadStatus())
    val status: StateFlow<CacheKeepaliveStatus> = mutableStatus

    private fun legacyRecord(): KeepaliveRecord? {
        val sessionId = prefs.getString("sessionId", null)?.takeIf { it.isNotBlank() } ?: return null
        return KeepaliveRecord(
            sessionId = sessionId,
            generation = prefs.getString("generation", "") ?: "",
            state = prefs.getString("state", "idle") ?: "idle",
            model = prefs.getString("model", null),
            providerId = prefs.getString("providerId", null),
            baseUrl = prefs.getString("baseUrl", null),
            protocol = prefs.getString("protocol", null),
            keyId = prefs.getString("keyId", null),
            keySlot = prefs.getInt("keySlot", -1),
            keyHash = prefs.getString("keyHash", null),
            maxOutputTokens = prefs.getInt("maxOutputTokens", 32768),
            thinking = prefs.getString("thinking", "OFF") ?: "OFF",
            metaReasoningSummary = prefs.getString("metaReasoningSummary", "DETAILED") ?: "DETAILED",
            cacheClass = prefs.getString("cacheClass", "main") ?: "main",
            cacheRoutingClass = prefs.getString("cacheRoutingClass", "main") ?: "main",
            hasTemperature = prefs.getBoolean("hasTemperature", false),
            temperature = prefs.getFloat("temperature", 0f),
            forceThinkingOff = prefs.getBoolean("forceThinkingOff", false),
            cacheStrip = prefs.getInt("cacheStrip", 0),
            exactOptions = prefs.getBoolean("exactOptions", false),
            chat = prefs.getBoolean("chat", false),
            systemHash = prefs.getString("systemHash", null),
            systemSha256 = prefs.getString("systemSha256", null),
            toolsHash = prefs.getString("toolsHash", null),
            messageHashes = prefs.getString("messageHashes", "") ?: "",
            capturedUserIds = prefs.getString("capturedUserIds", "") ?: "",
            contextLimit = prefs.getInt("contextLimit", 0),
            capturedAt = prefs.getLong("capturedAt", 0L),
            lastMainAt = prefs.getLong("lastMainAt", 0L),
            startedAt = prefs.getLong("startedAt", 0L),
            contextTokens = prefs.getInt("contextTokens", 0),
            pingsSent = prefs.getInt("pingsSent", 0),
            lastPingAt = prefs.getLong("lastPingAt", 0L),
            lastInputTokens = prefs.getInt("lastInputTokens", 0),
            lastCachedTokens = prefs.getInt("lastCachedTokens", 0),
            lastCostUsd = prefs.getFloat("lastCostUsd", 0f).toDouble(),
            totalCostUsd = prefs.getFloat("totalCostUsd", 0f).toDouble(),
            nextPingAt = prefs.getLong("nextPingAt", 0L),
            detail = prefs.getString("detail", "") ?: "",
        )
    }

    private fun loadRecords(): MutableMap<String, KeepaliveRecord> =
        synchronized(recordsLock) {
        val raw = prefs.getString("recordsJson", null)
        if (raw != null && raw == cachedRecordsRaw) {
            cachedRecords?.let { return it.toMutableMap() }
        }
        val records = mutableMapOf<String, KeepaliveRecord>()
        if (!raw.isNullOrBlank()) {
            runCatching {
                val array = org.json.JSONArray(raw)
                for (i in 0 until array.length()) {
                    KeepaliveRecord.fromJson(array.optJSONObject(i) ?: continue)
                        ?.let { records[it.sessionId] = it }
                }
            }
        }
        if (records.isEmpty()) legacyRecord()?.let { records[it.sessionId] = it }
        cachedRecordsRaw = raw
        cachedRecords = records.toMap()
        records
        }

    private fun saveRecords(records: Map<String, KeepaliveRecord>) =
        synchronized(recordsLock) {
        val array = org.json.JSONArray()
        records.values.sortedByDescending { it.lastMainAt }.take(32).forEach { array.put(it.toJson()) }
        val aggregate = aggregateStatus(records.values)
        mutableStatus.value = aggregate
        val raw = array.toString()
        cachedRecordsRaw = raw
        cachedRecords = records.values.sortedByDescending { it.lastMainAt }.take(32)
            .associateBy { it.sessionId }
        prefs.edit()
            .putString("recordsJson", raw)
            // Legacy aggregate fields keep older builds/settings readable.
            .putString("state", aggregate.state)
            .putString("sessionId", aggregate.sessionId)
            .putString("model", aggregate.model)
            .putInt("pingsSent", aggregate.pingsSent)
            .putLong("lastPingAt", aggregate.lastPingAt)
            .putInt("lastInputTokens", aggregate.lastInputTokens)
            .putInt("lastCachedTokens", aggregate.lastCachedTokens)
            .putFloat("lastCostUsd", aggregate.lastCostUsd.toFloat())
            .putFloat("totalCostUsd", aggregate.totalCostUsd.toFloat())
            .putLong("nextPingAt", aggregate.nextPingAt)
            .putString("detail", aggregate.detail)
            .apply()
        Unit
        }

    private fun aggregateStatus(records: Collection<KeepaliveRecord>): CacheKeepaliveStatus {
        val active = records.filter { it.state == "scheduled" || it.state == "pinging" }
        val chosen = active.maxWithOrNull(
            compareBy<KeepaliveRecord> { it.contextTokens }.thenBy { it.lastMainAt },
        ) ?: records.maxByOrNull { maxOf(it.lastPingAt, it.lastMainAt) }
            ?: return CacheKeepaliveStatus()
        val status = chosen.status()
        return if (active.size > 1) {
            status.copy(detail = listOf(status.detail, "${active.size} chats covered")
                .filter { it.isNotBlank() }.joinToString(" · "))
        } else status
    }

    private fun loadStatus(): CacheKeepaliveStatus = aggregateStatus(loadRecords().values)

    private fun loadGlobalSpend(): List<Pair<Long, Double>> =
        synchronized(recordsLock) {
        // V2 ledger (4.1-171): forward protection spend only. The V1
        // ledger charged sunk cold repopulations against the global
        // cap and starved cheap hit pings; it is abandoned, not read.
        // Seed once from current records' forward spend (total minus
        // budget baseline) so protection spend already made still
        // counts, while sunk repopulation cost does not.
        val raw = prefs.getString("globalSpendJsonV2", null)
        if (raw == null) {
            val seeded = loadRecords().values
                .map {
                    maxOf(it.startedAt, it.lastPingAt) to
                        CacheKeepalivePolicy.forwardSpentUsd(
                            it.totalCostUsd, it.budgetBaselineUsd)
                }
                .filter { it.second > 0.0 }
            saveGlobalSpend(seeded)
            return@synchronized seeded
        }
        return runCatching {
            val array = org.json.JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val pair = array.optJSONArray(i) ?: return@mapNotNull null
                pair.optLong(0) to pair.optDouble(1)
            }
        }.getOrDefault(emptyList())
        }

    private fun saveGlobalSpend(entries: List<Pair<Long, Double>>) =
        synchronized(recordsLock) {
        val array = org.json.JSONArray()
        entries.forEach { (at, cost) ->
            array.put(org.json.JSONArray().put(at).put(cost))
        }
        prefs.edit().putString("globalSpendJsonV2", array.toString()).apply()
        Unit
        }

    private fun recordGlobalSpend(costUsd: Double) =
        synchronized(recordsLock) {
            if (costUsd > 0.0) {
                saveGlobalSpend(
                    appendKeepaliveSpend(loadGlobalSpend(), System.currentTimeMillis(), costUsd))
            }
        }

    /**
     * Retention-survival evidence across idle periods and chats:
     * eviction behavior is a property of the Meta backend and
     * retention hint, not of one chat's prefix, so one chat's
     * proven gap or learned ceiling prices every chat's spacing.
     * Numbers only, persisted beside the global spend ledger.
     */
    private fun loadEvidence(): CacheKeepalivePolicy.Evidence =
        synchronized(recordsLock) {
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = prefs.getInt("evidenceProvenMin", 0).coerceAtLeast(0),
                evictionCeilingMinutes = prefs.getInt("evidenceCeilingMin", 0).coerceAtLeast(0),
                fullHitProbes = prefs.getInt("evidenceFullHits", 0).coerceAtLeast(0),
                evictions = prefs.getInt("evidenceEvictions", 0).coerceAtLeast(0),
                updatedAt = prefs.getLong("evidenceUpdatedAt", 0L),
                ceilingEvictions = prefs.getInt("evidenceCeilingEvictions", 0)
                    .coerceAtLeast(0),
                ceilingUpdatedAt = prefs.getLong("evidenceCeilingUpdatedAt", 0L),
            )
        }

    private fun recordEvidence(idleGapMinutes: Int, hitPercent: Double):
        CacheKeepalivePolicy.Evidence = synchronized(recordsLock) {
        val updated = CacheKeepalivePolicy.recordEvidence(
            loadEvidence(), idleGapMinutes, hitPercent, System.currentTimeMillis())
        prefs.edit()
            .putInt("evidenceProvenMin", updated.provenSurvivalMinutes)
            .putInt("evidenceCeilingMin", updated.evictionCeilingMinutes)
            .putInt("evidenceFullHits", updated.fullHitProbes)
            .putInt("evidenceEvictions", updated.evictions)
            .putLong("evidenceUpdatedAt", updated.updatedAt)
            .putInt("evidenceCeilingEvictions", updated.ceilingEvictions)
            .putLong("evidenceCeilingUpdatedAt", updated.ceilingUpdatedAt)
            .apply()
        updated
    }

    private fun updateRecord(record: KeepaliveRecord, onlyIfGeneration: Boolean = false): Boolean =
        synchronized(recordsLock) {
            val records = loadRecords()
            val existing = records[record.sessionId]
            if (onlyIfGeneration && existing?.generation != record.generation) {
                return@synchronized false
            }
            // A cancel/delete that landed while a ping was in flight
            // must not be overwritten back to scheduled/pinging by
            // that ping's bookkeeping.
            if (onlyIfGeneration && existing?.state == "stopped" &&
                record.state != "stopped") {
                return@synchronized false
            }
            records[record.sessionId] = record
            saveRecords(records)
            true
        }

    private fun workName(sessionId: String): String =
        WORK_NAME + "-" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(sessionId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    private fun appVersionChanged(record: KeepaliveRecord): Boolean {
        val current = CachePrefixLogger.currentAppVersionCode()
        // appVersionCode 0 is a legacy record scheduled by a build
        // predating the stamp: this build is newer by construction,
        // so it counts as changed and re-arms once (the re-arm
        // stamps the current version). Requiring > 0 left legacy
        // registrations stranded across the update forever.
        return current > 0 && record.appVersionCode != current
    }

    /**
     * One telemetry row per stop, not only per successful ping: a
     * gate stop, a failed ping, or a cap stop used to leave its
     * reason only in the record detail, overwritten by the next
     * idle period and invisible if the user never returned. Numbers
     * and the bounded stop token only — no session id or free text.
     */
    private fun cancelWork(sessionId: String) {
        synchronized(enqueuedSignatures) {
            enqueuedSignatures.remove(sessionId)
            enqueuedSignatures.remove(sessionId + "-promote")
        }
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(workName(sessionId))
        wm.cancelUniqueWork(workName(sessionId) + "-metered")
        wm.cancelUniqueWork(workName(sessionId) + "-promote")
    }

    private fun logStopTelemetry(record: KeepaliveRecord, reason: String, now: Long) {
        val lastTouch = maxOf(record.lastMainAt, record.lastPingAt)
        runCatching {
            android.util.Log.i(
                "HarnessCache",
                "keepalive class=keepalive pings=${record.pingsSent} " +
                    keepaliveTelemetryRow(
                        event = "stop",
                        idleSinceLastTouchMin = if (lastTouch > 0) {
                            ((now - lastTouch).coerceAtLeast(0L) / 60_000L).toInt()
                        } else 0,
                        prefixTokens = if (record.lastInputTokens > 0) {
                            record.lastInputTokens
                        } else record.contextTokens,
                        cachedTokens = record.lastCachedTokens,
                        outputTokens = 0,
                        intervalMin = record.currentIntervalMinutes,
                        appVersionChanged = appVersionChanged(record),
                        noRetention = record.noRetention,
                        hitPercent = record.status().lastHitPercent
                            .takeIf { record.lastInputTokens > 0 },
                        costUsd = record.lastCostUsd
                            .takeIf { record.pingsSent > 0 },
                        phase = keepalivePhase(record, now),
                        scheduledGapMin = record.lastScheduledGapMin.takeIf { it >= 0 },
                        actualGapMin = record.lastActualGapMin.takeIf { it >= 0 },
                        repopulated = record.lastPingRepopulated,
                        repopulations = record.repopulations,
                        forwardSpentUsd = CacheKeepalivePolicy.forwardSpentUsd(
                            record.totalCostUsd, record.budgetBaselineUsd),
                        capFraction = record.capFraction.takeIf { it > 0.0 },
                        stopReason = reason,
                    ),
            )
        }
    }

    fun cancel(reason: String = "cancelled", sessionId: String? = null) =
        synchronized(recordsLock) {
        val records = loadRecords()
        val now = System.currentTimeMillis()
        if (sessionId == null) {
            // Work and registration stop for every chat; stored
            // bytes purge only for deleted/truncated/policy
            // reasons (see keepaliveStopKeepsStoredPrefix). A
            // settings toggle off/on used to deleteAll here, so
            // the transient re-arm on re-enable was
            // reconstruction-only and the prefix went cold.
            if (!keepaliveStopKeepsStoredPrefix(reason)) {
                prefixStore.deleteAll()
            }
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            records.keys.forEach { cancelWork(it) }
            val updated = records.mapValues { (_, record) ->
                if (record.state == "scheduled" || record.state == "pinging" || record.state == "queued") {
                    logStopTelemetry(record, reason, now)
                    record.copy(
                        state = "stopped", nextPingAt = 0L, detail = reason,
                        pingStartedAt = 0L,
                        priorDetail = keepalivePriorDetail(record, reason, now),
                        stoppedAt = now,
                    )
                } else record
            }
            saveRecords(updated)
        } else {
            // A new user turn cancels the ping, not the bytes:
            // if this turn fails before re-arming, the stored
            // head is still this chat's head and re-verifies
            // before any later ping. Deletion/truncation purge.
            if (!keepaliveStopKeepsStoredPrefix(reason)) {
                prefixStore.delete(sessionId)
            }
            cancelWork(sessionId)
            records[sessionId]?.let { record ->
                // Always refresh the stop reason: a stale pre-update
                // duplicate-item failure must not outlive a newer main turn.
                // The reason the idle period before it did not ping
                // (gate stop, overdue schedule) is preserved beside it
                // instead of being overwritten by the new turn.
                if (record.state == "scheduled" || record.state == "pinging" ||
                    record.state == "queued") {
                    logStopTelemetry(record, reason, now)
                }
                records[sessionId] = keepaliveAfterCancel(record, reason, now)
                saveRecords(records)
            }
            promoteQueued()
        }
        }

    /**
     * Runs a manual compaction with no keepalive double-send race.
     * The session is marked first, so a ping worker that starts
     * after this point returns without sending; the scheduled ping
     * is then cancelled, and pingMutex is taken once to wait out a
     * ping that was already in flight before the mark. Only then
     * does [block] run, so the summary request and a ping of the
     * same pre-fold prefix can never be on the wire together. The
     * record stays stopped after the fold (the stored prefix is
     * pre-fold bytes); the next main turn re-arms from its own
     * capture. Re-entrant for the same session: a nested call runs
     * its block under the outer coordination.
     */
    suspend fun <T> withManualCompaction(sessionId: String, block: suspend () -> T): T {
        val outermost = manualCompactionGuard.enter(sessionId)
        if (!outermost) return block()
        try {
            cancel("manual compaction", sessionId)
            // Wait out an in-flight ping. A worker that acquires
            // the mutex after the mark sees the guard in
            // pingInternal and returns without sending, so this
            // wait is bounded by one ping, never a queue of them.
            pingMutex.withLock { }
            return block()
        } finally {
            manualCompactionGuard.exit(sessionId)
        }
    }

    /** True while [sessionId] is inside [withManualCompaction]. */
    internal fun manualCompactionActive(sessionId: String): Boolean =
        manualCompactionGuard.active(sessionId)

    /** Bounded identity-detail fields for one chat, no session id or prompt content. */
    fun diagnosticDetail(sessionId: String): String {
        val records = loadRecords()
        val record = records[sessionId]
        val active = records.values.count { it.state == "scheduled" || it.state == "pinging" }
        if (record == null) return "keepaliveState=none;keepaliveChats=$active;" +
            "keepaliveCoveredNow=0;keepaliveQueued=0;" +
            "keepaliveQueuedChats=${records.values.count { it.state == "queued" }};" +
            "keepaliveArm=${keepaliveArmDiagnostic(null)}"
        val now = System.currentTimeMillis()
        fun ageMin(at: Long): Int = if (at > 0) ((now - at).coerceAtLeast(0L) / 60_000L).toInt() else -1
        fun camel(text: String): String = keepaliveStopToken(text)
        val stop = if (record.state == "scheduled" || record.state == "pinging") "none"
        else camel(record.detail)
        return (listOf(
            "keepaliveState=${record.state}",
            "keepalivePings=${record.pingsSent}",
            "keepaliveLastAgeMin=${ageMin(record.lastPingAt)}",
            "keepaliveLastHit=${"%.1f".format(java.util.Locale.US, record.status().lastHitPercent)}",
            "keepaliveLastCost=${"%.4f".format(java.util.Locale.US, record.lastCostUsd)}",
            "keepaliveLastInputTokens=${record.lastInputTokens}",
            "keepaliveLastCachedTokens=${record.lastCachedTokens}",
            "keepaliveLastDeduped=${record.lastDedupedCount}",
            "keepaliveLastPingAppVersion=${record.lastPingAppVersionCode}",
            "keepaliveLastPrefixChars=${record.lastPrefixChars}",
            "keepaliveLastPrefixHash=${record.lastPrefixHash.take(16)}",
            "keepalivePrefixExact=${if (keepalivePrefixExact(record)) 1 else 0}",
            "keepaliveFirstDiffOffset=${record.lastFirstDiffOffset}",
            "keepaliveMismatchBucket=${record.lastMismatchBucket.ifEmpty { "none" }}",
            "keepalivePendingSchemaCount=${record.lastPendingSchemaCount}",
            "keepaliveToolsHash=${record.lastToolsHash.take(16)}",
            "keepaliveLastPingStartedAt=${record.lastPingStartedAt}",
            "keepaliveLastPingFinishedAt=${record.lastPingFinishedAt}",
            "keepaliveProviderRequestId=${record.lastProviderRequestId.ifEmpty { "unavailable" }}",
            "keepaliveNextMin=${if (record.nextPingAt > now) ((record.nextPingAt - now + 59_999L) / 60_000L).toInt() else if (record.nextPingAt > 0) ((record.nextPingAt - now) / 60_000L).toInt() else -1}",
            // A ping past its time in any live state means background
            // work has not run or not finished (Doze, force-stop, no
            // network, dead worker): name the delay instead of
            // reading as scheduled-and-silent. Negative nextMin with
            // pings 0 is that overdue signature.
            "keepaliveOverdueMin=${if ((record.state == "scheduled" ||
                record.state == "queued" || record.state == "pinging") &&
                record.nextPingAt in 1 until now) ((now - record.nextPingAt) / 60_000L).toInt() else 0}",
            "keepaliveLastMainAgeMin=${ageMin(record.lastMainAt)}",
            "keepaliveStop=$stop",
            // Why the idle period before this stop did not ping,
            // preserved across the overwriting stop reason.
            "keepalivePriorStop=${camel(record.priorDetail)}",
            // Exact cap that ended the idle period, structured so it
            // cannot collapse into a generic duration-or-cost label.
            // The cap stop is usually the prior detail by the time a
            // returning main request reads identity (the new turn's
            // own stop overwrote detail), so check both.
            "keepaliveStopCap=${keepaliveStopCap(record.detail)
                .takeIf { it != "none" } ?: keepaliveStopCap(record.priorDetail)}",
            "keepaliveStoppedAgeMin=${ageMin(record.stoppedAt)}",
            "keepaliveIntervalMin=${record.currentIntervalMinutes}",
            "keepaliveFullHitStreak=${record.consecutiveFullHits}",
            "keepalivePhase=${keepalivePhase(record, now)}",
            "keepaliveScheduledGapMin=${record.lastScheduledGapMin}",
            "keepaliveActualGapMin=${record.lastActualGapMin}",
            "keepaliveRepopulated=${if (record.lastPingRepopulated) 1 else 0}",
            "keepaliveRepopulations=${record.repopulations}",
            "keepaliveForwardSpentUsd=${"%.6f".format(java.util.Locale.US, CacheKeepalivePolicy.forwardSpentUsd(record.totalCostUsd, record.budgetBaselineUsd))}",
            "keepaliveGlobalSpentUsd=${"%.6f".format(java.util.Locale.US, keepaliveGlobalSpendUsd(loadGlobalSpend(), now))}",
            "keepaliveGlobalCapUsd=${"%.6f".format(java.util.Locale.US, CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)}",
            "keepaliveGlobalRetryMin=${if (record.nextPingAt > now && ("global keepalive cost cap" in record.detail || "global keepalive cost cap" in record.priorDetail)) ((record.nextPingAt - now + 59_999L) / 60_000L).toInt() else -1}",
            "keepaliveCapFraction=${"%.3f".format(java.util.Locale.US, record.capFraction.coerceAtLeast(0.0))}",
            // Current scheduled/pinging chats, not ping history. After a
            // stop for a new user turn this is 0 while pings/last hit
            // above still describe the finished idle period.
            "keepaliveChats=$active",
            // This chat only (live, or armed when this turn cancelled
            // it); keepaliveChats above is the global armed count.
            "keepaliveCoveredNow=${if (record.state != "queued" && keepaliveCoveredForTurn(record)) 1 else 0}",
            "keepaliveQueued=${if (record.state == "queued") 1 else 0}",
            "keepaliveQueuedAgeMin=${if (record.state == "queued") ageMin(record.queuedSince) else 0}",
            "keepaliveQueuedChats=${records.values.count { it.state == "queued" }}",
            // Not-eligible gate vs transient-not-rearmed
            // registration bug vs no record at all.
            "keepaliveArm=${keepaliveArmDiagnostic(record)}",
            "keepalivePingRoutingKeyHash=${record.lastPingRoutingKeyHash}",
            "keepalivePingParamsHash=${record.lastPingParamsHash}",
            "keepalivePingParamsNormalizedHash=${record.lastPingParamsNormalizedHash}",
            "keepalivePingEndpointHash=${record.lastPingEndpointHash}",
            "keepaliveGapRule=${record.lastGapRule.ifEmpty { "unknown" }}",
            "keepalivePhaseAtSend=${record.lastPhaseAtSend.ifEmpty { "unknown" }}",
            "keepaliveIntervalBeforePingMin=${record.lastIntervalBeforePingMin}",
            "keepaliveConfiguredIntervalMin=${record.lastConfiguredIntervalMin}",
        ) + keepaliveStopErrorFields(record.detail, record.priorDetail))
            .joinToString(";")
    }

    /**
     * Re-arms durable work on process start/foreground. WorkManager survives
     * process death and app update, but Doze can delay it and force-stop
     * cancels background work until the user launches the app again. The
     * next ping stays anchored to last main/ping activity; an overdue
     * eligible ping runs immediately on foreground within existing caps.
     */
    fun recoverOnForeground(force: Boolean = false) {
        synchronized(recordsLock) {
        val now = System.currentTimeMillis()
        // Every activity resume lands here; one pass a minute
        // is plenty against a 25m+ ping interval and stops
        // resume churn REPLACE-cancelling overdue workers. A
        // user re-enabling keepalive/retention in settings forces
        // a pass: no activity resume follows an in-app toggle, and
        // the throttle would otherwise delay the re-arm.
        if (!force &&
            !keepaliveForegroundRecoverDue(lastForegroundRecoverAt, now)) {
            return
        }
        lastForegroundRecoverAt = now
        val records = loadRecords()
        var changed = false
        val recovered = records.mapValues { (_, record) ->
            when {
                // App updated while armed: re-arm immediately.
                // The stored exact prefix replays under the new
                // build (whose routing-key derivation may differ,
                // routing the return main request cold), so one
                // ping now re-warms the new backend instead of
                // waiting out the old interval. Stamping the
                // current version makes this fire once per
                // upgrade, not on every foreground. Worker gates
                // and caps still apply; the retention-evidence
                // ledger in prefs is untouched and survives.
                (record.state == "scheduled" || record.state == "queued") &&
                    appVersionChanged(record) -> {
                    changed = true
                    val recentHashMatch =
                        keepaliveRecentFullPrefixMatch(record, now)
                    record.copy(
                        state = "scheduled",
                        nextPingAt = if (recentHashMatch) {
                            record.lastPingAt + 15 * 60_000L
                        } else now,
                        detail = if (recentHashMatch) {
                            "rearm deferred (recent hash match)"
                        } else {
                            "rearmed immediately after app update"
                        },
                        consecutivePingFailures = 0,
                        appVersionCode = CachePrefixLogger.currentAppVersionCode(),
                    )
                }
                // Stopped under the old build for a reason the
                // update may have fixed (exact-prefix acceptance,
                // key/provider resolution, model price,
                // eligibility): one re-arm under the new build.
                // The version stamp makes it once per upgrade;
                // the ping re-verifies before billing, and the
                // stored bytes survived the stop.
                keepaliveShouldRearmAfterUpdate(
                    record, appVersionChanged(record), now) -> {
                    changed = true
                    val legacyEviction = keepaliveLegacyEvictionStop(record)
                    record.copy(
                        state = "scheduled",
                        nextPingAt = now,
                        pingStartedAt = 0L,
                        detail = "rearmed after app update: " +
                            record.detail.take(80),
                        consecutivePingFailures = 0,
                        appVersionCode = CachePrefixLogger.currentAppVersionCode(),
                        repopulations = if (legacyEviction) 1 else record.repopulations,
                        budgetBaselineUsd = if (legacyEviction) {
                            record.totalCostUsd
                        } else record.budgetBaselineUsd,
                        protectionEndsAt = if (legacyEviction) {
                            maxOf(record.lastPingAt, record.stoppedAt) +
                                CacheKeepalivePolicy.PROTECTION_WINDOW_MS
                        } else record.protectionEndsAt,
                        protectionPingsRemaining = if (legacyEviction) {
                            CacheKeepalivePolicy.PROTECT_MAX_PINGS
                        } else record.protectionPingsRemaining,
                        currentIntervalMinutes = if (legacyEviction) {
                            CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES
                        } else record.currentIntervalMinutes,
                    )
                }
                keepalivePingingStale(record, now) -> {
                    changed = true
                    record.copy(
                        state = "scheduled", nextPingAt = now,
                        pingStartedAt = 0L,
                        detail = "recovered after process stop")
                }
                record.state == "scheduled" && record.nextPingAt in 1 until now &&
                    record.detail !=
                    "recovered on foreground; overdue ping due now" -> {
                    // Overdue eligible ping fires immediately on
                    // foreground, before the next user turn, within
                    // worker gates/caps. On device: idle 243m,
                    // overdue 218m, 0 pings, then Request 1 cold.
                    // Once only: rewriting nextPingAt=now on every
                    // pass changed the enqueue signature and
                    // REPLACE-cancelled the pending due worker on
                    // each resume. Leaving the record unchanged
                    // lets the signature dedupe keep the one due
                    // CONNECTED work; a failed enqueue is retried
                    // by promoteQueued because its signature is
                    // only recorded after a successful enqueue.
                    changed = true
                    record.copy(
                        nextPingAt = now,
                        detail = "recovered on foreground; overdue ping due now")
                }
                record.state == "stopped" && isRecoverableStaleStop(record.detail) &&
                    record.exactOptions && !record.systemHash.isNullOrBlank() -> {
                    // Pre-dedupe builds stopped forever on duplicate-item
                    // 400. Rearm from the last warm activity; the ping
                    // dedupes and verifies the exact prefix before sending.
                    // exactOptions=false falls through unchanged: its
                    // detail is still a transient ping-failed stop, so
                    // the sweep below re-arms it under settings/caps
                    // and stored-prefix replay (which exactOptions
                    // does not gate) gets its chance. Overwriting the
                    // detail here used to erase that eligibility.
                    changed = true
                    record.copy(
                        state = "scheduled",
                        nextPingAt = keepaliveRearmNextPingAt(record, now),
                        pingStartedAt = 0L,
                        detail = "rearmed after duplicate-item fix",
                    )
                }
                else -> record
            }
        }
        if (changed) saveRecords(recovered)
        promoteQueued()
        purgeOrphanedRecords()
        // Uncovered chats whose stop was transient (global cap,
        // toggle off then on, worker/network failure, arming
        // exception) re-arm here instead of waiting for a main
        // turn that may be hours away — by then the prefix is
        // cold and coverage was pointless. Settings are a Flow,
        // so this leg is async; the ping itself re-checks every
        // gate and verifies the exact prefix before billing.
        if (recovered.values.any {
                it.state == "stopped" && keepaliveTransientStop(it.detail)
            } && transientSweepInFlight.compareAndSet(false, true)) {
            sweepScope.launch {
            try {
            val settings = runCatching {
                container.settings.settings.first()
            }.getOrNull()
            if (settings == null || !settings.cacheKeepaliveEnabled ||
                !settings.metaCacheRetention24h) return@launch
            synchronized(recordsLock) {
                val rearmedAt = System.currentTimeMillis()
                val current = loadRecords()
                var anyRearmed = false
                for ((sessionId, record) in current.toMap()) {
                    if (!keepaliveShouldRearmTransient(
                            record, rearmedAt,
                            enabled = true, retentionOn = true,
                            maxPings = settings.cacheKeepaliveMaxPings,
                            evidence = loadEvidence())) {
                        continue
                    }
                    current[sessionId] = record.copy(
                        state = "scheduled",
                        // Arm-on-update: a transiently stopped chat
                        // (prior ping HTTP 400) re-arms due now
                        // under the new build, not after the old
                        // interval; stamping the version makes it
                        // once per upgrade.
                        nextPingAt = keepaliveTransientRearmNextPingAt(
                            record, rearmedAt, appVersionChanged(record)),
                        pingStartedAt = 0L,
                        detail = "rearmed after transient stop: " +
                            record.detail.take(80),
                        coveredBeforeTurn = false,
                        appVersionCode =
                            CachePrefixLogger.currentAppVersionCode(),
                        // A foreground re-arm earns a fresh bounded
                        // failure-retry series.
                        consecutivePingFailures = 0,
                    )
                    anyRearmed = true
                }
                if (anyRearmed) {
                    saveRecords(current)
                    promoteQueued()
                }
            }
            } finally {
                transientSweepInFlight.set(false)
            }
            }
        }
        }
    }

    /**
     * Defense in depth for records orphaned by older builds (or a
     * crash between chat deletion and its keepalive cancel): a record
     * whose session no longer exists is cancelled and its stored
     * exact prefix purged, instead of promoteQueued/recovery keeping
     * its job armed until a ping happens to fire. Runs off-lock; the
     * ping-time existence guard remains the backstop.
     */
    private fun purgeOrphanedRecords() {
        val ids = loadRecords().keys.toList()
        if (ids.isEmpty()) return
        sweepScope.launch {
            ids.forEach { sessionId ->
                // Only a successful lookup returning null proves the
                // chat is gone; a DB error must not cancel a live
                // chat's coverage.
                val lookup = runCatching { container.sessions.session(sessionId) }
                if (lookup.isSuccess && lookup.getOrNull() == null) {
                    cancel("session deleted", sessionId)
                }
            }
        }
    }

    private fun selectedSessions(records: Map<String, KeepaliveRecord>): List<String> =
        selectKeepaliveSessions(
            records.values
                .filter { it.state == "scheduled" || it.state == "pinging" || it.state == "queued" }
                .map { keepaliveCandidate(it) },
        )

    private fun promoteQueued() = synchronized(recordsLock) {
        // Always reload under the lock: a caller-passed map is a
        // stale snapshot that could overwrite a concurrent cancel.
        val records = loadRecords()
        val selected = selectedSessions(records).toSet()
        var changed = false
        for ((sessionId, record) in records.toMap()) {
            val next = when {
                record.state == "queued" && sessionId in selected ->
                    record.copy(state = "scheduled", queuedSince = 0L, detail = "waiting for idle interval")
                record.state == "scheduled" && sessionId !in selected ->
                    record.copy(
                        state = "queued",
                        queuedSince = record.queuedSince.takeIf { it > 0 }
                            ?: System.currentTimeMillis(),
                        detail = "queued behind ${CacheKeepalivePolicy.MAX_COVERED_CHATS} covered chats (most recent, overdue queued, then largest)",
                    )
                else -> record
            }
            if (next != record) {
                records[sessionId] = next
                changed = true
                if (next.state == "queued") {
                    cancelWork(sessionId)
                }
            }
        }
        if (changed) saveRecords(records)
        records.values
            .filter { it.state == "scheduled" && it.sessionId in selected }
            .forEach { record ->
                WorkManager.getInstance(context)
                    .cancelUniqueWork(workName(record.sessionId) + "-promote")
                val delay = (record.nextPingAt - System.currentTimeMillis()).coerceAtLeast(0L)
                enqueue(record, delay)
            }
        // Queued chats get their own due-time promotion work.
        // Without it, promotion only ran on arm/foreground/ping
        // completion, so a queued chat could sit overdue with
        // 0 pings while covered workers were network-blocked.
        // The promotion worker re-runs selection at due time and
        // pings only if this chat now wins a covered slot.
        records.values
            .filter { it.state == "queued" }
            .forEach { record -> enqueuePromotion(record) }
        }

    /**
     * Records why this chat will not ping, preserving any prior ping
     * history, so the settings status and the next request's identity
     * proof name the gate. Previously an ineligible chat with no prior
     * record left no trace at all: 0 pings and no reason anywhere.
     */
    private fun recordGateStop(
        sessionId: String,
        reason: String,
        config: ProviderConfig,
        inputTokens: Int,
    ) = synchronized(recordsLock) {
        cancelWork(sessionId)
        // Gate failure never purges the stored prefix (only
        // deletion/truncation/policy do): a gate verdict from
        // this build, a missing captured request after process
        // death, or a temporarily unresolvable key must not
        // destroy bytes a later re-arm can re-verify and replay.
        if (!keepaliveStopKeepsStoredPrefix(reason)) {
            prefixStore.delete(sessionId)
        }
        val records = loadRecords()
        val now = System.currentTimeMillis()
        val prior = records[sessionId]
        // A prior registration with recorded hashes keeps its
        // routing identity, anchors, and coverage flag: stamping
        // the gate config's model/provider/baseUrl/protocol over
        // the old hashes made the stored bytes fail the routing
        // check forever, even after switching back, and clearing
        // coveredBeforeTurn erased the coverage proof. Only a
        // chat with no prior prefix identity adopts the gate
        // config, so its silence is still named.
        val priorHasPrefix = !prior?.systemHash.isNullOrBlank()
        val updated = (prior ?: KeepaliveRecord(sessionId = sessionId)).copy(
            state = "stopped",
            model = if (priorHasPrefix) prior?.model else config.model,
            providerId = if (priorHasPrefix) prior?.providerId else config.id,
            baseUrl = if (priorHasPrefix) prior?.baseUrl else config.baseUrl,
            protocol = if (priorHasPrefix) prior?.protocol else config.type.name,
            lastMainAt = if (priorHasPrefix) prior!!.lastMainAt else now,
            contextTokens = if (priorHasPrefix && prior!!.contextTokens > 0) {
                prior.contextTokens
            } else inputTokens,
            nextPingAt = 0L,
            pingStartedAt = 0L,
            detail = reason,
            priorDetail = prior?.let { keepalivePriorDetail(it, reason, now) }
                ?: "",
            stoppedAt = if (prior?.state == "stopped" && prior.stoppedAt > 0) {
                prior.stoppedAt
            } else now,
            appVersionCode = CachePrefixLogger.currentAppVersionCode()
                .takeIf { it > 0 } ?: prior?.appVersionCode ?: 0,
            coveredBeforeTurn = prior?.coveredBeforeTurn ?: false,
        )
        records[sessionId] = updated
        saveRecords(records)
        logStopTelemetry(prior ?: updated, reason, now)
        promoteQueued()
        }

    /**
     * Worker exception before any stop was recorded: name it, never
     * stay silent. A worker that threw before ping recorded a stop
     * used to vanish: record stayed scheduled, nextPingAt in the
     * past, pings 0, nothing re-enqueued until foreground. Record
     * the failure as the stop reason instead, generation-guarded so
     * a stale worker cannot stop a newer schedule. A bounded
     * backoff retry is scheduled (fresh ping, gates and caps
     * re-checked); only an exhausted retry budget stops.
     */
    fun noteWorkerFailure(sessionId: String?, generation: String, failure: String): Unit =
        synchronized(recordsLock) {
        val records = loadRecords()
        val record = (if (sessionId != null) records[sessionId]
            else records.values.firstOrNull { it.generation == generation }) ?: return
        if (record.generation != generation) return
        if (record.state != "scheduled" && record.state != "pinging") return
        val now = System.currentTimeMillis()
        val reason = "keepalive worker failed before pinging: $failure"
        // Same bounded backoff retry as a ping failure: stopping
        // until the next foreground left an idle phone uncovered
        // for the whole idle period. The retry is a fresh
        // scheduled ping that re-checks every gate and cap, not a
        // WorkManager retry of possibly-billed work.
        val retry = keepaliveShouldScheduleFailureRetry(
            reason, record.consecutivePingFailures)
        records[record.sessionId] = record.copy(
            state = if (retry) "scheduled" else "stopped",
            nextPingAt = if (retry) {
                now + keepaliveFailureBackoffMs(record.consecutivePingFailures)
            } else 0L,
            pingStartedAt = 0L,
            detail = if (retry) {
                reason + "; backoff retry scheduled"
            } else reason,
            stoppedAt = now,
            consecutivePingFailures = record.consecutivePingFailures + 1,
        )
        saveRecords(records)
        if (!retry) logStopTelemetry(record, reason, now)
        promoteQueued()
        }

    /**
     * Arming must never fail silently. RunManager calls this
     * synchronously in its NonCancellable finally and swallows
     * exceptions there, so a throw anywhere below (settings read,
     * session lookup, prefix store, WorkManager enqueue) used to
     * leave the just-used chat with no record at all — the exact
     * keepaliveState=none shape the r6 arming fix chased, through
     * a different door. Record the failure as a transient stop:
     * diagnostics name it, and foreground recovery re-arms it
     * when the exact prefix identity survived.
     */
    suspend fun scheduleAfterMainTurn(sessionId: String, config: ProviderConfig, inputTokens: Int) {
        // A main turn cannot legitimately finish inside a manual
        // compaction of the same chat; if one somehow does, arming
        // here would resurrect the pre-fold record mid-fold.
        if (manualCompactionActive(sessionId)) return
        try {
            scheduleAfterMainTurnInternal(sessionId, config, inputTokens)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A throw after the scheduled record landed (enqueue /
            // promotion) keeps the registration: overwriting it
            // with a stopped gate record un-armed an eligible chat
            // whose only fault was a WorkManager hiccup, and
            // foreground recovery now re-enqueues the kept record.
            if (keepaliveArmingFailureKeepsRecord(loadRecords()[sessionId])) {
                runCatching { promoteQueued() }
                return
            }
            runCatching {
                recordGateStop(
                    sessionId,
                    "arming failed: " + e.javaClass.simpleName + ": " +
                        ResponsesInputDedupe.sanitizeError(
                            e.message ?: "unknown"),
                    config, inputTokens)
            }
        }
    }

    private suspend fun scheduleAfterMainTurnInternal(sessionId: String, config: ProviderConfig, inputTokens: Int) {
        val settings = container.settings.settings.first()
        // Record the successful main request identity now, while the exact
        // captured request is in memory: provider, model, protocol, the key
        // identity (stable key id and enabled slot, never the key value),
        // and the captured generation params the ping must replay. Without
        // the captured request there is nothing exact to ping, and without
        // a named key the ping could land on a different key than the one
        // that warmed the prefix, so neither case schedules.
        val side = container.runManager.sideContext(sessionId)
        val keyIdentity = side?.takeIf {
            it.config.id == config.id && it.config.model == config.model &&
                it.config.baseUrl == config.baseUrl && it.config.type == config.type
        }?.let { captured ->
            val pool = container.providers.apiKeys(config.id)
            // The key that actually served the main request wins over the
            // starting key, which failover may have rejected.
            keepaliveKeyIdentityById(pool, captured.successfulKeyId)
                ?: keepaliveKeyIdentity(pool, captured.apiKey)
        }
        if (!settings.cacheKeepaliveEnabled || !settings.metaCacheRetention24h) {
            val reason = if (!settings.cacheKeepaliveEnabled) {
                "disabled in settings"
            } else {
                "24h retention is off"
            }
            // Stop every covered chat, then record this chat's gate by
            // name so the silence is explainable afterwards.
            cancel(reason)
            recordGateStop(sessionId, reason, config, inputTokens)
            return
        }
        val gate = when {
            side == null ->
                "not eligible: no captured main request to replay exactly"
            side.config.id != config.id || side.config.model != config.model ||
                side.config.baseUrl != config.baseUrl || side.config.type != config.type ->
                "not eligible: captured request provider or model no longer matches"
            keyIdentity == null ->
                "not eligible: no recorded key identity for the serving key"
            else -> CacheKeepalivePolicy.ineligibilityReason(
                config, inputTokens, side.options.maxOutputTokens)
        }
        if (gate != null || side == null || keyIdentity == null) {
            recordGateStop(
                sessionId, gate ?: "not eligible", config, inputTokens)
            return
        }
        side ?: return
        keyIdentity ?: return
        val now = System.currentTimeMillis()
        val generation = UUID.randomUUID().toString()
        // Hash-only prefix identity plus the generation options a
        // post-restart worker needs to reconstruct and verify the exact
        // prefix. Custom reasoning maps are not persisted; a capture
        // carrying them records exactOptions=false and the worker stops
        // after process death instead of approximating the request.
        val chat = com.androidharness.app.data.ConversationConfig
            .decode(container.sessions.session(sessionId)?.conversationJson).isChat
        val prefixRecord = keepalivePrefixRecord(side, chat)
        val capturedUserIds = side.messages
            .filter { it.role == Role.USER }.mapNotNull { it.id }
        // Bounded persisted record: a huge history keeps in-memory
        // keepalive, but post-restart reconstruction is marked
        // unavailable instead of writing an unbounded hash list.
        val reconstructable = prefixRecord.messageHashes.size <= 2_000 &&
            capturedUserIds.size <= 2_000 &&
            side.options.customReasoning.isEmpty() &&
            side.options.customThinkingLevels.isEmpty()
        // First ping waits the proven retention gap when fresh
        // evidence covers it; a captured strip level that removes
        // the retention field voids that proof for this prefix.
        val armNoRetention = !PromptCachePolicy.retentionSent(
            config, cacheKeepaliveOptions(side.options,
                registryStrip = PromptCachePolicy.effectiveCacheStrip(
                    config, side.options)))
        val armEvidence = loadEvidence()
        val armBudgetFraction = CacheKeepalivePolicy.budgetFraction(
            0, CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES, 0,
            armEvidence, now, armNoRetention)
        val interval = CacheKeepalivePolicy.nextIntervalMinutes(
            settings.cacheKeepaliveIntervalMinutes, 0, 0,
            armEvidence, now, noRetention = armNoRetention,
            prefixTokens = inputTokens,
            budgetFraction = armBudgetFraction)
        val record = KeepaliveRecord(
            sessionId = sessionId,
            generation = generation,
            state = "scheduled",
            model = config.model,
            providerId = config.id,
            baseUrl = config.baseUrl,
            protocol = config.type.name,
            keyId = keyIdentity.keyId,
            keySlot = keyIdentity.slot,
            keyHash = container.providers.apiKeys(config.id).keys
                .firstOrNull { it.id == keyIdentity.keyId }?.value?.let(::keepaliveKeyHash),
            maxOutputTokens = side.options.maxOutputTokens,
            thinking = side.options.thinking.name,
            metaReasoningSummary = side.options.metaReasoningSummary.name,
            cacheClass = side.options.cacheClass,
            cacheRoutingClass = side.options.cacheRoutingClass ?: side.options.cacheClass,
            hasTemperature = side.options.temperature != null,
            temperature = side.options.temperature?.toFloat() ?: 0f,
            forceThinkingOff = side.options.forceThinkingOff,
            cacheStrip = side.options.cacheStrip,
            noRetention = armNoRetention,
            exactOptions = reconstructable,
            chat = prefixRecord.chat,
            systemHash = prefixRecord.systemHash,
            systemSha256 = FrozenSystemCache.sha256(side.systemPrompt),
            toolsHash = prefixRecord.toolsHash,
            messageHashes = if (reconstructable) prefixRecord.messageHashes.joinToString(",") else "",
            wireMessageHashes = if (reconstructable) prefixRecord.wireMessageHashes.joinToString(",") else "",
            capturedUserIds = if (capturedUserIds.size <= 2_000) capturedUserIds.joinToString(",") else "",
            contextLimit = settings.maxContextTokens,
            capturedAt = side.capturedAt,
            lastMainAt = now,
            startedAt = now,
            contextTokens = inputTokens,
            nextPingAt = now + TimeUnit.MINUTES.toMillis(interval.toLong()),
            detail = "waiting for idle interval",
            currentIntervalMinutes = interval,
            capFraction = CacheKeepalivePolicy.budgetFraction(
                0, interval, 0, armEvidence, now, armNoRetention),
            appVersionCode = CachePrefixLogger.currentAppVersionCode(),
        )
        // Record + exact prefix land atomically under the lock, so a
        // concurrent cancel (chat deleted, keepalive disabled) cannot
        // purge the prefix and then have this schedule resurrect it.
        synchronized(recordsLock) {
            val records = loadRecords()
            records[sessionId] = record
            saveRecords(records)
            // Persist the exact captured prefix beside the hash record, so
            // a worker after process death or an app update replays these
            // bytes instead of re-deriving them from DB history. Oversized
            // prefixes are not stored; reconstruction stays the fallback.
            prefixStore.save(
                sessionId,
                KeepalivePrefixStore.Stored(
                    generation = generation,
                    systemPrompt = side.systemPrompt,
                    tools = side.tools,
                    messages = side.messages.filterNot { it.ephemeral },
                    chat = chat,
                    providerId = config.id,
                    model = config.model,
                    baseUrl = config.baseUrl,
                    protocol = config.type.name,
                    cacheRoutingClass = record.cacheRoutingClass,
                ),
                // Live coverage registrations are eviction-
                // protected: this save's LRU prune must not evict
                // a scheduled/queued/pinging chat's prefix.
                protectedSessionIds = records.values
                    .filter { keepaliveIsLive(it.state) }
                    .map { it.sessionId }.toSet(),
            )
        }
        promoteQueued()
    }

    private fun enqueuePromotion(record: KeepaliveRecord) {
        val signature = "promote|" + record.generation + "|" + record.nextPingAt
        synchronized(enqueuedSignatures) {
            if (enqueuedSignatures[record.sessionId + "-promote"] == signature) return
        }
        val delay = keepalivePromotionDelayMs(
            record.nextPingAt, System.currentTimeMillis())
        val request = OneTimeWorkRequestBuilder<CacheKeepaliveWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED).build(),
            )
            .setInputData(workDataOf(
                "generation" to record.generation,
                "sessionId" to record.sessionId))
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            workName(record.sessionId) + "-promote",
            ExistingWorkPolicy.REPLACE,
            request,
        )
        // Signature only after the enqueue landed: recording it
        // first poisoned the dedupe when WorkManager threw (not
        // yet initialized at container construction), and every
        // later promoteQueued pass skipped re-enqueueing work
        // that never existed.
        synchronized(enqueuedSignatures) {
            enqueuedSignatures[record.sessionId + "-promote"] = signature
        }
    }

    private fun enqueue(record: KeepaliveRecord, delayMs: Long) {
        val signature = record.generation + "|" + record.nextPingAt + "|" + record.state + "|" + record.currentIntervalMinutes
        synchronized(enqueuedSignatures) {
            if (enqueuedSignatures[record.sessionId] == signature) return
        }
        val now = System.currentTimeMillis()
        fun request(network: NetworkType, delay: Long) =
            OneTimeWorkRequestBuilder<CacheKeepaliveWorker>()
                .setInitialDelay(delay.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(network).build(),
                )
                .setInputData(workDataOf(
                    "generation" to record.generation,
                    "sessionId" to record.sessionId))
                .addTag(WORK_NAME)
                .build()
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniqueWork(
            workName(record.sessionId),
            ExistingWorkPolicy.REPLACE,
            request(keepalivePrimaryNetworkType(record.nextPingAt, now), delayMs),
        )
        val fallbackDelay = keepaliveMeteredFallbackDelayMs(record.nextPingAt, now, record.currentIntervalMinutes)
        if (fallbackDelay != null) {
            wm.enqueueUniqueWork(
                workName(record.sessionId) + "-metered",
                ExistingWorkPolicy.REPLACE,
                request(NetworkType.CONNECTED, fallbackDelay),
            )
        } else {
            wm.cancelUniqueWork(workName(record.sessionId) + "-metered")
        }
        // Signature only after both enqueues landed (see
        // enqueuePromotion): a WorkManager throw must leave the
        // next promoteQueued pass free to actually register work.
        synchronized(enqueuedSignatures) {
            enqueuedSignatures[record.sessionId] = signature
        }
    }

    suspend fun ping(sessionId: String, generation: String) =
        pingMutex.withLock { pingInternal(sessionId, generation) }

    private suspend fun pingInternal(sessionId: String, generation: String) {
        // Manual compaction owns this session's prefix right now:
        // sending the pre-fold ping beside the summary would
        // double-send it. The record was cancelled by the
        // coordination entry; returning bare leaves it stopped.
        if (manualCompactionActive(sessionId)) return
        // This worker consumed one of the session's enqueued works
        // (primary, metered fallback, or promotion). Clear the
        // enqueue signatures so promoteQueued can re-arm whatever
        // is still owed: a queued chat that loses promotion, or a
        // scheduled chat whose worker returned early, otherwise
        // kept a stale signature that dedupe-blocked every later
        // enqueue and left it with no work until foreground
        // recovery happened to change nextPingAt. Re-enqueue is
        // REPLACE with delays recomputed from the absolute
        // nextPingAt, and the duplicate guard below stops a
        // second worker pinging early, so this cannot double-bill.
        synchronized(enqueuedSignatures) {
            enqueuedSignatures.remove(sessionId)
            enqueuedSignatures.remove(sessionId + "-promote")
        }
        var record = loadRecords()[sessionId] ?: return
        if (record.generation != generation) return
        if (record.state == "queued") {
            // Due-time promotion: re-run coverage selection now.
            // Overdue queued chats outrank larger covered chats,
            // so this can win a slot and ping in this worker.
            promoteQueued()
            record = loadRecords()[sessionId] ?: return
            if (record.generation != generation) return
        }
        if (record.state != "scheduled") return
        // Duplicate-work guard: the metered fallback and the
        // unmetered primary share a generation. Whichever fires
        // first advances nextPingAt; the other must not ping again
        // early. One minute of clock/worker grace. Re-arm before
        // returning: this worker consumed one enqueued work and
        // cleared the signatures above, so returning bare could
        // leave a scheduled chat with no work at all until the
        // next foreground pass.
        if (record.nextPingAt > System.currentTimeMillis() + 60_000L) {
            promoteQueued()
            return
        }
        // Deleted chat: never replay its prefix. cancel() also
        // purges the stored exact prefix and cancels the work.
        // (Deletion normally cancels first via onSessionsDeleted;
        // this covers a ping already queued/running at delete time,
        // where the empty message list would otherwise pass the
        // new-user-turn guard below and fall back to stored bytes.)
        if (container.sessions.session(sessionId) == null) {
            cancel("session deleted", sessionId)
            return
        }
        if (sessionId !in selectedSessions(loadRecords()).toSet()) {
            updateRecord(record.copy(
                state = "queued",
                queuedSince = record.queuedSince.takeIf { it > 0 }
                    ?: System.currentTimeMillis(),
                detail = "queued behind ${CacheKeepalivePolicy.MAX_COVERED_CHATS} covered chats (most recent, overdue queued, then largest)",
            ), onlyIfGeneration = true)
            promoteQueued()
            return
        }
        val status = record.status()
        val settings = container.settings.settings.first()
        if (!settings.cacheKeepaliveEnabled) return stop("disabled in settings", sessionId, record.generation)
        if (!settings.metaCacheRetention24h) return stop("24h retention is off", sessionId, record.generation)
        if (container.runManager.isRunning(sessionId)) return stopOrRetry("chat became active", sessionId, record.generation)

        val providerId = record.providerId
        val current = container.providers.providers.first().firstOrNull { it.id == providerId }
            ?: return stopOrRetry("provider was removed", sessionId, record.generation)
        if (status.model != current.model ||
            record.baseUrl != current.baseUrl ||
            record.protocol != current.type.name
        ) return stopOrRetry("provider or model changed", sessionId, record.generation)
        val evidenceSnapshot = loadEvidence()
        val preFireNow = System.currentTimeMillis()
        val preFireStartedAt = record.startedAt.takeIf { it > 0 }
            ?: record.lastMainAt.takeIf { it > 0 } ?: preFireNow
        val preFireLastTouch = maxOf(status.lastPingAt,
            record.lastMainAt.takeIf { it > 0 } ?: preFireStartedAt)
        keepalivePreFireGateReason(
            economics = CacheKeepalivePolicy.economics(
                record.model.orEmpty(), record.contextTokens, record.maxOutputTokens),
            pingsSent = status.pingsSent,
            maxPings = settings.cacheKeepaliveMaxPings,
            startedAt = preFireStartedAt, now = preFireNow,
            totalCostUsd = status.totalCostUsd,
            budgetBaselineUsd = record.budgetBaselineUsd,
            lastPingCostUsd = status.lastCostUsd,
            spacingMinutes = record.currentIntervalMinutes,
            fullHitStreak = record.consecutiveFullHits,
            evidence = evidenceSnapshot,
            idleGapMinutes = ((preFireNow - preFireLastTouch)
                .coerceAtLeast(0L) / 60_000L).toInt(),
            repopulations = record.repopulations,
            protectionEndsAt = record.protectionEndsAt,
            protectionPingsRemaining = record.protectionPingsRemaining,
            appVersionChanged = appVersionChanged(record),
            noRetention = record.noRetention,
            trailingHitPercent = status.lastHitPercent,
            protectionGraduated = record.protectionGraduated,
        )?.let { return stop(it, sessionId, record.generation) }
        val persisted = container.sessions.messages(sessionId)
        val capturedAt = if (record.capturedAt > 0) record.capturedAt else record.lastMainAt
        val afterCapture = persisted.filter { it.createdAt >= capturedAt }
        val capturedUserIds = record.capturedUserIds
            .split(",")?.filter { it.isNotBlank() }?.toSet().orEmpty()
        if (afterCapture.any { it.role == Role.USER && it.id !in capturedUserIds }) {
            return stop("new user turn arrived", sessionId, record.generation)
        }

        // Exact prefix from memory when the process survived, otherwise
        // reconstructed from disk snapshots and DB history and verified
        // against the schedule-time hashes. An app update or process
        // kill before the first ping no longer silently forfeits
        // keepalive for the whole idle period.
        val side = container.runManager.sideContext(sessionId)
        val systemPrompt: String
        val tools: List<com.androidharness.app.llm.ToolSchema>
        val capturedOptions: RequestOptions
        val starterApiKey: String
        val messages: List<ChatMessage>
        if (side != null) {
            if (current.id != side.config.id || current.model != side.config.model ||
                current.baseUrl != side.config.baseUrl || current.type != side.config.type ||
                current.headers != side.config.headers
            ) return stopOrRetry("provider or model changed", sessionId, record.generation)
            // The captured request in memory must still be the one recorded at
            // schedule time. A replaced side context (a newer main turn) would
            // replay different generation params than the reserve was priced on.
            if (record.maxOutputTokens != side.options.maxOutputTokens ||
                record.thinking != side.options.thinking.name ||
                record.metaReasoningSummary != side.options.metaReasoningSummary.name ||
                record.cacheRoutingClass !=
                    (side.options.cacheRoutingClass ?: side.options.cacheClass)
            ) return stopOrRetry("captured generation params changed", sessionId, record.generation)
            val recordedPrefix = KeepalivePrefixRecord(
                systemHash = record.systemHash.orEmpty(),
                toolsHash = record.toolsHash.orEmpty(),
                messageHashes = record.messageHashes.split(",").filter { it.isNotBlank() },
                chat = record.chat,
                wireMessageHashes = record.wireMessageHashes.split(",").filter { it.isNotBlank() },
            )
            if (recordedPrefix.systemHash.isNotBlank() &&
                recordedPrefix.messageHashes.isNotEmpty() &&
                !keepalivePrefixMatches(
                    recordedPrefix, side.systemPrompt, side.tools, side.messages,
                    current.type.name + "|" + current.baseUrl + "|" + current.model)) {
                return stop("exact prefix changed before keepalive", sessionId, record.generation)
            }
            systemPrompt = side.systemPrompt
            tools = side.tools
            capturedOptions = side.options
            starterApiKey = side.apiKey
            messages = cacheKeepaliveMessages(
                side.messages,
                afterCapture.filter { it.role == Role.ASSISTANT || it.role == Role.TOOL },
            )
        } else {
            val catalogs = container.providers.catalogs.first()
            val identity = current.type.name + "|" + current.baseUrl + "|" + current.model
            // Custom reasoning maps are not persisted, so stored
            // bytes cannot restore exact generation options after
            // restart. Stop rather than ping with divergent params,
            // regardless of stored prefix bytes.
            if (!keepaliveRestartOptionsExact(record)) {
                return stop(
                    "exact prefix unavailable after process restart " +
                        "(custom reasoning options not persisted)",
                    sessionId, record.generation)
            }
            // Exact captured bytes bound by content and routing,
            // not generation or app version.
            val stored = prefixStore.loadForReplay(sessionId)
                ?.takeIf {
                    keepaliveStoredPrefixAcceptable(
                        record, it, identity, persisted.map { m -> m.id })
                }
            val prefixRecord = KeepalivePrefixRecord(
                systemHash = record.systemHash.orEmpty(),
                toolsHash = record.toolsHash.orEmpty(),
                messageHashes = record.messageHashes
                    .split(",").filter { it.isNotBlank() },
                chat = record.chat,
                wireMessageHashes = record.wireMessageHashes.split(",").filter { it.isNotBlank() },
            )
            if (stored == null &&
                (prefixRecord.systemHash.isBlank() ||
                    prefixRecord.toolsHash.isBlank() ||
                    !record.exactOptions)) {
                return stop("exact prefix unavailable after process restart", sessionId, record.generation)
            }
            val candidate = if (stored != null) {
                AgentEngine.PersistedPrefix(
                    stored.systemPrompt, stored.tools,
                    cacheKeepaliveMessages(
                        stored.messages,
                        afterCapture.filter {
                            it.role == Role.ASSISTANT || it.role == Role.TOOL
                        },
                    ).filterNot { it.ephemeral },
                )
            } else {
                val history = with(container.sessions) {
                    container.sessions.historyFor(sessionId).second.withoutSubagentTurns()
                }
                val imageCapable = catalogs[current.id]
                    ?.firstOrNull { it.id == current.model }?.imageInput
                    ?: com.androidharness.app.llm.visionCapable(current.model)
                container.engine.persistedPrefix(
                    sessionId, record.chat, history,
                    if (record.contextLimit > 0) record.contextLimit
                    else settings.maxContextTokens,
                    imageCapable,
                    systemHash = record.systemSha256,
                    config = current,
                ) ?: return stop(
                    "exact prefix unavailable after process restart (no snapshot)",
                    sessionId, record.generation)
            }
            // Stored bytes were already content/routing-verified
            // above; re-checking them against recorded message
            // hashes would reintroduce the hash-format discard.
            // Reconstruction must still match hash for hash.
            if (stored == null && !keepalivePrefixMatches(
                    prefixRecord, candidate.systemPrompt, candidate.tools,
                    candidate.messages, identity)) {
                return stop(
                    "exact prefix unavailable after process restart (" +
                        keepalivePrefixMismatch(
                            prefixRecord, candidate.systemPrompt, candidate.tools,
                            candidate.messages, identity) + " diverged)",
                    sessionId, record.generation)
            }
            systemPrompt = candidate.systemPrompt
            tools = candidate.tools
            capturedOptions = reconstructedKeepaliveOptions(
                sessionId = sessionId,
                maxOutputTokens = record.maxOutputTokens,
                thinking = runCatching {
                    ThinkingLevel.valueOf(record.thinking)
                }.getOrDefault(ThinkingLevel.OFF),
                metaReasoningSummary = runCatching {
                    com.androidharness.app.data.MetaReasoningSummary.valueOf(
                        record.metaReasoningSummary)
                }.getOrDefault(com.androidharness.app.data.MetaReasoningSummary.DETAILED),
                cacheClass = record.cacheClass,
                cacheRoutingClass = record.cacheRoutingClass,
                temperature = if (record.hasTemperature) {
                    record.temperature.toDouble()
                } else null,
                forceThinkingOff = record.forceThinkingOff,
                cacheStrip = record.cacheStrip,
                modelCatalogs = catalogs,
            )
            starterApiKey = ""
            messages = SideQuestion.closePendingCalls(candidate.messages) + ChatMessage(
                role = Role.USER,
                text = "Cache keepalive. Reply OK. Do not call tools.",
                ephemeral = true,
            )
        }
        CacheKeepalivePolicy.ineligibilityReason(
            current, record.contextTokens, capturedOptions.maxOutputTokens,
        )?.let { return stopOrRetry(it, sessionId, record.generation) }

        val economics = CacheKeepalivePolicy.economics(
            current.model,
            record.contextTokens,
            capturedOptions.maxOutputTokens,
        ) ?: return stopOrRetry("unknown or uneconomical price", sessionId, record.generation)
        val startedAt = preFireStartedAt
        keepalivePreFireGateReason(
            economics, status.pingsSent, settings.cacheKeepaliveMaxPings,
            startedAt, System.currentTimeMillis(), status.totalCostUsd,
            record.budgetBaselineUsd, status.lastCostUsd,
            record.currentIntervalMinutes, record.consecutiveFullHits,
            evidenceSnapshot,
            idleGapMinutes = ((System.currentTimeMillis() - preFireLastTouch)
                .coerceAtLeast(0L) / 60_000L).toInt(),
            repopulations = record.repopulations,
            protectionEndsAt = record.protectionEndsAt,
            protectionPingsRemaining = record.protectionPingsRemaining,
            appVersionChanged = false,
            noRetention = record.noRetention,
            trailingHitPercent = status.lastHitPercent,
            protectionGraduated = record.protectionGraduated,
        )?.let { return stop(it, sessionId, record.generation) }
        val globalEntries = loadGlobalSpend()
        val globalSpent = keepaliveGlobalSpendUsd(
            globalEntries, System.currentTimeMillis())
        val globalReserve = CacheKeepalivePolicy.globalReserveUsd(
            economics, status.lastCostUsd)
        if (globalSpent + globalReserve >
            CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD +
            CacheKeepalivePolicy.COST_EPSILON_USD) {
            // The cap is a rolling window, not a verdict on this
            // chat: defer to when the window slides instead of
            // stopping (which also purged the stored prefix) and
            // leaving the chat uncovered for the rest of its own
            // budget. Terminal only when the slide lands past
            // this idle period's duration cap.
            val retryAt = keepaliveGlobalCapRetryAt(
                globalEntries, System.currentTimeMillis(),
                globalReserve, startedAt)
            if (retryAt == null) {
                return stop(
                    "global keepalive cost cap reached",
                    sessionId, record.generation)
            }
            updateRecord(record.copy(
                state = "scheduled",
                nextPingAt = retryAt,
                detail = "global keepalive cost cap reached; " +
                    "rechecking when the spend window slides",
            ), onlyIfGeneration = true)
            promoteQueued()
            return
        }

        // Reuse the recorded key identity, never the first enabled key: a
        // different key may sit in a different cache scope than the main
        // turn warmed, and pinging on it would bill a cold call. A missing
        // record (scheduled by an older build) stops instead of guessing.
        val (apiKey, keySlot) = keepaliveKeyForReuse(
            container.providers.apiKeys(current.id),
            record.keyId,
            starterApiKey,
            record.keyHash,
        ) ?: return stopOrRetry("recorded provider key unavailable or changed", sessionId, record.generation)
        // Exact model + api + baseUrl registry entry, maxed with the
        // captured strip in cacheKeepaliveOptions. Keepalive never
        // consumes the strip re-probe: an expired entry keeps the
        // ping stripped and stays for the next main-class turn.
        val registryStrip = maxOf(
            PromptCachePolicy.downgradeLevel(
                current.model,
                if (current.type == ProviderType.OPENAI_RESPONSES) {
                    "responses"
                } else "chat",
                current.baseUrl,
                System.currentTimeMillis(),
                allowReprobe = false,
            ),
            // Strip a previous ping of this chat proved, persisted
            // on the record; the in-memory side-context path would
            // otherwise resend the rejected field set.
            record.cacheStrip,
        )
        val pingApi = when (current.type) {
            ProviderType.OPENAI_RESPONSES -> "responses"
            ProviderType.ANTHROPIC -> "messages"
            ProviderType.GEMINI -> "gemini"
            else -> "chat"
        }
        // Working shape a previous ping's 400 fallback proved for
        // this model + api + baseUrl, sent first so the ping does
        // not re-buy the rejection. Non-prefix fields only.
        var options = rememberedKeepalivePingShape(
            current.model, pingApi, current.baseUrl)
            ?.applyTo(cacheKeepaliveOptions(capturedOptions, keySlot, registryStrip))
            ?: cacheKeepaliveOptions(capturedOptions, keySlot, registryStrip)
        val initialPingOptions = options
        // Stored history can carry the same Responses reasoning item on two
        // messages. Dedupe before the first ping; the wire serializer is a
        // second backstop. A valid ping beats exact invalid replay.
        val sanitized = ResponsesInputDedupe.sanitizeMessages(messages)
        var pingMessages = sanitized.messages
        var dedupedCount = sanitized.duplicateCount
        var recoveredDuplicate = false

        val lastActivityAt = maxOf(status.lastPingAt, if (record.lastMainAt > 0) record.lastMainAt else startedAt)
        val idleGapMinutes = ((System.currentTimeMillis() - lastActivityAt).coerceAtLeast(0L) / 60_000L).toInt()
        val scheduledGapMin = if (record.nextPingAt > lastActivityAt) {
            ((record.nextPingAt - lastActivityAt) / 60_000L).toInt()
        } else record.currentIntervalMinutes.takeIf { it > 0 } ?: -1
        val phaseAtSend = keepalivePhase(record, System.currentTimeMillis())
        val pingPrefixChars = systemPrompt.length +
            pingMessages.sumOf { it.text.length } +
            tools.sumOf { it.name.length + it.description.length }
        val pingSnapshot = CachePrefixLogger.snapshot(
            systemPrompt, tools, pingMessages,
            current.type.name + "|" + current.baseUrl + "|" + current.model)
        val pingPrefixHash = keepaliveFullPrefixHash(
            pingSnapshot.systemHash, pingSnapshot.toolsHash,
            pingSnapshot.messageHashes)
        val recordedHashes = record.messageHashes.split(",").filter { it.isNotBlank() }
        val firstDiffOffset = recordedHashes.indices.firstOrNull {
            pingSnapshot.messageHashes.getOrNull(it) != recordedHashes[it]
        } ?: -1
        val mismatchBucket = when {
            pingSnapshot.systemHash != record.systemHash && !record.systemHash.isNullOrBlank() -> "system"
            record.toolsHash != null && !CachePrefixLogger.toolsHashMatches(record.toolsHash, pingSnapshot) -> "tools"
            firstDiffOffset >= 0 -> "msg"
            else -> "none"
        }
        // Pending schema list lives in AgentEngine, not reachable
        // from keepalive worker; -1 = unavailable, tools hash below
        // still identifies the exact frozen tool set pinged.
        val pendingSchemaCount = -1
        val pingHashes = PromptCachePolicy.diagnosticHashes(
            current, options, systemPrompt, tools)
        val intervalBeforePingMin = record.currentIntervalMinutes
        val gapRule = keepaliveGapRule(
            scheduledGapMin, intervalBeforePingMin, phaseAtSend,
            settings.cacheKeepaliveIntervalMinutes)
        record = record.copy(
            state = "pinging", nextPingAt = 0L,
            pingStartedAt = System.currentTimeMillis(),
            detail = "sending one exact-prefix ping")
        if (!updateRecord(record, onlyIfGeneration = true)) return
        // Record under the keepalive kind only: it diffs against the main
        // prefix without overwriting the main session snapshot, its
        // persisted copy, or the main last firstDiff.
        val pending = CachePrefixLogger.prepare(
            sessionId, systemPrompt, tools, pingMessages,
            identity = current.type.name + "|" + current.baseUrl + "|" + current.model,
            kind = "keepalive",
            hashes = pingHashes,
            identityInputs = CachePrefixLogger.RequestIdentity(
                headersHash = PromptCachePolicy.headersHash(current),
                headersOrderHash = PromptCachePolicy.headersOrderHash(current),
                safetyHash = PromptCachePolicy.safetyHash(current, options),
                headersHashFull = PromptCachePolicy.headersHashFull(current),
                headersOrderHashFull = PromptCachePolicy.headersOrderHashFull(current),
                safetyHashFull = PromptCachePolicy.safetyHashFull(current, options),
                metadataUserIdSent = false,
                retentionSent = PromptCachePolicy.retentionSent(current, options),
                stripLevel = PromptCachePolicy.effectiveCacheStrip(current, options),
                keySlot = keySlot,
                extraDetail = diagnosticDetail(sessionId),
            ),
        )
        val firstDiff = pending.label
        var usage: StreamEvent.Usage? = null
        var failure: String? = null
        // Commit only once usage proves the ping landed (below). A
        // failed ping used to commit its keepalive snapshot before
        // streaming, leaving a committed record of a request that
        // may never have reached the provider. The keepalive slot
        // never overwrites the main baseline either way; this keeps
        // its request count and last-diff honest too. The label and
        // identity detail come from prepare(), so nothing is lost
        // by waiting.
        var attempt = 0
        // Bounded 400 fallback state. A 400 is rejected before
        // processing, so a failed attempt bills nothing and a
        // corrected retry cannot double-bill the ping; the attempt
        // bound and the cap re-check before every fallback are what
        // keep that safe. See KeepalivePingRetry.
        var fallbacksUsed = 0
        val fallbackLabels = mutableListOf<String>()
        var noRetryReason: String? = null
        fun fallbackWithinCaps(): Boolean =
            keepalivePreFireGateReason(
                economics, status.pingsSent, settings.cacheKeepaliveMaxPings,
                startedAt, System.currentTimeMillis(), status.totalCostUsd,
                record.budgetBaselineUsd, status.lastCostUsd,
                record.currentIntervalMinutes, record.consecutiveFullHits,
                evidenceSnapshot, idleGapMinutes, record.repopulations,
                record.protectionEndsAt, record.protectionPingsRemaining,
                false, record.noRetention, status.lastHitPercent,
                record.protectionGraduated) == null &&
                keepaliveGlobalSpendUsd(
                    loadGlobalSpend(), System.currentTimeMillis()) +
                    CacheKeepalivePolicy.globalReserveUsd(
                        economics, status.lastCostUsd) <=
                    CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD +
                    CacheKeepalivePolicy.COST_EPSILON_USD
        while (true) {
            attempt++
            usage = null
            failure = null
            var failureEvent: StreamEvent.Failure? = null
            try {
                // Direct wire provider only: no fallback model and no
                // key rotation, which could warm a different cache
                // scope. The only retries are the bounded,
                // prefix-identical 400 fallbacks classified in
                // KeepalivePingRetry (duplicate-item dedupe included).
                ProviderFactory.create(current.type).streamChat(
                    current,
                    apiKey,
                    systemPrompt,
                    pingMessages,
                    tools,
                    options,
                ).collect { event ->
                    when (event) {
                        is StreamEvent.Usage -> usage = event
                        is StreamEvent.Failure -> {
                            failure = event.message
                            failureEvent = event
                        }
                        else -> Unit.also { } // Text and tool calls are discarded, never executed or saved.
                    }
                }
            } catch (e: com.androidharness.app.llm.ApiException) {
                failure = e.message ?: e.javaClass.simpleName
                failureEvent = StreamEvent.Failure(
                    failure.orEmpty(), e.code, e.errorCode,
                    retryAfterSeconds = e.retryAfterSeconds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
            }
            if (failure == null && usage != null) break
            // Duplicate-item 400: dedupe and retry, counting against
            // the same fallback budget as every other 400 fallback.
            if (fallbacksUsed < MAX_KEEPALIVE_PING_FALLBACKS &&
                shouldRetryKeepaliveDuplicate(failure, attempt, usage != null)) {
                if (!fallbackWithinCaps()) {
                    noRetryReason = "spendCapReached"
                    break
                }
                val again = ResponsesInputDedupe.sanitizeMessages(pingMessages)
                dedupedCount += again.duplicateCount
                pingMessages = again.messages
                recoveredDuplicate = true
                fallbacksUsed++
                continue
            }
            when (val decision = classifyKeepalivePingFailure(
                failureEvent, options, fallbacksUsed,
                usageReceived = usage != null,
                maxStrip = keepalivePingMaxStrip(current.type, current.baseUrl),
            )) {
                is KeepalivePingRetryDecision.Retry -> {
                    if (!fallbackWithinCaps()) {
                        noRetryReason = "spendCapReached"
                        break
                    }
                    options = decision.options
                    fallbackLabels += decision.label
                    fallbacksUsed++
                }
                is KeepalivePingRetryDecision.NoRetry -> {
                    noRetryReason = decision.reason
                    break
                }
            }
        }
        val observed = usage
        // Price whatever usage arrived, success or failure: a
        // stream that reported usage and then failed still
        // billed, and leaving it out of the per-chat total and
        // the global ledger let repeated billed failures spend
        // past both ceilings unrecorded.
        val prices = observed?.let {
            ModelsDev.metaCachePrices(current.model, it.inputTokens.toLong())
        }
        val cost = if (prices == null || observed == null) 0.0 else
            CacheKeepalivePolicy.pingCostUsd(
                prices, observed.inputTokens, observed.cachedInputTokens,
                observed.outputTokens)
        if (failure != null || observed == null) {
            if (observed != null) {
                val failedDiagnostics = cacheDiagnosticsFor(
                    current, options, observed.inputTokens, firstDiff,
                    pending.identityDetailWithKey(record.keyId, keySlot),
                )
                container.sessions.addUsage(
                    sessionId,
                    observed.inputTokens.toLong(),
                    observed.outputTokens.toLong(),
                    observed.cachedInputTokens.toLong(),
                    observed.cacheWriteTokens.toLong(),
                )
                container.sessions.recordUsage(
                    sessionId = sessionId,
                    providerName = current.name,
                    model = current.model,
                    input = observed.inputTokens.toLong(),
                    output = observed.outputTokens.toLong(),
                    cached = observed.cachedInputTokens.toLong(),
                    cacheWrite = observed.cacheWriteTokens.toLong(),
                    turnId = "keepalive:${UUID.randomUUID()}",
                    cacheReported = observed.cacheReported,
                    cachePrices = prices,
                    diagnostics = failedDiagnostics,
                    providerId = current.id,
                    providerKey = ModelsDev.providerKeyFor(current.baseUrl),
                )
                // Global ledger charges forward protection spend
                // only (4.1-171); per-chat total below keeps full cost.
                recordGlobalSpend(if (prices == null) 0.0 else
                    CacheKeepalivePolicy.globalLedgerCostUsd(
                        prices, observed.inputTokens,
                        observed.cachedInputTokens, observed.outputTokens,
                        measured = CacheKeepalivePolicy.isMeasuredPing(
                            observed.cacheReported, observed.inputTokens,
                            observed.cachedInputTokens,
                            observed.cacheWriteTokens),
                        priorRepopulations = record.repopulations))
            }
            val failureDetail = keepaliveFailureDetail(
                failure ?: "no usage returned", dedupedCount, recoveredDuplicate,
                fallbackLabels = fallbackLabels,
                noRetryReason = noRetryReason)
            val failedAt = System.currentTimeMillis()
            val billedPings = status.pingsSent + if (observed != null) 1 else 0
            val billedTotalCostUsd = status.totalCostUsd + cost
            // One failure is not a verdict: a non-policy ping
            // failure of any HTTP code, or a network drop, schedules
            // a bounded backoff retry inside the same ping/budget/
            // duration caps instead of stopping until the next
            // foreground. On an idle phone that foreground is the
            // cold return itself (one 400, then pings 0 for the
            // whole idle period). Policy failures and exhausted
            // retry budgets stop exactly as before.
            val retryAt = failedAt +
                keepaliveFailureBackoffMs(record.consecutivePingFailures)
            if (keepaliveShouldScheduleFailureRetry(
                    failureDetail, record.consecutivePingFailures) &&
                keepalivePreFireGateReason(
                    economics, billedPings, settings.cacheKeepaliveMaxPings,
                    startedAt, retryAt, billedTotalCostUsd,
                    record.budgetBaselineUsd,
                    if (observed != null) cost else status.lastCostUsd,
                    record.currentIntervalMinutes, record.consecutiveFullHits,
                    evidenceSnapshot, idleGapMinutes,
                    record.repopulations, record.protectionEndsAt,
                    record.protectionPingsRemaining, false, record.noRetention,
                    if (observed != null && observed.inputTokens > 0) {
                        observed.cachedInputTokens * 100.0 / observed.inputTokens
                    } else status.lastHitPercent,
                    record.protectionGraduated,
                ) == null) {
                if (updateRecord(record.copy(
                        state = "scheduled",
                        nextPingAt = retryAt,
                        pingStartedAt = 0L,
                        pingsSent = billedPings,
                        lastPingAt = if (observed != null) {
                            failedAt
                        } else record.lastPingAt,
                        lastInputTokens = observed?.inputTokens
                            ?: record.lastInputTokens,
                        lastCachedTokens = observed?.cachedInputTokens
                            ?: record.lastCachedTokens,
                        lastCostUsd = if (observed != null) {
                            cost
                        } else record.lastCostUsd,
                        totalCostUsd = billedTotalCostUsd,
                        detail = failureDetail + "; backoff retry scheduled",
                        stoppedAt = failedAt,
                        consecutivePingFailures =
                            record.consecutivePingFailures + 1,
                        coveredBeforeTurn = false,
                    ), onlyIfGeneration = true)) {
                    promoteQueued()
                }
                return
            }
            if (observed != null) {
                updateRecord(record.copy(
                    pingStartedAt = 0L,
                    pingsSent = billedPings,
                    lastPingAt = failedAt,
                    lastInputTokens = observed.inputTokens,
                    lastCachedTokens = observed.cachedInputTokens,
                    lastCostUsd = cost,
                    totalCostUsd = billedTotalCostUsd,
                    consecutivePingFailures =
                        record.consecutivePingFailures + 1,
                ), onlyIfGeneration = true)
            }
            return stop(failureDetail, sessionId, record.generation)
        }
        CachePrefixLogger.commit(pending)
        // A fallback shape that just succeeded is remembered so the
        // next ping sends it first: persisted per model + api +
        // baseUrl (and strip into the shared downgrade registry),
        // plus the strip level on this chat's record below.
        if (fallbackLabels.isNotEmpty()) {
            rememberKeepalivePingShape(
                current.model, pingApi, current.baseUrl,
                KeepalivePingShape.fromFallback(initialPingOptions, options))
        }

        val turnId = "keepalive:${UUID.randomUUID()}"
        val diagnostics = cacheDiagnosticsFor(
            current, options, observed.inputTokens, firstDiff,
            pending.identityDetailWithKey(record.keyId, keySlot),
        )
        container.sessions.addUsage(
            sessionId,
            observed.inputTokens.toLong(),
            observed.outputTokens.toLong(),
            observed.cachedInputTokens.toLong(),
            observed.cacheWriteTokens.toLong(),
        )
        container.sessions.recordUsage(
            sessionId = sessionId,
            providerName = current.name,
            model = current.model,
            input = observed.inputTokens.toLong(),
            output = observed.outputTokens.toLong(),
            cached = observed.cachedInputTokens.toLong(),
            cacheWrite = observed.cacheWriteTokens.toLong(),
            turnId = turnId,
            cacheReported = observed.cacheReported,
            cachePrices = prices,
            diagnostics = diagnostics,
            providerId = current.id,
            providerKey = ModelsDev.providerKeyFor(current.baseUrl),
        )
        // Global ledger charges forward protection spend only
        // (4.1-171): a first cold repopulation's sunk premium must
        // not starve other chats' cheap hit pings. Per-chat totals
        // and usage records keep the full actual cost.
        recordGlobalSpend(if (prices == null) 0.0 else
            CacheKeepalivePolicy.globalLedgerCostUsd(
                prices, observed.inputTokens, observed.cachedInputTokens,
                observed.outputTokens,
                measured = CacheKeepalivePolicy.isMeasuredPing(
                    observed.cacheReported, observed.inputTokens,
                    observed.cachedInputTokens, observed.cacheWriteTokens),
                priorRepopulations = record.repopulations))
        val hit = if (observed.inputTokens > 0) {
            observed.cachedInputTokens * 100.0 / observed.inputTokens
        } else 0.0
        val pingFinishedAt = System.currentTimeMillis()
        // Backoff state persists in the record so process death or an
        // app update mid-idle keeps the stretched interval instead of
        // restarting at the base and re-spending the budget fast.
        val fullHitStreak = CacheKeepalivePolicy.nextFullHitStreak(
            record.consecutiveFullHits,
            observed.cachedInputTokens, observed.inputTokens)
        val baseInterval = CacheKeepalivePolicy.startingIntervalMinutes(
            settings.cacheKeepaliveIntervalMinutes)
        // This ping is the retention measurement: idle gap vs
        // real cached_tokens. Only credit retention when the
        // retention field actually went on the wire (a strip
        // level that removed it measured in-memory survival,
        // which must not stretch spacing for retention chats).
        val evidenceBefore = loadEvidence()
        val measured = CacheKeepalivePolicy.isMeasuredPing(
            observed.cacheReported, observed.inputTokens,
            observed.cachedInputTokens, observed.cacheWriteTokens)
        val noRetention = !PromptCachePolicy.retentionSent(current, options)
        val evidence = if (measured && !noRetention) {
            recordEvidence(idleGapMinutes, hit)
        } else evidenceBefore
        val idleElapsedMinutes =
            ((pingFinishedAt - startedAt).coerceAtLeast(0L) / 60_000L).toInt()
        val protectInterval = when {
            measured && hit < CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT &&
                record.repopulations == 0 ->
                minOf(
                    if (idleGapMinutes <= 20) {
                        CacheKeepalivePolicy.DENSE_FALLBACK_MINUTES
                    } else CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES,
                    CacheKeepalivePolicy.evidenceCapMinutes(evidence, pingFinishedAt))
            record.repopulations > 0 && !record.protectionGraduated &&
                !(hit >= CacheKeepalivePolicy.FULL_HIT_PERCENT &&
                    (record.protectionPingsRemaining - 1 <= 0 ||
                        (record.protectionEndsAt > 0 &&
                            pingFinishedAt > record.protectionEndsAt))) ->
                record.currentIntervalMinutes
                    .takeIf { it in 1..15 } ?: CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES
            else -> 0
        }
        val nextInterval = CacheKeepalivePolicy.nextIntervalMinutes(
            settings.cacheKeepaliveIntervalMinutes, idleElapsedMinutes,
            fullHitStreak, evidence, pingFinishedAt, protectInterval, noRetention,
            prefixTokens = observed.inputTokens,
            budgetFraction = record.capFraction.takeIf { it > 0 } ?: 0.50)
        val pingDetail = keepalivePingDetail(
            status.pingsSent + 1, idleGapMinutes, hit, dedupedCount, recoveredDuplicate,
            nextIntervalMinutes = nextInterval,
            baseIntervalMinutes = baseInterval,
            fullHitStreak = fullHitStreak,
            fallbackLabels = fallbackLabels)
        val totalCostUsd = status.totalCostUsd + cost
        // Evaluate every stop condition BEFORE persisting. This used
        // to write state="scheduled" first and overwrite it with
        // "stopped" after the eviction/cap checks, so a process kill
        // or UI read in between showed a stopped chat as scheduled
        // (and a restart could act on that schedule). One write,
        // final state only.
        val decision = keepaliveAfterPingDecision(
            measured = measured, hitPercent = hit,
            idleGapMinutes = idleGapMinutes, evidence = evidence,
            provenSurvivalMinutesBefore = evidenceBefore.provenSurvivalMinutes,
            pingsSentAfter = status.pingsSent + 1,
            maxPingsSetting = settings.cacheKeepaliveMaxPings,
            startedAt = startedAt, now = pingFinishedAt,
            totalCostUsdAfter = totalCostUsd, lastCostUsd = cost,
            economics = economics, nextIntervalMinutes = nextInterval,
            fullHitStreak = fullHitStreak,
            priorRepopulations = record.repopulations,
            priorBudgetBaselineUsd = record.budgetBaselineUsd,
            priorProtectionEndsAt = record.protectionEndsAt,
            priorProtectionPingsRemaining = record.protectionPingsRemaining,
            globalEntries = loadGlobalSpend(), pingDetail = pingDetail, noRetention = noRetention,
            priorProtectionGraduated = record.protectionGraduated)
        val stopDetail = decision.stopDetail
        val globalRetryAt = decision.globalRetryAt
        val deferredForGlobalCap = globalRetryAt != null
        val updatedStatus = status.copy(
            state = if (stopDetail == null || deferredForGlobalCap) {
                "scheduled"
            } else "stopped",
            pingsSent = status.pingsSent + 1,
            lastPingAt = pingFinishedAt,
            lastInputTokens = observed.inputTokens,
            lastCachedTokens = observed.cachedInputTokens,
            lastCostUsd = cost,
            totalCostUsd = totalCostUsd,
            detail = decision.detail,
        )
        record = record.copy(
            pingStartedAt = 0L,
            state = updatedStatus.state, pingsSent = updatedStatus.pingsSent,
            lastPingAt = updatedStatus.lastPingAt, lastInputTokens = updatedStatus.lastInputTokens,
            lastCachedTokens = updatedStatus.lastCachedTokens, lastCostUsd = updatedStatus.lastCostUsd,
            totalCostUsd = updatedStatus.totalCostUsd, detail = updatedStatus.detail,
            nextPingAt = when {
                deferredForGlobalCap -> globalRetryAt ?: 0L
                stopDetail == null ->
                    pingFinishedAt + TimeUnit.MINUTES.toMillis(nextInterval.toLong())
                else -> 0L
            },
            stoppedAt = if (stopDetail == null || deferredForGlobalCap) {
                record.stoppedAt
            } else pingFinishedAt,
            consecutiveFullHits = fullHitStreak,
            consecutivePingFailures = 0,
            currentIntervalMinutes = nextInterval,
            repopulations = decision.repopulations,
            budgetBaselineUsd = decision.budgetBaselineUsd,
            protectionEndsAt = decision.protectionEndsAt,
            protectionPingsRemaining = decision.protectionPingsRemaining,
            protectionGraduated = decision.protectionGraduated,
            lastPingRepopulated = measured &&
                hit < CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT,
            lastScheduledGapMin = scheduledGapMin,
            lastActualGapMin = idleGapMinutes,
            capFraction = decision.capFraction,
            lastDedupedCount = dedupedCount,
            lastPingAppVersionCode = CachePrefixLogger.currentAppVersionCode(),
            lastPrefixChars = pingPrefixChars,
            lastPrefixHash = pingPrefixHash,
            lastFirstDiffOffset = firstDiffOffset,
            lastMismatchBucket = mismatchBucket,
            lastPendingSchemaCount = pendingSchemaCount,
            lastToolsHash = pingSnapshot.toolsHash,
            lastPingStartedAt = record.pingStartedAt,
            lastPingFinishedAt = pingFinishedAt,
            lastProviderRequestId = "",
            lastPingRoutingKeyHash = pingHashes.keyHash,
            lastPingParamsHash = pingHashes.paramsHash,
            lastPingParamsNormalizedHash = pingHashes.paramsNormalizedHash,
            lastPingEndpointHash = pingSnapshot.endpointHash,
            lastGapRule = gapRule,
            lastPhaseAtSend = phaseAtSend,
            lastIntervalBeforePingMin = intervalBeforePingMin,
            lastConfiguredIntervalMin = settings.cacheKeepaliveIntervalMinutes,
            // Session-persisted working strip: survives even if the
            // shared registry entry expires mid-idle-period.
            cacheStrip = maxOf(record.cacheStrip, options.cacheStrip),
            noRetention = noRetention,
            // This ping ran under the current build; stamp it so
            // upgrade re-arm/telemetry do not fire again for the
            // same version change.
            appVersionCode = CachePrefixLogger.currentAppVersionCode()
                .takeIf { it > 0 } ?: record.appVersionCode,
        )
        updateRecord(record, onlyIfGeneration = true)
        val effectiveBudgetUsd = CacheKeepalivePolicy.maxTotalCostUsd(
            economics, idleElapsedMinutes, nextInterval, fullHitStreak,
            evidence, pingFinishedAt, noRetention)
        runCatching {
            android.util.Log.i(
                "HarnessCache",
                "keepalive model=${current.model} api=${diagnostics.protocol} class=keepalive " +
                    "ping=${updatedStatus.pingsSent} idleGapMin=$idleGapMinutes intervalMin=$nextInterval baseIntervalMin=$baseInterval fullHitStreak=$fullHitStreak " +
                    "input=${observed.inputTokens} cached=${observed.cachedInputTokens} " +
                    "ratio=${"%.1f".format(hit)}% costUsd=${"%.6f".format(cost)} totalCostUsd=${"%.6f".format(updatedStatus.totalCostUsd)} " +
                    "budgetUsd=${"%.6f".format(effectiveBudgetUsd)} keySlot=$keySlot " +
                    "retentionProvenMin=${evidence.provenSurvivalMinutes} " +
                    "retentionCeilingMin=${evidence.evictionCeilingMinutes} " +
                    keepaliveTelemetryRow(
                        event = "ping",
                        idleSinceLastTouchMin = idleGapMinutes,
                        prefixTokens = observed.inputTokens,
                        cachedTokens = observed.cachedInputTokens,
                        outputTokens = observed.outputTokens,
                        intervalMin = nextInterval,
                        appVersionChanged = appVersionChanged(record),
                        noRetention = noRetention,
                        hitPercent = hit,
                        costUsd = cost,
                        phase = phaseAtSend,
                        scheduledGapMin = scheduledGapMin.takeIf { it >= 0 },
                        actualGapMin = idleGapMinutes,
                        repopulated = measured &&
                            hit < CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT,
                        repopulations = decision.repopulations,
                        forwardSpentUsd = CacheKeepalivePolicy.forwardSpentUsd(
                            totalCostUsd, decision.budgetBaselineUsd),
                        capFraction = decision.capFraction,
                        stopReason = if (deferredForGlobalCap) "globalCapDeferred" else stopDetail ?: "none",
                    ),
            )
        }
        promoteQueued()
    }

    /** Legacy one-chat work enqueued by an older build. */
    suspend fun pingLegacy(generation: String) {
        val record = loadRecords().values.firstOrNull { it.generation == generation } ?: return
        ping(record.sessionId, generation)
    }

    /**
     * A ping-path failure or gate stop that can pass on its own
     * schedules its own bounded backoff retry instead of stopping
     * until the next foreground (which, on an idle phone, is the
     * cold return itself). Terminal, policy, user-disabled, and
     * retry-exhausted reasons stop exactly as before. The retry
     * spends nothing by being scheduled: the ping re-checks every
     * gate and cap before billing.
     */
    private fun stopOrRetry(
        reason: String,
        sessionId: String,
        generation: String? = null,
    ) {
        val retry = synchronized(recordsLock) {
            val records = loadRecords()
            val record = records[sessionId] ?: return@synchronized false
            if (generation != null && record.generation != generation) {
                return@synchronized false
            }
            // A cancel/delete that landed mid-ping stopped the
            // record; never resurrect it into a retry schedule.
            if (!keepaliveIsLive(record.state)) {
                return@synchronized false
            }
            if (!keepaliveShouldScheduleFailureRetry(
                    reason, record.consecutivePingFailures)) {
                return@synchronized false
            }
            val now = System.currentTimeMillis()
            val retryAt = now +
                keepaliveFailureBackoffMs(record.consecutivePingFailures)
            val startedAt = if (record.startedAt > 0) {
                record.startedAt
            } else record.lastMainAt
            if (startedAt > 0 &&
                retryAt > startedAt + CacheKeepalivePolicy.MAX_DURATION_MS) {
                return@synchronized false
            }
            records[sessionId] = record.copy(
                state = "scheduled",
                nextPingAt = retryAt,
                pingStartedAt = 0L,
                detail = reason + "; backoff retry scheduled",
                priorDetail = keepalivePriorDetail(record, reason, now),
                stoppedAt = now,
                consecutivePingFailures = record.consecutivePingFailures + 1,
                coveredBeforeTurn = false,
            )
            saveRecords(records)
            true
        }
        if (retry) promoteQueued() else stop(reason, sessionId, generation)
    }

    private fun stop(reason: String, sessionId: String, generation: String? = null): Unit =
        synchronized(recordsLock) {
        val records = loadRecords()
        val existing = records[sessionId]
        if (generation != null && existing?.generation != generation) {
            promoteQueued()
            return
        }
        cancelWork(sessionId)
        // Only deletion/truncation/policy purge the stored exact
        // prefix. Every other stop (failed ping, key/provider/
        // price/eligibility verdict, cap, new turn) keeps the
        // bytes for a foreground/app-update re-arm, which
        // re-verifies system, tools, and routing before billing;
        // deleting them here forced that re-arm back onto the
        // reconstruction path that had just failed, and the
        // prefix went cold across the update.
        if (!keepaliveStopKeepsStoredPrefix(reason)) {
            prefixStore.delete(sessionId)
        }
        existing?.let { record ->
            val now = System.currentTimeMillis()
            records[sessionId] = record.copy(
                state = "stopped", nextPingAt = 0L, detail = reason,
                pingStartedAt = 0L,
                priorDetail = keepalivePriorDetail(record, reason, now),
                stoppedAt = if (record.state == "stopped" && record.stoppedAt > 0) {
                    record.stoppedAt
                } else now,
                coveredBeforeTurn = false,
            )
            saveRecords(records)
            logStopTelemetry(record, reason, now)
        }
        promoteQueued()
        }

    companion object {
        const val WORK_NAME = "meta-cache-keepalive"
    }
}

/**
 * The trace of why the idle period before a stop did not ping,
 * preserved when [newReason] overwrites the record detail: a gate
 * stop's own reason, or a live schedule that was already overdue
 * (background work never ran) / still waiting when the stop landed.
 * Empty when there is nothing distinct to preserve.
 */
internal fun keepalivePriorDetail(
    record: KeepaliveRecord,
    newReason: String,
    now: Long,
): String {
    val prior = when {
        record.state == "stopped" -> record.detail
        (record.state == "scheduled" || record.state == "queued" ||
            record.state == "pinging") && record.nextPingAt in 1 until now ->
            "ping overdue ${(now - record.nextPingAt) / 60_000L}m with " +
                "${record.pingsSent} pings sent; ${record.detail}"
        record.state == "scheduled" || record.state == "queued" ->
            "ping was ${record.state}; ${record.detail}"
        else -> record.detail
    }.trim().trim(';').trim()
    return if (prior.isBlank() || prior == newReason) record.priorDetail else prior
}

internal fun isRecoverableStaleStop(detail: String): Boolean {
    // A policy failure must never re-arm: the ping would resend
    // the blocked history unchanged and risk the API key, however
    // the failure detail is phrased.
    if (PolicyBlock.isPolicyText(detail)) return false
    val text = detail.lowercase()
    // Duplicate-item only. A plain "ping failed, not retried:
    // HTTP 400 ..." stop is a transient stop, and routing it
    // through this stale branch destroyed it: when exactOptions
    // was false the branch overwrote the detail with the
    // non-transient "awaiting next main turn after duplicate-item
    // fix", so the transient re-arm sweep never saw the chat and
    // it stayed chats=0/coveredNow=0/queued=0 across update and
    // foreground until a turn-end arm happened to land. Plain
    // ping failures now reach the transient sweep, which checks
    // settings and caps before re-arming.
    return "duplicate" in text && ("400" in text || "item" in text)
}

class CacheKeepaliveWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val generation = inputData.getString("generation") ?: return Result.success()
        val sessionId = inputData.getString("sessionId")
        val app = applicationContext as? HarnessApp ?: return Result.success()
        // One attempt only. WorkManager retry is never requested because a
        // failed network call may already have billed.
        runCatching {
            if (sessionId != null) {
                app.container.cacheKeepalive.ping(sessionId, generation)
            } else {
                app.container.cacheKeepalive.pingLegacy(generation)
            }
        }.onFailure { failure ->
            // Cancellation (REPLACE churn, mutex wait) is not a
            // ping failure and must not terminally stop the chat.
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // Never silent: a worker that died before recording a stop
            // left the chat scheduled-and-overdue with no reason.
            runCatching {
                app.container.cacheKeepalive.noteWorkerFailure(
                    sessionId, generation,
                    failure.javaClass.simpleName + ": " +
                        (failure.message?.lineSequence()?.firstOrNull()?.take(80)
                            ?: "unknown"))
            }
        }
        return Result.success()
    }
}
