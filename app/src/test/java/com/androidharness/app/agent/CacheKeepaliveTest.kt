package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.MetaReasoningSummary
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ModelsDev
import com.androidharness.app.llm.OpenAiCompatProvider
import com.androidharness.app.llm.OpenAiResponsesProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderApiKey
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.ProviderKeyPool
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheKeepaliveTest {
    private fun config(
        model: String = "muse-ember-1.1",
        type: ProviderType = ProviderType.OPENAI_COMPAT,
        baseUrl: String = "https://api.meta.ai/v1",
    ) = ProviderConfig("meta", "Meta", type, baseUrl, model)

    // Seam helpers with literal defaults (now = 10_000_000) so each
    // decision/gate case names only what it varies.
    private fun afterPing(
        economics: CacheKeepalivePolicy.Economics,
        measured: Boolean = true,
        hitPercent: Double = 94.9,
        idleGapMinutes: Int = 15,
        evidence: CacheKeepalivePolicy.Evidence = CacheKeepalivePolicy.Evidence(),
        provenSurvivalMinutesBefore: Int = 0,
        pingsSentAfter: Int = 2,
        maxPingsSetting: Int = 24,
        startedAt: Long = 10_000_000L - 30 * 60_000L,
        now: Long = 10_000_000L,
        totalCostUsdAfter: Double = 0.0,
        lastCostUsd: Double = 0.0,
        nextIntervalMinutes: Int = 15,
        fullHitStreak: Int = 0,
        priorRepopulations: Int = 0,
        priorBudgetBaselineUsd: Double = 0.0,
        priorProtectionEndsAt: Long = 0L,
        priorProtectionPingsRemaining: Int = 0,
        globalEntries: List<Pair<Long, Double>> = emptyList(),
        pingDetail: String = "ping detail",
        priorProtectionGraduated: Boolean = false,
    ): KeepaliveAfterPingDecision = keepaliveAfterPingDecision(
        measured, hitPercent, idleGapMinutes, evidence,
        provenSurvivalMinutesBefore, pingsSentAfter, maxPingsSetting,
        startedAt, now, totalCostUsdAfter, lastCostUsd, economics,
        nextIntervalMinutes, fullHitStreak, priorRepopulations,
        priorBudgetBaselineUsd, priorProtectionEndsAt,
        priorProtectionPingsRemaining, globalEntries, pingDetail,
        priorProtectionGraduated = priorProtectionGraduated)

    private fun preFire(
        economics: CacheKeepalivePolicy.Economics?,
        pingsSent: Int = 1,
        maxPings: Int = 24,
        startedAt: Long = 10_000_000L - 30 * 60_000L,
        now: Long = 10_000_000L,
        totalCostUsd: Double = 0.0,
        budgetBaselineUsd: Double = 0.0,
        lastPingCostUsd: Double = 0.0,
        spacingMinutes: Int = 15,
        fullHitStreak: Int = 1,
        evidence: CacheKeepalivePolicy.Evidence = CacheKeepalivePolicy.Evidence(),
        idleGapMinutes: Int = 15,
        repopulations: Int = 0,
        protectionEndsAt: Long = 0L,
        protectionPingsRemaining: Int = 0,
        appVersionChanged: Boolean = false,
        trailingHitPercent: Double = 0.0,
        protectionGraduated: Boolean = false,
    ): String? = keepalivePreFireGateReason(
        economics, pingsSent, maxPings, startedAt, now, totalCostUsd,
        budgetBaselineUsd, lastPingCostUsd, spacingMinutes, fullHitStreak,
        evidence, idleGapMinutes, repopulations, protectionEndsAt,
        protectionPingsRemaining, appVersionChanged,
        trailingHitPercent = trailingHitPercent,
        protectionGraduated = protectionGraduated)

    @Test
    fun `economics gates to large Meta Ember 1_1 family only`() {
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183)
        assertTrue(economics != null)
        assertEquals(0.001700622, economics!!.cachedPingCostUsd, 0.0000001)
        // Cold extra / cached ping is exactly 34 at Ember prices
        // (0.068 / 0.002 per 1M), at every prefix size.
        assertEquals(34.0, economics.breakEvenPings, 1e-9)
        assertNull(CacheKeepalivePolicy.economics("muse-ember-1.1", 99_999))
        assertNull(CacheKeepalivePolicy.economics("muse-spark-1.3", 850_183))
        assertNull(CacheKeepalivePolicy.economics("muse-wonder-1.0", 850_183))
        assertNull(CacheKeepalivePolicy.economics("unknown-model", 850_183))
        // Alias/version tolerant family match: provider prefix,
        // dated suffix, and separator variants qualify and price
        // at canonical 1.1 rates; 1.10 / 1.0 / spark never do.
        for (alias in listOf(
            "muse-ember-1.1", "meta/muse-ember-1.1",
            "muse-ember-1.1-20261201", "ember_1.1",
        )) {
            assertTrue(alias, CacheKeepalivePolicy.isEmber11Family(alias))
            val aliasEconomics = CacheKeepalivePolicy.economics(alias, 850_183)
            assertTrue(alias, aliasEconomics != null)
            assertEquals(alias, economics.cachedPingCostUsd,
                aliasEconomics!!.cachedPingCostUsd, 1e-12)
            assertTrue(alias, CacheKeepalivePolicy.eligible(
                config(model = alias), 850_183))
        }
        for (other in listOf(
            "muse-ember-1.10", "muse-ember-1.0", "muse-spark-1.3",
            "ember-1.10", "muse-ember-11", "",
        )) {
            assertFalse(other, CacheKeepalivePolicy.isEmber11Family(other))
            assertNull(other, CacheKeepalivePolicy.economics(other, 850_183))
        }
        assertTrue(CacheKeepalivePolicy.eligible(config(), 850_183))
        assertFalse(CacheKeepalivePolicy.eligible(config(baseUrl = "https://api.meta.ai.evil.example/v1"), 850_183))
        assertFalse(CacheKeepalivePolicy.eligible(config(type = ProviderType.ANTHROPIC), 850_183))
    }

    @Test
    fun `interval ping duration and cost caps are bounded`() {
        assertEquals(15, CacheKeepalivePolicy.intervalMinutes(31))
        assertEquals(10, CacheKeepalivePolicy.intervalMinutes(10))
        assertEquals(25, CacheKeepalivePolicy.intervalMinutes(25))
        assertEquals(30, CacheKeepalivePolicy.intervalMinutes(30))
        // Stored 10/15/25/invalid are auto and start dense at 15;
        // a stored 25 no longer means 25. Valid >=30 is the sparse
        // opt-out and is kept exactly.
        assertEquals(15, CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        assertEquals(15, CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES)
        assertEquals(120, CacheKeepalivePolicy.DENSE_PHASE_MINUTES)
        assertEquals(10, CacheKeepalivePolicy.DENSE_FALLBACK_MINUTES)
        assertEquals(30, CacheKeepalivePolicy.USER_SPARSE_MIN_MINUTES)
        assertEquals(8, CacheKeepalivePolicy.PROTECT_MAX_PINGS)
        assertEquals(1, CacheKeepalivePolicy.MAX_REPOPULATIONS_PER_IDLE)
        assertEquals(2L * 60L * 60L * 1_000L,
            CacheKeepalivePolicy.PROTECTION_WINDOW_MS)
        for (stored in listOf(10, 15, 25, 31, 0)) {
            assertEquals("$stored auto", 15,
                CacheKeepalivePolicy.startingIntervalMinutes(stored))
        }
        for (stored in listOf(30, 45, 60)) {
            assertEquals("$stored sparse", stored,
                CacheKeepalivePolicy.startingIntervalMinutes(stored))
        }
        assertEquals(24, CacheKeepalivePolicy.maxPings(99))
        assertTrue(CacheKeepalivePolicy.shouldContinue(11, 12, 0L, 1_000L, 0.02, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(12, 12, 0L, 1_000L, 0.02, 0.002))
        // A ping landing exactly on the 30 hour boundary is inside
        // the duration cap; one millisecond past it is not. The
        // global spend window stays a rolling 10 hours: lengthening
        // one idle period must not ration the global cap over 30h.
        assertEquals(30L * 60L * 60L * 1_000L, CacheKeepalivePolicy.MAX_DURATION_MS)
        assertEquals(10L * 60L * 60L * 1_000L, CacheKeepalivePolicy.GLOBAL_SPEND_WINDOW_MS)
        assertTrue(CacheKeepalivePolicy.shouldContinue(35, 36, 0L, CacheKeepalivePolicy.MAX_DURATION_MS, 0.0, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(1, 12, 0L, CacheKeepalivePolicy.MAX_DURATION_MS + 1, 0.0, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(1, 12, 0L, 1_000L, 0.049, 0.002))
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183)!!
        // Base fraction: 50 percent of the cold-miss extra at
        // 850k: $0.0289. Tranche fractions are pinned separately.
        assertEquals(0.0289, CacheKeepalivePolicy.maxTotalCostUsd(economics), 0.0002)
        assertEquals(95.0, CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT, 0.0)
    }

    @Test
    fun `tiny tail rides after exact stable prefix and final assistant`() {
        val captured = listOf(
            ChatMessage(Role.USER, "first", id = "u1"),
            ChatMessage(Role.USER, "volatile", ephemeral = true),
        )
        val out = cacheKeepaliveMessages(
            captured,
            listOf(ChatMessage(Role.ASSISTANT, "final", id = "a1")),
        )
        assertEquals(listOf("first", "final", "Cache keepalive. Reply OK. Do not call tools."), out.map { it.text })
        assertTrue(out.last().ephemeral)
        assertEquals(captured.size, 2)
    }

    @Test
    fun `keepalive options keep main routing key but record keepalive class`() {
        val captured = RequestOptions(
            cacheClass = "main", maxOutputTokens = 32_768, thinking = ThinkingLevel.MAX,
            metaReasoningSummary = MetaReasoningSummary.DETAILED, temperature = 0.2,
            metaCacheRetention24h = false, debugGroup = "main-turn", debugAttempt = 3, debugKeySlot = 0,
            forceThinkingOff = true,
            customReasoning = mapOf("k" to CustomReasoningConfig(listOf("low", "max"))),
            customThinkingLevels = mapOf("k" to "max"),
        )
        val options = cacheKeepaliveOptions(captured, keySlot = 2)
        assertEquals("keepalive", options.cacheClass)
        assertEquals("main", options.cacheRoutingClass)
        // Params parity: thinking, summary, force-off flag, and
        // custom reasoning mappings replay the captured main turn
        // exactly; only maxOutputTokens differs (16, bounding
        // output cost even at thinking Max).
        assertEquals(16, options.maxOutputTokens)
        assertEquals(16, CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS)
        assertEquals(ThinkingLevel.MAX, options.thinking)
        assertEquals(captured.thinking, options.thinking)
        assertTrue(options.forceThinkingOff)
        assertEquals(captured.customReasoning, options.customReasoning)
        assertEquals(captured.customThinkingLevels, options.customThinkingLevels)
        assertEquals(MetaReasoningSummary.DETAILED, options.metaReasoningSummary)
        assertEquals(captured.metaReasoningSummary, options.metaReasoningSummary)
        assertEquals(0.2, options.temperature!!, 0.0)
        assertTrue(options.metaCacheRetention24h)
        assertNull(options.debugGroup)
        assertEquals(1, options.debugAttempt)
        assertEquals(2, options.debugKeySlot)
        assertEquals("keepalive", CacheDiagnostics(cacheClass = options.cacheClass).sanitized().cacheClass)
        // A captured routing pin is preserved, not re-derived from the class.
        assertEquals("code", cacheKeepaliveOptions(captured.copy(cacheRoutingClass = "code")).cacheRoutingClass)
    }

    @Test
    fun `base budget buys 16 pings covering 630 idle minutes at any size`() {
        // Scale invariance: cold extra / cached ping = 34 exactly
        // at every prefix size, so the 50 percent base budget buys
        // 16 full-hit pings once output is reserved. Dense 15m
        // spacing to 120m, then the 20/25/30/45/60/90/120 ladder,
        // lands the 16th at 630m. This is base-fraction fixture
        // arithmetic; the idle-tranche fractions that gate each
        // decision point are pinned in the budget-fraction test.
        for (tokens in listOf(100_000, 365_854, 400_000, 443_820, 850_183, 900_000)) {
            val economics = CacheKeepalivePolicy.economics(
                "muse-ember-1.1", tokens, finalTurnBoundTokens = 0)!!
            val budget = CacheKeepalivePolicy.maxTotalCostUsd(economics)
            assertEquals(economics.coldMissExtraUsd * 0.50, budget, 1e-12)
            var spent = 0.0
            var lastCost = 0.0
            var pings = 0
            while (CacheKeepalivePolicy.shouldContinue(
                    pings, 24, 0L, CacheKeepalivePolicy.backoffCoverageMinutes(10, pings + 1) * 60_000L,
                    spent, CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost), budget)) {
                lastCost = economics.cachedPingCostUsd + economics.maxOutputCostUsd
                spent += lastCost
                pings++
            }
            assertEquals("$tokens pings", 16, pings)
            assertEquals(420, CacheKeepalivePolicy.backoffCoverageMinutes(10, pings))
            assertTrue(spent <= budget + 1e-12)
        }
        // 400k fixture, output priced at the 16-token ping cap:
        // 16 x 0.35/1M = 0.0000056, cold ping input 400,128 x
        // 0.07/1M plus that output.
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, finalTurnBoundTokens = 128)!!
        assertEquals(0.00080026, economics.cachedPingCostUsd, 1e-8)
        assertEquals(0.02720870, economics.coldMissExtraUsd, 1e-8)
        assertEquals(0.0000056, economics.maxOutputCostUsd, 1e-12)
        assertEquals(0.02801456, economics.coldPingCostUsd, 1e-8)
        // Accepted tail risk, named: 16 cached pings then an
        // eviction cold ping totals ~1.53x the extra. Bounding that
        // worst case collapsed coverage to one ping and lost more
        // in expectation; the 50 percent budget is the compromise.
        val tailTotal = 16 * economics.cachedPingCostUsd + economics.coldPingCostUsd
        assertTrue(tailTotal > economics.coldMissExtraUsd * 1.5)
        assertTrue(tailTotal < economics.coldMissExtraUsd * 1.6)
    }

    @Test
    fun `telemetry row is compact and sanitized by construction`() {
        assertEquals(
            "event=ping idleSinceLastTouchMin=30 prefixTokens=400000 " +
                "cachedTokens=399000 outputTokens=1 intervalMin=30 appVersionChanged=0",
            keepaliveTelemetryRow("ping", 30, 400_000, 399_000, 1, 30, false))
        assertEquals(
            "event=return idleSinceLastTouchMin=604 prefixTokens=365854 " +
                "cachedTokens=0 outputTokens=1200 intervalMin=0 appVersionChanged=1",
            keepaliveTelemetryRow("return", 604, 365_854, 0, 1_200, 0, true))
        // Unknown events and negatives cannot inject free text.
        val row = keepaliveTelemetryRow("session-secret", -5, -1, -1, -1, -1, false)
        assertTrue(row, row.startsWith("event=ping idleSinceLastTouchMin=0"))
        assertFalse(row.contains("secret"))
        // Stop rows carry hit, cost, and the bounded stop token;
        // a hostile reason cannot inject fields or free text.
        assertEquals(
            "event=stop idleSinceLastTouchMin=187 prefixTokens=456460 " +
                "cachedTokens=0 outputTokens=0 intervalMin=30 appVersionChanged=1 " +
                "hitPercent=0.0 costUsd=0.032000 " +
                "stopReason=cacheHadEvictedPingRepopulatedIt",
            keepaliveTelemetryRow(
                "stop", 187, 456_460, 0, 0, 30, true,
                hitPercent = 0.0, costUsd = 0.032,
                stopReason = "cache had evicted, ping repopulated it"))
        val hostile = keepaliveTelemetryRow(
            "stop", 10, 100, 50, 0, 30, false,
            hitPercent = Double.NaN, costUsd = Double.POSITIVE_INFINITY,
            stopReason = "x;appVersionChanged=1 session-secret")
        assertFalse(hostile, hostile.contains("secret"))
        assertFalse(hostile, hostile.contains("hitPercent"))
        assertFalse(hostile, hostile.contains("costUsd"))
        assertTrue(hostile, hostile.endsWith("stopReason=xAppversionchanged1SessionSecret"))
        // Identity allowlist carries the return telemetry fields.
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "telemetryEvent=return;idleSinceLastTouchMin=604;appVersionChanged=1")!!
        assertTrue(identity, identity.contains("telemetryEvent=return"))
        assertTrue(identity, identity.contains("idleSinceLastTouchMin=604"))
        assertTrue(identity, identity.contains("appVersionChanged=1"))
        // The scheduling build persists so a post-update ping can
        // report appVersionChanged truthfully; legacy records load 0.
        val record = KeepaliveRecord(sessionId = "s", appVersionCode = 118)
        assertEquals(118, KeepaliveRecord.fromJson(record.toJson())!!.appVersionCode)
        val legacy = record.toJson().apply { remove("appVersionCode") }
        assertEquals(0, KeepaliveRecord.fromJson(legacy)!!.appVersionCode)
    }

    @Test
    fun `stop reason token keeps full provider message and redacts secrets`() {
        // Device stop was cut at 48 chars mid-word
        // ("...ErrorCodeNullMessageM"); the full sentence now
        // camelizes verbatim past that bound.
        val token = keepaliveStopReasonToken(
            "ping failed, not retried: HTTP 400 error code null " +
                "message the model returned an empty response body " +
                "with no usage and no finish reason")
        assertEquals(
            "pingFailedNotRetriedHttp400ErrorCodeNullMessage" +
                "TheModelReturnedAnEmptyResponseBodyWithNoUsage" +
                "AndNoFinishReason",
            token)
        assertTrue(token.length > 48)
        // And it round-trips the identity sanitizer verbatim.
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "keepalivePriorStop=$token")!!
        assertEquals("keepalivePriorStop=$token", identity)
        // Secrets, URLs, and opaque ids redact before camelizing;
        // the rest of the reason survives, single-line.
        val redacted = keepaliveStopReasonToken(
            "ping failed HTTP 401 message bad key " +
                "sk-1234567890abcdef1234567890 at " +
                "https://api.example.com/v1?id=1234567890abcdef " +
                "bearer abcdef1234567890abcdef1234567890abcdef12 retry")
        assertFalse(redacted, redacted.contains("1234567890"))
        assertFalse(redacted, redacted.lowercase().contains("sk"))
        assertFalse(redacted, redacted.contains("example"))
        assertTrue(redacted, redacted.contains("Redacted"))
        assertTrue(redacted, redacted.endsWith("Retry"))
        assertFalse(redacted.contains("\n"))
        assertFalse(redacted.contains(" "))
    }

    @Test
    fun `key identity is recorded by stable id and reused exactly`() {
        val pool = ProviderKeyPool(listOf(
            ProviderApiKey(id = "off", value = "sk-off", enabled = false),
            ProviderApiKey(id = "first", value = "sk-first"),
            ProviderApiKey(id = "second", value = "sk-second"),
        ))
        // Slot counts enabled keys only, matching rotation numbering.
        assertEquals(KeepaliveKeyIdentity("second", 1), keepaliveKeyIdentity(pool, "sk-second"))
        assertEquals(KeepaliveKeyIdentity("first", 0), keepaliveKeyIdentity(pool, "sk-first"))
        assertNull(keepaliveKeyIdentity(pool, "sk-off"))
        assertNull(keepaliveKeyIdentity(pool, "sk-unknown"))
        assertNull(keepaliveKeyIdentity(pool, ""))
        // Successful failover key resolves by id even when the starter differs.
        assertEquals(KeepaliveKeyIdentity("second", 1), keepaliveKeyIdentityById(pool, "second"))
        assertNull(keepaliveKeyIdentityById(pool, "off"))
        assertNull(keepaliveKeyIdentityById(pool, null))
        // Reuse by id, not by first enabled key; a reorder restamps the slot.
        assertEquals("sk-second" to 1, keepaliveKeyForReuse(pool, "second", "sk-second"))
        val reordered = ProviderKeyPool(listOf(pool.keys[2], pool.keys[1]))
        assertEquals("sk-second" to 0, keepaliveKeyForReuse(reordered, "second", "sk-second"))
        // Disabled, replaced value, removed, or unrecorded identity stops.
        val disabled = ProviderKeyPool(listOf(pool.keys[1], pool.keys[2].copy(enabled = false)))
        assertNull(keepaliveKeyForReuse(disabled, "second", "sk-second"))
        val replaced = ProviderKeyPool(listOf(pool.keys[1], pool.keys[2].copy(value = "sk-new")))
        assertNull(keepaliveKeyForReuse(replaced, "second", "sk-second"))
        assertNull(keepaliveKeyForReuse(pool, "gone", "sk-second"))
        assertNull(keepaliveKeyForReuse(pool, null, "sk-second"))
        assertNull(keepaliveKeyForReuse(pool, "second", ""))
        // Failover: the starter key in side.apiKey is "sk-first" but the
        // successful key was "second". The recorded hash verifies reuse;
        // comparing against the starter stopped every such keepalive.
        val hash = keepaliveKeyHash("sk-second")
        assertEquals("sk-second" to 1, keepaliveKeyForReuse(pool, "second", "sk-first", hash))
        assertNull(keepaliveKeyForReuse(replaced, "second", "sk-first", hash))
        // Strip level is max(captured, registry), never reset to zero.
        assertEquals(2, cacheKeepaliveOptions(RequestOptions(cacheStrip = 2)).cacheStrip)
        assertEquals(3, cacheKeepaliveOptions(RequestOptions(cacheStrip = 1), registryStrip = 3).cacheStrip)
        assertEquals(1, cacheKeepaliveOptions(RequestOptions(cacheStrip = 1), registryStrip = 0).cacheStrip)
    }

    @Test
    fun `chat body reuses main key tools order retention and safety identifier`() {
        val provider = OpenAiCompatProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
        val tools = listOf(
            ToolSchema("zeta", "z", Json.parseToJsonElement("{}").jsonObject),
            ToolSchema("alpha", "a", Json.parseToJsonElement("{}").jsonObject),
        )
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        val main = provider.buildRequestBody(config(), "system", messages, tools, RequestOptions())
        val keepalive = provider.buildRequestBody(
            config(),
            "system",
            messages + ChatMessage(Role.USER, "Cache keepalive. Reply OK. Do not call tools.", ephemeral = true),
            tools,
            cacheKeepaliveOptions(RequestOptions()),
        )
        assertEquals(main["prompt_cache_key"], keepalive["prompt_cache_key"])
        assertEquals("24h", keepalive["prompt_cache_retention"]!!.jsonPrimitive.content)
        assertEquals(main["safety_identifier"], keepalive["safety_identifier"])
        assertEquals(
            listOf("zeta", "alpha"),
            keepalive["tools"]!!.jsonArray.map {
                it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content
            },
        )
        assertNull(keepalive["tool_choice"])
        // Params parity with the captured default (thinking Off):
        // 16 output tokens, and Off resolves to minimal effort
        // because Ember cannot turn reasoning off ("none" is a
        // 400 and omitting effort inherits the server-side max).
        assertEquals("16", keepalive["max_tokens"]!!.jsonPrimitive.content)
        assertEquals("minimal", keepalive["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `responses ping body pins 16 tokens params parity and tail`() {
        val provider = OpenAiResponsesProvider(OkHttpClient(), ProviderFactory.json)
        val meta = config(type = ProviderType.OPENAI_RESPONSES)
        val tools = listOf(
            ToolSchema("zeta", "z", Json.parseToJsonElement("{}").jsonObject),
            ToolSchema("alpha", "a", Json.parseToJsonElement("{}").jsonObject),
        )
        val messages = listOf(ChatMessage(Role.USER, "hi"))
        val captured = RequestOptions(
            maxOutputTokens = 32_768, thinking = ThinkingLevel.MAX,
            metaReasoningSummary = MetaReasoningSummary.DETAILED,
        )
        val main = provider.buildRequestBody(meta, "system", messages, tools, captured)
        val keepalive = provider.buildRequestBody(
            meta,
            "system",
            messages + ChatMessage(
                Role.USER, "Cache keepalive. Reply OK. Do not call tools.",
                ephemeral = true),
            tools,
            cacheKeepaliveOptions(captured),
        )
        // Prefix identity replays exactly: key, retention, safety,
        // tool order, and every input item before the tail.
        assertEquals(main["prompt_cache_key"], keepalive["prompt_cache_key"])
        assertEquals("24h", keepalive["prompt_cache_retention"]!!.jsonPrimitive.content)
        assertEquals(main["safety_identifier"], keepalive["safety_identifier"])
        assertEquals(
            listOf("zeta", "alpha"),
            keepalive["tools"]!!.jsonArray.map {
                it.jsonObject["name"]!!.jsonPrimitive.content
            },
        )
        assertNull(keepalive["tool_choice"])
        val mainInput = main["input"]!!.jsonArray
        val pingInput = keepalive["input"]!!.jsonArray
        assertEquals(mainInput.size + 1, pingInput.size)
        assertEquals(mainInput, pingInput.dropLast(1))
        // Tail shape: one appended user input_text item, nothing else.
        val tail = pingInput.last().jsonObject
        assertEquals("user", tail["role"]!!.jsonPrimitive.content)
        val tailContent = tail["content"]!!.jsonArray
        assertEquals(1, tailContent.size)
        assertEquals(
            "input_text",
            tailContent[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "Cache keepalive. Reply OK. Do not call tools.",
            tailContent[0].jsonObject["text"]!!.jsonPrimitive.content)
        // Params parity: only the output cap differs (16). The
        // reasoning object replays main exactly (Max effort,
        // detailed summary), and the encrypted-content include
        // is retained.
        assertEquals(
            "16", keepalive["max_output_tokens"]!!.jsonPrimitive.content)
        val reasoning = keepalive["reasoning"]!!.jsonObject
        assertEquals(main["reasoning"], keepalive["reasoning"])
        assertEquals("detailed", reasoning["summary"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("reasoning.encrypted_content"),
            keepalive["include"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // Main turn is untouched: detailed summary stays detailed.
        assertEquals(
            "detailed",
            main["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
        assertEquals(MetaReasoningSummary.DETAILED, captured.metaReasoningSummary)
        // paramsHash parity: with the output cap restored to
        // main's, the ping hashes exactly like main, so cache
        // identity cannot split on thinking/summary params.
        val pingOptions = cacheKeepaliveOptions(captured)
        assertEquals(16, pingOptions.maxOutputTokens)
        assertEquals(ThinkingLevel.MAX, pingOptions.thinking)
        assertEquals(MetaReasoningSummary.DETAILED,
            pingOptions.metaReasoningSummary)
        val mainWithRetention = captured.copy(metaCacheRetention24h = true)
        assertEquals(
            PromptCachePolicy.diagnosticHashes(
                meta, mainWithRetention, "system").paramsHash,
            PromptCachePolicy.diagnosticHashes(
                meta,
                pingOptions.copy(
                    maxOutputTokens = mainWithRetention.maxOutputTokens),
                "system").paramsHash)
    }

    @Test
    fun `prefix record verifies reconstruction after restart and rejects rewrites`() {
        val tools = listOf(ToolSchema("shell", "Run", Json.parseToJsonElement("{}").jsonObject))
        val messages = listOf(
            ChatMessage(Role.USER, "goal", id = "u1"),
            ChatMessage(Role.ASSISTANT, "working", id = "a1"),
        )
        val side = SideContext(
            sessionId = "s", turnId = "t", config = config(), apiKey = "key",
            systemPrompt = "frozen system", tools = tools, messages = messages,
            options = RequestOptions(cacheClass = "main", thinking = ThinkingLevel.MAX,
                metaReasoningSummary = MetaReasoningSummary.DETAILED,
                metaCacheRetention24h = true),
            registry = com.androidharness.app.tools.ToolRegistry(emptyList()),
            workspace = com.androidharness.app.workspace.FileFs(java.io.File(".")),
            sandboxOff = false, permissionMode = PermissionMode.CONFIRM_RISKY,
            runContext = null,
        )
        val record = keepalivePrefixRecord(side, chat = false)
        val identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1"
        // Final answer appended after capture still matches.
        assertTrue(keepalivePrefixMatches(record, "frozen system", tools,
            messages + ChatMessage(Role.ASSISTANT, "final", id = "a2"), identity))
        // Rebuilt system, changed tools, or rewritten history stop.
        assertFalse(keepalivePrefixMatches(record, "rebuilt system", tools, messages, identity))
        assertFalse(keepalivePrefixMatches(record, "frozen system", emptyList(), messages, identity))
        assertFalse(keepalivePrefixMatches(record, "frozen system", tools,
            listOf(messages[0].copy(text = "edited"), messages[1]), identity))

        val options = reconstructedKeepaliveOptions(
            sessionId = "s", maxOutputTokens = 32_768, thinking = ThinkingLevel.MAX,
            metaReasoningSummary = MetaReasoningSummary.DETAILED,
            cacheClass = "main", cacheRoutingClass = "main",
            temperature = null, forceThinkingOff = false, cacheStrip = 0)
        val ping = cacheKeepaliveOptions(options, keySlot = 0)
        assertEquals("keepalive", ping.cacheClass)
        assertEquals("main", ping.cacheRoutingClass)
        assertTrue(ping.metaCacheRetention24h)
        // Params parity on reconstruction too: ping keeps the
        // reconstructed Max thinking and detailed summary, only
        // the output cap drops to 16.
        assertEquals(16, ping.maxOutputTokens)
        assertEquals(ThinkingLevel.MAX, ping.thinking)
        assertEquals(MetaReasoningSummary.DETAILED, ping.metaReasoningSummary)
        assertEquals(MetaReasoningSummary.DETAILED, options.metaReasoningSummary)
    }

    @Test
    fun `legacy 113 keepalive record matches exact prefix at 118`() {
        // Device 113->118: keepalive stopped "(tools diverged)" after
        // the update, no ping for 153 minutes, prefix evicted, main
        // request cold at 456,460 tokens. The record's tools/wire
        // hashes were legacy-format (stored key order); the candidate
        // hashes deep-sorted. Same wire bytes must match.
        val tools = listOf(ToolSchema(
            "shell", "Run", Json.parseToJsonElement(
                """{"type":"object","properties":{"zeta":{},"alpha":{}}}"""
            ).jsonObject))
        val messages = listOf(
            ChatMessage(Role.USER, "goal", id = "u1"),
            ChatMessage(Role.ASSISTANT, "working", id = "a1"),
        )
        val identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1"
        val candidate = CachePrefixLogger.snapshot(
            "frozen system", tools, messages, identity)
        assertFalse(candidate.toolsHash == candidate.legacyToolsHash)
        val legacyRecord = KeepalivePrefixRecord(
            systemHash = candidate.systemHash,
            toolsHash = candidate.legacyToolsHash,
            messageHashes = candidate.messageHashes,
            chat = false,
            wireMessageHashes = candidate.legacyWireMessageHashes,
        )
        assertTrue(keepalivePrefixMatches(
            legacyRecord, "frozen system", tools, messages, identity))
        assertEquals("none", keepalivePrefixMismatch(
            legacyRecord, "frozen system", tools, messages, identity))
        // A real tool change still diverges and names tools.
        val changedTools = listOf(tools[0].copy(description = "Changed"))
        assertFalse(keepalivePrefixMatches(
            legacyRecord, "frozen system", changedTools, messages, identity))
        assertEquals("tools", keepalivePrefixMismatch(
            legacyRecord, "frozen system", changedTools, messages, identity))
    }

    @Test
    fun `meta responses summary setting is detailed by default and selectable`() {
        val provider = OpenAiResponsesProvider(OkHttpClient(), ProviderFactory.json)
        val meta = config(type = ProviderType.OPENAI_RESPONSES)
        fun summary(options: RequestOptions) = provider.buildRequestBody(
            meta,
            "system",
            listOf(ChatMessage(Role.USER, "hi")),
            emptyList(),
            options,
        )["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content
        assertEquals("detailed", summary(RequestOptions(thinking = ThinkingLevel.MAX)))
        assertEquals(
            "concise",
            summary(
                RequestOptions(
                    thinking = ThinkingLevel.MAX,
                    metaReasoningSummary = MetaReasoningSummary.CONCISE,
                ),
            ),
        )
        val nonMeta = provider.buildRequestBody(
            config(type = ProviderType.OPENAI_RESPONSES, baseUrl = "https://api.openai.com/v1", model = "gpt-5.6"),
            "system",
            listOf(ChatMessage(Role.USER, "hi")),
            emptyList(),
            RequestOptions(thinking = ThinkingLevel.HIGH),
        )
        assertEquals("auto", nonMeta["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun `next ping is anchored to last activity not restart time`() {
        val last = 1_000_000L
        // Auto (stored 25 or less, or invalid) lands first at 15.
        assertEquals(13 * 60_000L, keepaliveDelayMs(last, 10, last + 2 * 60_000L))
        assertEquals(0L, keepaliveDelayMs(last, 25, last + 15 * 60_000L))
        assertEquals(0L, keepaliveDelayMs(last, 10, last + 60 * 60_000L))
        // Sparse >=30 is kept exact; invalid falls back to 15.
        assertEquals(30 * 60_000L, keepaliveDelayMs(last, 30, last))
        assertEquals(45 * 60_000L, keepaliveDelayMs(last, 45, last))
        assertEquals(15 * 60_000L, keepaliveDelayMs(last, 11, last))
    }

    @Test
    fun `multi chat coverage guarantees most recent then largest within cap`() {
        // Most recent main activity wins a slot even when smallest
        // (the return chat); remaining slots are largest-first.
        val selected = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("small-recent", 150_000, 9_000L),
            KeepaliveCandidate("largest", 900_000, 1_000L),
            KeepaliveCandidate("middle-old", 500_000, 2_000L),
            KeepaliveCandidate("middle-recent", 500_000, 8_000L),
            KeepaliveCandidate("tiny", 100_000, 10_000L),
        ))
        assertEquals(listOf("tiny", "largest", "middle-recent"), selected)
        // The 2026-12-24 shape: a 342k chat used last is covered
        // ahead of three older, larger armed chats.
        val returned = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("old-a", 600_000, 1_000L),
            KeepaliveCandidate("old-b", 550_000, 2_000L),
            KeepaliveCandidate("old-c", 500_000, 3_000L),
            KeepaliveCandidate("return", 342_201, 9_000L),
        ))
        assertEquals(listOf("return", "old-a", "old-b"), returned)
        assertEquals(3, CacheKeepalivePolicy.MAX_COVERED_CHATS)
        assertEquals(0.15, CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD, 0.0)
    }

    @Test
    fun `cold repopulation does not burn global protection cap`() {
        // Ember prices: input 0.07, read 0.002, output 0.35 per M.
        val prices = ModelsDev.CachePrices(0.07, 0.002, null, output = 0.35)
        val now = 100L * 3_600_000L
        // Four first-repopulation cold pings at 500k tokens: full cost
        // ~$0.035 each would exceed the $0.15 global cap and starve
        // cheap hit pings (Dec 30, 2026). Ledger charges only the
        // cached-equivalent ~$0.001 each.
        var entries = emptyList<Pair<Long, Double>>()
        repeat(4) {
            val ledger = CacheKeepalivePolicy.globalLedgerCostUsd(
                prices, 500_000, 0, 16, measured = true, priorRepopulations = 0)
            assertEquals(0.0010056, ledger, 1e-9)
            entries = appendKeepaliveSpend(entries, now, ledger)
        }
        val spent = keepaliveGlobalSpendUsd(entries, now)
        assertTrue(spent + 0.001 <= CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)
        // A cheap hit ping in another chat is not blocked, and retry
        // is now, not deferred to the window slide.
        assertEquals(now, keepaliveGlobalCapRetryAt(entries, now, 0.001, startedAt = now))
        // Hit pings still charge full cost and still block at the cap.
        val hitLedger = CacheKeepalivePolicy.globalLedgerCostUsd(
            prices, 500_000, 500_000, 16, measured = true, priorRepopulations = 0)
        assertEquals(0.0010056, hitLedger, 1e-9)
        var cheap = emptyList<Pair<Long, Double>>()
        repeat(200) { cheap = appendKeepaliveSpend(cheap, now, hitLedger) }
        assertTrue(keepaliveGlobalSpendUsd(cheap, now) >
            CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)
        // Second eviction and unmeasured usage keep the full charge.
        val full = CacheKeepalivePolicy.pingCostUsd(prices, 500_000, 0, 16)
        assertEquals(full, CacheKeepalivePolicy.globalLedgerCostUsd(
            prices, 500_000, 0, 16, measured = true, priorRepopulations = 1), 1e-12)
        assertEquals(full, CacheKeepalivePolicy.globalLedgerCostUsd(
            prices, 500_000, 0, 16, measured = false, priorRepopulations = 0), 1e-12)
        // Partial hit at/above the eviction threshold charges full.
        assertEquals(
            CacheKeepalivePolicy.pingCostUsd(prices, 500_000, 480_000, 16),
            CacheKeepalivePolicy.globalLedgerCostUsd(
                prices, 500_000, 480_000, 16, measured = true,
                priorRepopulations = 0), 1e-12)
    }

    @Test
    fun `overdue queued zero ping chat ages into coverage`() {
        val now = 1_000_000L
        val selected = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("recent", 200_000, now),
            KeepaliveCandidate("large-a", 900_000, 1_000L),
            KeepaliveCandidate("large-b", 800_000, 2_000L),
            KeepaliveCandidate("queued", 300_000, 3_000L, queued = true,
                queuedSince = now - 209 * 60_000L, nextPingAt = now - 60_000L,
                pingsSent = 0),
        ), now = now)
        assertEquals(listOf("recent", "queued", "large-a"), selected)
    }

    @Test
    fun `keepalive recency is last main turn not last ping`() {
        // A chat pinged a minute ago but unused for hours must not
        // outrank the chat the user just used.
        val pinged = KeepaliveRecord(
            sessionId = "pinged", contextTokens = 600_000,
            lastMainAt = 1_000L, lastPingAt = 9_000L, capturedAt = 900L,
        )
        val justUsed = KeepaliveRecord(
            sessionId = "just-used", contextTokens = 342_201,
            lastMainAt = 8_000L, lastPingAt = 0L, capturedAt = 8_000L,
        )
        assertEquals(1_000L, keepaliveCandidate(pinged).lastMainAt)
        val selected = selectKeepaliveSessions(
            listOf(keepaliveCandidate(pinged), keepaliveCandidate(justUsed)),
            maxChats = 1,
        )
        assertEquals(listOf("just-used"), selected)
        // Legacy record without lastMainAt falls back to capture.
        assertEquals(900L, keepaliveCandidate(
            pinged.copy(lastMainAt = 0L)).lastMainAt)
    }

    @Test
    fun `arming follows the warmed prefix not clean completion`() {
        // A main request warmed the prefix: arm whatever the turn
        // outcome was (error/pause/cancel are not inputs here).
        assertTrue(keepaliveShouldArmAfterTurn(586_182, policyBlocked = false))
        assertTrue(keepaliveShouldArmAfterTurn(1, policyBlocked = false))
        // Policy block: a ping would resend blocked history.
        assertFalse(keepaliveShouldArmAfterTurn(586_182, policyBlocked = true))
        // No main usage: nothing warmed, nothing to hold.
        assertFalse(keepaliveShouldArmAfterTurn(0, policyBlocked = false))
        assertFalse(keepaliveShouldArmAfterTurn(-1, policyBlocked = false))
    }

    @Test
    fun `run manager arms synchronously after any warmed turn`() {
        // Source pin: arming must not be gated on clean completion
        // or fire-and-forget, both of which left the most recent
        // chat with no keepalive record at all.
        val source = java.io.File(
            "src/main/java/com/androidharness/app/agent/RunManager.kt",
        ).takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/RunManager.kt",
            ).readText()
        assertTrue(source.contains("keepaliveShouldArmAfterTurn("))
        assertFalse(source.contains(
            "if (completed && !cancelled && lastMainInputTokens > 0)"))
        val arm = source.indexOf("keepaliveShouldArmAfterTurn(")
        val block = source.substring(arm, (arm + 600).coerceAtMost(source.length))
        assertFalse(block.contains("appScope.launch"))
        assertTrue(block.contains("schedule(sid, actualConfig, lastMainInputTokens)"))
    }

    @Test
    fun `global cap reserves expected ping cost not cold worst case`() {
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 443_820, 128)!!
        // Expected-cost reserve: cached price, or last ping actual.
        assertEquals(
            CacheKeepalivePolicy.nextPingReserveUsd(economics, 0.0),
            CacheKeepalivePolicy.globalReserveUsd(economics, lastPingCostUsd = 0.0),
            1e-12)
        assertTrue(
            CacheKeepalivePolicy.globalReserveUsd(economics, 0.0) <
                economics.coldPingCostUsd)
        // A cold repopulation never reserves cold again: the
        // last-cost reserve caps at the 95%-hit price (cached +
        // 5 percent of the cold extra + output), for both the
        // per-chat and the global reserve.
        val thresholdCost = economics.cachedPingCostUsd +
            0.05 * economics.coldMissExtraUsd + economics.maxOutputCostUsd
        assertEquals(thresholdCost,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, 0.20), 1e-12)
        assertEquals(thresholdCost,
            CacheKeepalivePolicy.globalReserveUsd(economics, lastPingCostUsd = 0.20),
            1e-12)
        assertTrue(thresholdCost < economics.coldPingCostUsd)
        // Window nearly spent: the expected reserve still stops the
        // ping; actual spend lands in the ledger after every ping.
        val globalSpent = CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD - 0.0005
        assertTrue(globalSpent +
            CacheKeepalivePolicy.globalReserveUsd(economics, 0.0) >
            CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)
    }

    @Test
    fun `ping persists final state once and commits snapshot only on success`() {
        // Source-shape pin (same pattern as ManifestSecurityTest):
        // the manager needs Android/WorkManager to run live, so pin
        // the ordering that caused the bug. Stop conditions are
        // evaluated before the single record write, and the
        // keepalive snapshot commits after the failure check.
        val source = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .takeIf { it.isFile }
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
        val text = source.readText()
        val stopEval = text.indexOf("val decision = keepaliveAfterPingDecision(")
        val stopDetail = text.indexOf("val stopDetail = decision.stopDetail", stopEval)
        val recordWrite = text.indexOf("updateRecord(record, onlyIfGeneration = true)", stopEval)
        assertTrue(stopEval >= 0 && stopDetail > stopEval && recordWrite > stopDetail)
        assertFalse(text.contains("state = \"scheduled\",\n            pingsSent"))
        val failureCheck = text.indexOf("if (failure != null || observed == null)")
        val commit = text.indexOf("CachePrefixLogger.commit(pending)")
        assertTrue(failureCheck >= 0 && commit > failureCheck)
        assertEquals(1, text.split("CachePrefixLogger.commit(pending)").size - 1)
    }

    @Test
    fun `durable record state survives process recreation shape`() {
        val record = KeepaliveRecord(
            sessionId = "session", generation = "generation", state = "scheduled",
            model = "muse-ember-1.1", providerId = "meta",
            baseUrl = "https://api.meta.ai/v1", protocol = "OPENAI_COMPAT",
            keyId = "key-one", keySlot = 1, keyHash = "hash",
            exactOptions = true, chat = true, systemHash = "system",
            toolsHash = "tools", messageHashes = "a,b", wireMessageHashes = "c,d",
            capturedAt = 1_000L, lastMainAt = 2_000L, startedAt = 2_000L,
            contextTokens = 489_137, pingsSent = 4, lastPingAt = 3_000L,
            lastInputTokens = 489_137, lastCachedTokens = 489_137,
            lastCostUsd = 0.0011, totalCostUsd = 0.0044, nextPingAt = 603_000L,
            detail = "waiting for idle interval",
        )
        val restored = record.copy()
        assertEquals(record, restored)
        assertEquals("scheduled", restored.state)
        assertEquals(603_000L, restored.nextPingAt)
        assertEquals("c,d", restored.wireMessageHashes)
        assertEquals(100.0, restored.status().lastHitPercent, 0.0)
    }

    @Test
    fun `duplicate item ping dedupes retries once and schedule continues`() {
        val failure = "HTTP 400 Duplicate item found with id rs_secret123. " +
            "Remove duplicate items from your input and try again"
        assertTrue(shouldRetryKeepaliveDuplicate(failure, attempt = 1))
        assertFalse(shouldRetryKeepaliveDuplicate(failure, attempt = 2))
        assertFalse(shouldRetryKeepaliveDuplicate("HTTP 500 boom", attempt = 1))
        val detail = keepalivePingDetail(
            ping = 1, idleMinutes = 10, hitPercent = 99.0,
            dedupedCount = 1, recovered = true)
        assertTrue(detail.contains("deduped 1 duplicate item(s)"))
        assertTrue(detail.contains("retry recovered"))
        assertFalse(detail.contains("rs_secret123"))
        // Recovered ping still schedules the next one within caps.
        assertTrue(CacheKeepalivePolicy.shouldContinue(
            pingsSent = 1, maxPings = 36, startedAt = 0L, now = 600_000L,
            spentUsd = 0.0011, nextPingCostUsd = 0.0011))
    }

    @Test
    fun `keepalive failure detail redacts raw item id`() {
        val detail = keepaliveFailureDetail(
            "HTTP 400 Duplicate item found with id rs_secret123", 1, recovered = true)
        assertFalse(detail.contains("rs_secret123"))
        assertTrue(detail.contains("[item id]"))
        assertTrue(detail.contains("deduped 1"))
    }

    @Test
    fun `ineligibility reason names the exact gate`() {
        // 0 pings in 46 idle minutes must be explainable: every gate
        // names itself instead of collapsing into "not eligible".
        assertNull(CacheKeepalivePolicy.ineligibilityReason(config(), 850_183))
        assertTrue(CacheKeepalivePolicy.ineligibilityReason(
            config(baseUrl = "https://api.meta.ai.evil.example/v1"), 850_183)!!
            .contains("exact Meta endpoint"))
        assertTrue(CacheKeepalivePolicy.ineligibilityReason(
            config(type = ProviderType.ANTHROPIC), 850_183)!!
            .contains("protocol ANTHROPIC"))
        assertTrue(CacheKeepalivePolicy.ineligibilityReason(
            config(model = "muse-spark-1.3"), 850_183)!!
            .contains("muse-ember-1.1 family only"))
        assertTrue(CacheKeepalivePolicy.ineligibilityReason(config(), 99_999)!!
            .contains("below the 100000 token"))
        // eligible() and the reason never disagree.
        assertNull(CacheKeepalivePolicy.ineligibilityReason(
            config(model = "meta/muse-ember-1.1-20261201"), 850_183))
        for (candidate in listOf(
            config(), config(model = "muse-wonder-1.0"),
            config(model = "ember_1.1"), config(model = "muse-ember-1.10"),
            config(baseUrl = "https://example.invalid/v1"),
            config(type = ProviderType.OPENAI_RESPONSES),
        )) {
            assertEquals(
                CacheKeepalivePolicy.eligible(candidate, 850_183),
                CacheKeepalivePolicy.ineligibilityReason(candidate, 850_183) == null)
        }
    }

    @Test
    fun `cap reason names which cap stopped the idle period`() {
        assertNull(CacheKeepalivePolicy.shouldContinueReason(
            1, 12, 0L, 1_000L, 0.0, 0.002))
        assertTrue(CacheKeepalivePolicy.shouldContinueReason(
            12, 12, 0L, 1_000L, 0.0, 0.002)!!.contains("max pings cap"))
        assertTrue(CacheKeepalivePolicy.shouldContinueReason(
            1, 12, 0L, CacheKeepalivePolicy.MAX_DURATION_MS + 1, 0.0, 0.002)!!
            .contains("duration cap"))
        assertTrue(CacheKeepalivePolicy.shouldContinueReason(
            1, 12, 0L, 1_000L, 0.049, 0.002)!!.contains("budget"))
        // Structured identity naming: exact cap, never a merged
        // duration-or-cost label (device read
        // keepalivePriorStop=pingDurationOrCostCapReached when the
        // cached-spend budget was the binding limit).
        assertEquals("cachedSpendBudget", keepaliveStopCap(
            CacheKeepalivePolicy.shouldContinueReason(
                26, 36, 0L, 263 * 60_000L, 0.0182, 0.0007,
                maxTotalCostUsd = 0.0188)!!))
        assertEquals("durationCap", keepaliveStopCap(
            CacheKeepalivePolicy.shouldContinueReason(
                1, 36, 0L, CacheKeepalivePolicy.MAX_DURATION_MS + 1, 0.0, 0.002)!!))
        assertEquals("maxPingsCap", keepaliveStopCap(
            CacheKeepalivePolicy.shouldContinueReason(
                36, 36, 0L, 1_000L, 0.0, 0.002)!!))
        // Legacy hard-cap detail from the one-ping build still names.
        assertEquals("hardCostCap", keepaliveStopCap(
            "keepalive hard cost cap reached (cold-ping reserve)"))
        assertEquals("globalCostCap",
            keepaliveStopCap("global keepalive cost cap reached"))
        assertEquals("none", keepaliveStopCap("new user turn"))
        // Identity allowlist carries the structured cap and backoff state.
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "keepaliveStopCap=cachedSpendBudget;keepaliveStoppedAgeMin=341;" +
                "keepaliveIntervalMin=30;keepaliveFullHitStreak=26")!!
        assertTrue(identity, identity.contains("keepaliveStopCap=cachedSpendBudget"))
        assertTrue(identity, identity.contains("keepaliveStoppedAgeMin=341"))
        assertTrue(identity, identity.contains("keepaliveIntervalMin=30"))
        assertTrue(identity, identity.contains("keepaliveFullHitStreak=26"))
    }

    @Test
    fun `dense interval is fixed 15 through the dense phase then ladders`() {
        // Auto (stored 10/15/25): fixed dense 15m while idle
        // elapsed is under 120m, whatever the streak, then the
        // ladder. backoffIntervalMinutes maps streak to dense
        // elapsed, so streaks 0..7 stay 15 and 8 enters the ladder.
        for (base in listOf(10, 15, 25)) {
            for (streak in 0..7) {
                assertEquals("$base streak $streak", 15,
                    CacheKeepalivePolicy.backoffIntervalMinutes(base, streak))
            }
            assertEquals(20, CacheKeepalivePolicy.backoffIntervalMinutes(base, 8))
            assertEquals(45, CacheKeepalivePolicy.backoffIntervalMinutes(base, 26))
        }
        // Sparse >=30 never stretches or shortens.
        assertEquals(30, CacheKeepalivePolicy.backoffIntervalMinutes(30, 0))
        assertEquals(45, CacheKeepalivePolicy.backoffIntervalMinutes(45, 26))
        assertEquals(60, CacheKeepalivePolicy.backoffIntervalMinutes(60, 26))
        // Streak: full hits accumulate, a partial or miss resets to
        // the start interval. The tiny uncached ping tail still
        // counts as full.
        var streak = 0
        repeat(6) {
            streak = CacheKeepalivePolicy.nextFullHitStreak(streak, 365_854, 365_854)
        }
        assertEquals(6, streak)
        assertEquals(15, CacheKeepalivePolicy.backoffIntervalMinutes(10, streak))
        assertEquals(7, CacheKeepalivePolicy.nextFullHitStreak(streak, 365_000, 365_854))
        assertEquals(0, CacheKeepalivePolicy.nextFullHitStreak(streak, 300_000, 365_854))
        assertEquals(0, CacheKeepalivePolicy.nextFullHitStreak(streak, 0, 365_854))
        assertEquals(15, CacheKeepalivePolicy.backoffIntervalMinutes(10, 0))
        // Coverage arithmetic: 8 dense pings land last at 120m,
        // the 16-ping base budget last at 630m, a 17th at 750m.
        assertEquals(120, CacheKeepalivePolicy.backoffCoverageMinutes(10, 8))
        assertEquals(420, CacheKeepalivePolicy.backoffCoverageMinutes(10, 16))
        assertEquals(465, CacheKeepalivePolicy.backoffCoverageMinutes(10, 17))
        assertEquals(15, CacheKeepalivePolicy.backoffCoverageMinutes(10, 1))
        assertEquals(30, CacheKeepalivePolicy.backoffCoverageMinutes(10, 2))
        assertEquals(60, CacheKeepalivePolicy.backoffCoverageMinutes(60, 1))
        // Ping detail names the stretched interval and why.
        val detail = keepalivePingDetail(
            ping = 11, idleMinutes = 30, hitPercent = 100.0,
            dedupedCount = 0, recovered = false,
            nextIntervalMinutes = 30, baseIntervalMinutes = 15,
            fullHitStreak = 10)
        assertTrue(detail, detail.contains("next ping in 30m"))
        assertTrue(detail, detail.contains("backoff after 10 consecutive full hits"))
    }

    @Test
    fun `backoff state persists in the durable record`() {
        val record = KeepaliveRecord(
            sessionId = "s", state = "scheduled", pingsSent = 26,
            consecutiveFullHits = 26, currentIntervalMinutes = 30,
            stoppedAt = 123_456L,
            repopulations = 1, budgetBaselineUsd = 0.029,
            protectionEndsAt = 7_323_456L, protectionPingsRemaining = 7,
            lastPingRepopulated = true, lastScheduledGapMin = 15,
            lastActualGapMin = 16, capFraction = 0.25,
        )
        val restored = KeepaliveRecord.fromJson(record.toJson())!!
        assertEquals(26, restored.consecutiveFullHits)
        assertEquals(30, restored.currentIntervalMinutes)
        assertEquals(123_456L, restored.stoppedAt)
        assertEquals(1, restored.repopulations)
        assertEquals(0.029, restored.budgetBaselineUsd, 1e-12)
        assertEquals(7_323_456L, restored.protectionEndsAt)
        assertEquals(7, restored.protectionPingsRemaining)
        assertTrue(restored.lastPingRepopulated)
        assertEquals(15, restored.lastScheduledGapMin)
        assertEquals(16, restored.lastActualGapMin)
        assertEquals(0.25, restored.capFraction, 0.0)
        // Legacy records predate backoff: base interval, no streak.
        val legacy = record.toJson().apply {
            remove("consecutiveFullHits")
            remove("currentIntervalMinutes")
            remove("stoppedAt")
            remove("repopulations")
            remove("budgetBaselineUsd")
            remove("protectionEndsAt")
            remove("protectionPingsRemaining")
            remove("lastPingRepopulated")
            remove("lastScheduledGapMin")
            remove("lastActualGapMin")
            remove("capFraction")
        }
        val fromLegacy = KeepaliveRecord.fromJson(legacy)!!
        assertEquals(0, fromLegacy.consecutiveFullHits)
        assertEquals(0, fromLegacy.currentIntervalMinutes)
        assertEquals(0L, fromLegacy.stoppedAt)
        assertEquals(0, fromLegacy.repopulations)
        assertEquals(0.0, fromLegacy.budgetBaselineUsd, 0.0)
        assertEquals(0L, fromLegacy.protectionEndsAt)
        assertEquals(0, fromLegacy.protectionPingsRemaining)
        assertFalse(fromLegacy.lastPingRepopulated)
        assertEquals(-1, fromLegacy.lastScheduledGapMin)
        assertEquals(-1, fromLegacy.lastActualGapMin)
        assertEquals(0.0, fromLegacy.capFraction, 0.0)
    }

    @Test
    fun `new turn stop preserves why the idle period did not ping`() {
        val now = 100 * 60_000L
        // Gate-stopped idle period: the gate reason survives the
        // overwriting new-user-turn stop instead of stop=newUserTurn
        // standing alone after 46 silent minutes.
        val gated = KeepaliveRecord(
            sessionId = "s", state = "stopped", pingsSent = 0,
            detail = "not eligible: context under 100k minimum",
        )
        assertEquals(
            "not eligible: context under 100k minimum",
            keepalivePriorDetail(gated, "new user turn", now))
        // Scheduled but overdue with 0 pings: background work never
        // ran, and that overdue trace is preserved with its age.
        val overdue = KeepaliveRecord(
            sessionId = "s", state = "scheduled", pingsSent = 0,
            nextPingAt = now - 36 * 60_000L, detail = "waiting for idle interval",
        )
        val prior = keepalivePriorDetail(overdue, "new user turn", now)
        assertTrue(prior, prior.contains("ping overdue 36m with 0 pings sent"))
        // Nothing distinct to preserve stays empty; an existing prior
        // trace is not erased by a repeat stop.
        assertEquals("", keepalivePriorDetail(
            gated.copy(detail = "new user turn"), "new user turn", now))
        assertEquals("earlier gate", keepalivePriorDetail(
            gated.copy(detail = "new user turn", priorDetail = "earlier gate"),
            "new user turn", now))
        // The preserved reason round-trips the durable record and the
        // identity allowlist carries it beside keepaliveStop.
        val restored = KeepaliveRecord.fromJson(
            gated.copy(priorDetail = prior).toJson())!!
        assertEquals(prior, restored.priorDetail)
        // Legacy records predate priorDetail: missing or explicit-null
        // fields load as empty, never crash or the string "null".
        val legacy = gated.toJson().apply { remove("priorDetail") }
        assertEquals("", KeepaliveRecord.fromJson(legacy)!!.priorDetail)
        val nulled = gated.toJson().apply {
            put("priorDetail", org.json.JSONObject.NULL)
            put("detail", org.json.JSONObject.NULL)
        }
        val fromNull = KeepaliveRecord.fromJson(nulled)!!
        assertEquals("", fromNull.priorDetail)
        assertEquals("", fromNull.detail)
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "keepaliveStop=newUserTurn;keepalivePriorStop=pingOverdue36mWith0PingsSent")!!
        assertTrue(identity, identity.contains("keepalivePriorStop=pingOverdue36mWith0PingsSent"))
    }

    @Test
    fun `stale duplicate stop is recoverable and plain stops are not`() {
        assertTrue(isRecoverableStaleStop(
            "ping failed, not retried: HTTP 400 duplicate item found"))
        assertTrue(isRecoverableStaleStop("HTTP 400 Duplicate item"))
        // A plain ping failure is transient, not stale: routing
        // it through the stale branch overwrote its detail with a
        // non-transient awaiting note when exactOptions was false
        // and the chat never re-armed after update/foreground.
        assertFalse(isRecoverableStaleStop(
            "ping failed, not retried: HTTP 400 invalid request"))
        assertTrue(keepaliveTransientStop(
            "ping failed, not retried: HTTP 400 invalid request"))
        assertFalse(isRecoverableStaleStop("not eligible"))
        assertFalse(isRecoverableStaleStop("waiting for idle interval"))
    }

    @Test
    fun `keepalive stop reason token is not truncated at 48 chars`() {
        // The recorded fixture stop ended at the status code
        // (pingFailedNotRetriedHttp400); provider detail after it
        // must survive the token bound and the identity allowlist
        // whole, so the cold row can name the full cause.
        val token = keepaliveStopReasonToken(
            "ping failed, not retried: HTTP 400 invalid request " +
                "parameter prompt cache key rejected")
        assertEquals(
            "pingFailedNotRetriedHttp400InvalidRequestParameter" +
                "PromptCacheKeyRejected", token)
        assertTrue(token, token.length > 48)
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "keepalivePriorStop=" + token)!!
        assertTrue(identity, identity.contains("keepalivePriorStop=" + token))
        // Still bounded and separator-free: no free text, fields,
        // or session material can ride the token into a row.
        val hostile = keepaliveStopReasonToken(
            "x;keepalivePings=99 session-secret " + "word ".repeat(40))
        assertTrue(hostile, hostile.length <= 512)
        assertFalse(hostile, hostile.contains(";"))
        assertFalse(hostile, hostile.contains("="))
        assertFalse(hostile, hostile.contains("-"))
    }

    @Test
    fun `exact prefix store round trips generation bound and bounded`() {
        val dir = java.nio.file.Files.createTempDirectory("keepalive-prefix").toFile()
        try {
            val store = KeepalivePrefixStore(dir, maxFileBytes = 4096, maxFiles = 2)
            val tools = listOf(ToolSchema(
                "shell", "Run", Json.parseToJsonElement("{\"type\":\"object\"}").jsonObject))
            val messages = listOf(
                ChatMessage(Role.USER, "goal", id = "u1"),
                ChatMessage(
                    Role.ASSISTANT, "working", id = "a1",
                    toolCalls = listOf(com.androidharness.app.core.ToolCallData(
                        "c1", "shell", "{\"command\":\"ls\"}"))),
                ChatMessage(Role.TOOL, "out", toolCallId = "c1", toolName = "shell"),
                ChatMessage(Role.USER, "volatile", ephemeral = true),
            )
            val stored = KeepalivePrefixStore.Stored("gen-1", "frozen system", tools, messages)
            assertTrue(store.save("s1", stored))
            val loaded = store.load("s1", "gen-1")!!
            assertEquals("frozen system", loaded.systemPrompt)
            assertEquals(tools, loaded.tools)
            // Ephemeral tail never persists; stable bytes round-trip exact.
            assertEquals(messages.filterNot { it.ephemeral }, loaded.messages)
            // A prefix from an older idle period never replays.
            assertNull(store.load("s1", "gen-old"))
            // Freeze-recovery fallback: exact tools any generation, but
            // only for the recorded kind; legacy files without a kind
            // never serve the wrong snapshot.
            assertNull(store.loadTools("s1", chat = false))
            assertTrue(store.save("s1", stored.copy(chat = false)))
            assertEquals(tools, store.loadTools("s1", chat = false))
            assertNull(store.loadTools("s1", chat = true))
            // Hash verification against the schedule record passes.
            val record = KeepalivePrefixRecord(
                systemHash = CachePrefixLogger.snapshot(
                    "frozen system", tools, messages, "id").systemHash,
                toolsHash = CachePrefixLogger.snapshot(
                    "frozen system", tools, messages, "id").toolsHash,
                messageHashes = CachePrefixLogger.snapshot(
                    "frozen system", tools, messages, "id").messageHashes,
                chat = false,
                wireMessageHashes = CachePrefixLogger.snapshot(
                    "frozen system", tools, messages, "id").wireMessageHashes,
            )
            assertTrue(keepalivePrefixMatches(
                record, loaded.systemPrompt, loaded.tools, loaded.messages, "id"))
            assertEquals("none", keepalivePrefixMismatch(
                record, loaded.systemPrompt, loaded.tools, loaded.messages, "id"))
            assertEquals("system", keepalivePrefixMismatch(
                record, "rebuilt", loaded.tools, loaded.messages, "id"))
            assertEquals("tools", keepalivePrefixMismatch(
                record, loaded.systemPrompt, emptyList(), loaded.messages, "id"))
            assertEquals("msg[0]", keepalivePrefixMismatch(
                record, loaded.systemPrompt, loaded.tools,
                listOf(loaded.messages[0].copy(text = "edited")) +
                    loaded.messages.drop(1), "id"))
            // Oversized prefixes are not stored; reconstruction is fallback.
            val big = stored.copy(systemPrompt = "x".repeat(8192))
            assertFalse(store.save("s2", big))
            assertNull(store.load("s2", "gen-1"))
            store.delete("s1")
            assertNull(store.load("s1", "gen-1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `deleted session unmetered constraint and records lock are wired`() {
        // Source pins (house style for Android-framework-bound code
        // that unit tests cannot instantiate): deletion cancels
        // keepalive, ping bails for a deleted session, ping work is
        // unmetered-only, and record/spend mutation is lock-guarded.
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt").readText()
        val wiring = java.io.File(
            "src/main/java/com/androidharness/app/EngineRunWiring.kt").readText()
        assertTrue(wiring.contains("cacheKeepalive.cancel(\"session deleted\", it)"))
        assertTrue(keepalive.contains("container.sessions.session(sessionId) == null"))
        assertTrue(keepalive.contains("cancel(\"session deleted\", sessionId)"))
        assertTrue(keepalive.contains("NetworkType.UNMETERED"))
        // Due/overdue pings may use connected network; future
        // background pings stay unmetered with a metered fallback
        // (due+5m at dense/protect spacing, due+30m wider), so
        // 5G cannot strand a due ping at 0 sent.
        assertTrue(keepalive.contains("keepalivePrimaryNetworkType"))
        assertTrue(keepalive.contains("keepaliveMeteredFallbackDelayMs"))
        assertTrue(keepalive.contains("NetworkType.CONNECTED"))
        assertTrue(keepalive.contains("private val recordsLock = Any()"))
        // Every composite load-modify-save runs under the one lock.
        assertTrue(
            Regex("synchronized\\(recordsLock\\)").findAll(keepalive).count() >= 10)
        // A stopped (cancelled/deleted) record cannot be resurrected
        // by an in-flight ping's bookkeeping.
        assertTrue(keepalive.contains("existing?.state == \"stopped\""))
    }

    @Test
    fun `every deletion reset and truncation path purges keepalive`() {
        // Source pins for the 4.1-82 delete-path audit: project
        // deletion and app-workspace reset funnel chats through
        // deleteSessions (no DAO-direct bypass remains), truncation
        // cancels+purges, stop/gate-stop purge the stored prefix,
        // foreground recovery sweeps orphaned records, and a settings
        // reset cannot silently re-enable keepalive.
        fun src(path: String) = java.io.File(path).readText()
        val projectDeletion = src(
            "src/main/java/com/androidharness/app/workspace/ProjectDeletion.kt")
        val workspace = src(
            "src/main/java/com/androidharness/app/workspace/WorkspaceManager.kt")
        val database = src(
            "src/main/java/com/androidharness/app/data/db/Database.kt")
        val sessions = src(
            "src/main/java/com/androidharness/app/data/SessionRepository.kt")
        val wiring = src("src/main/java/com/androidharness/app/EngineRunWiring.kt")
        val keepalive = src(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
        val storage = src(
            "src/main/java/com/androidharness/app/data/storage/StorageManager.kt")

        // B1/B2: one funnel, bypasses deleted, row/folder-only steps.
        assertTrue(projectDeletion.contains("c.sessions.deleteSessions(chats)"))
        assertTrue(projectDeletion.contains("deleteProjectRowOnly"))
        assertTrue(projectDeletion.contains("clearAppWorkspaceFolder"))
        assertFalse(database.contains("deleteProjectAndChats"))
        assertFalse(database.contains("deleteAppWorkspaceChats"))
        assertFalse(workspace.contains("dao.deleteSession"))
        // B3: truncation/clear/restore notify; wiring cancels+purges
        // and drops the in-memory side context.
        assertTrue(sessions.contains("var onSessionHistoryTruncated"))
        assertTrue(
            Regex("onSessionHistoryTruncated\\?\\.invoke\\(sessionId\\)")
                .findAll(sessions).count() >= 3)
        assertTrue(wiring.contains("cacheKeepalive.cancel(\"history truncated\", sessionId)"))
        assertTrue(wiring.contains("engine.sideContexts.clear(sessionId)"))
        // B4: deletion also drops the side context.
        assertTrue(wiring.contains("engine.sideContexts.clear(it)"))
        // cancel/stop/gate-stop each purge the stored exact
        // prefix for deletion/truncation/policy reasons, gated
        // by keepaliveStopKeepsStoredPrefix so no other stop
        // (failed ping, update verdict, toggle) destroys bytes.
        assertTrue(
            Regex("prefixStore\\.delete\\(sessionId\\)")
                .findAll(keepalive).count() >= 3)
        // B6: foreground recovery sweeps records whose session is
        // gone (successful lookup only, never on a DB error).
        assertTrue(keepalive.contains("purgeOrphanedRecords()"))
        assertTrue(keepalive.contains("lookup.isSuccess && lookup.getOrNull() == null"))
        // B5: settings reset preserves the keepalive/retention
        // opt-outs instead of restoring their default-on values.
        assertTrue(storage.contains("\"cache_keepalive_enabled\""))
        assertTrue(storage.contains("\"meta_cache_retention_24h\""))
    }

    @Test
    fun `coveredNow is this chat only, captured before the turn cancel`() {
        // No record (the 2026-12-24 cold request): another chat being
        // armed must not read as this chat covered.
        assertFalse(keepaliveCoveredForTurn(null))
        val armed = KeepaliveRecord(sessionId = "s", state = "scheduled")
        assertTrue(keepaliveCoveredForTurn(armed))
        assertTrue(keepaliveCoveredForTurn(armed.copy(state = "queued")))
        // The turn-start cancel stops the record before diagnostics
        // run; coverage survives in coveredBeforeTurn, idempotently.
        val cancelled = keepaliveAfterCancel(armed, "new user turn", 1_000L)
        assertEquals("stopped", cancelled.state)
        assertTrue(cancelled.coveredBeforeTurn)
        assertTrue(keepaliveCoveredForTurn(cancelled))
        assertTrue(keepaliveAfterCancel(cancelled, "new user turn", 2_000L)
            .coveredBeforeTurn)
        // A chat that was never armed stays uncovered, and any other
        // stop reason clears stale coverage.
        val idle = KeepaliveRecord(sessionId = "s", state = "stopped")
        assertFalse(keepaliveAfterCancel(idle, "new user turn", 1_000L)
            .coveredBeforeTurn)
        assertFalse(keepaliveAfterCancel(cancelled, "history truncated", 3_000L)
            .coveredBeforeTurn)
        // Persisted across process death; legacy JSON defaults false.
        val restored = KeepaliveRecord.fromJson(cancelled.toJson())
        assertTrue(restored!!.coveredBeforeTurn)
        val legacy = cancelled.toJson().apply { remove("coveredBeforeTurn") }
        assertFalse(KeepaliveRecord.fromJson(legacy)!!.coveredBeforeTurn)
    }

    @Test
    fun `dense phase then retention probe ladder stretches spacing`() {
        val none = CacheKeepalivePolicy.Evidence()
        // Stored 25 is auto: dense 15m first and fixed while idle
        // elapsed <120m, then ladder 20/25/30/45/60/90/120.
        assertEquals(15, CacheKeepalivePolicy.adaptiveFirstIntervalMinutes(25, none, 0L))
        for (streak in 0..7) {
            assertEquals("streak $streak", 15,
                CacheKeepalivePolicy.adaptiveIntervalMinutes(25, streak, none, 0L))
        }
        val ladder = listOf(20, 25, 30, 45)
        assertEquals(ladder, CacheKeepalivePolicy.PROBE_LADDER_MINUTES)
        for ((offset, expected) in ladder.withIndex()) {
            assertEquals("ladder $offset", expected,
                CacheKeepalivePolicy.adaptiveIntervalMinutes(25, 8 + offset, none, 0L))
            assertEquals("nextInterval ladder $offset", expected,
                CacheKeepalivePolicy.nextIntervalMinutes(
                    25, idleElapsedMinutes = 120, fullHitStreak = 8 + offset,
                    evidence = none, now = 0L))
        }
        assertEquals(45, CacheKeepalivePolicy.adaptiveIntervalMinutes(25, 26, none, 0L))
        // Dense boundary: 119m idle is still fixed 15, 120m enters
        // the ladder. A reset streak past the dense phase re-enters
        // at the ladder foot, and protection spacing wins anywhere.
        assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(25, 119, 7, none, 0L))
        assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(25, 119, 26, none, 0L))
        assertEquals(20, CacheKeepalivePolicy.nextIntervalMinutes(25, 120, 8, none, 0L))
        assertEquals(20, CacheKeepalivePolicy.nextIntervalMinutes(25, 200, 0, none, 0L))
        assertEquals(10, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 500, 26, none, 0L, protectionIntervalMinutes = 10))
        assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(
            60, 500, 26, none, 0L, protectionIntervalMinutes = 15))
        // Sparse opt-out >=30 is kept exactly at any idle/streak.
        for (sparse in listOf(30, 45, 60)) {
            assertEquals(sparse, CacheKeepalivePolicy.adaptiveFirstIntervalMinutes(sparse, none, 0L))
            assertEquals(sparse, CacheKeepalivePolicy.nextIntervalMinutes(sparse, 119, 7, none, 0L))
            assertEquals(sparse, CacheKeepalivePolicy.nextIntervalMinutes(sparse, 500, 26, none, 0L))
        }
        // Coverage arithmetic: 8 dense pings to 120m, 16 base
        // budget pings to 630m, 24 max pings to 1,590m, all
        // inside the 30h duration wall.
        assertEquals(105, CacheKeepalivePolicy.probeCoverageMinutes(7))
        assertEquals(120, CacheKeepalivePolicy.probeCoverageMinutes(8))
        assertEquals(420, CacheKeepalivePolicy.probeCoverageMinutes(16))
        assertEquals(465, CacheKeepalivePolicy.probeCoverageMinutes(17))
        assertEquals(780, CacheKeepalivePolicy.probeCoverageMinutes(24))
        assertTrue(CacheKeepalivePolicy.probeCoverageMinutes(24) * 60_000L <
            CacheKeepalivePolicy.MAX_DURATION_MS)
        assertEquals(0, CacheKeepalivePolicy.probeCoverageMinutes(0))
    }

    @Test
    fun `dense ladder budget lands last ping at 630 inside duration wall`() {
        // Device fixture 2026-12-24: 872,609 tokens, 848 idle
        // minutes (14.1h), prior stop was the old 10h duration cap
        // and the return billed cold. Ember prices: cached ping
        // 872,609 x $0.002/1M = $0.001745, cold input
        // 872,609 x $0.07/1M = $0.0611, cold-miss extra $0.0593.
        // The 50 percent base budget ($0.0297) buys 16 full-hit
        // pings; dense 15m to 120m then the ladder lands the last
        // at 630m, inside the 30h wall, without raising any spend
        // ceiling. (Tranche fractions gate each decision point
        // separately; this pins base-budget arithmetic.)
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 872_609, finalTurnBoundTokens = 0)!!
        assertEquals(0.001745, economics.cachedPingCostUsd, 0.000001)
        // Cold ping is cold input plus the 16-token output cap.
        assertEquals(0.061088, economics.coldPingCostUsd, 0.000001)
        assertEquals(0.059337, economics.coldMissExtraUsd, 0.000001)
        val budget = CacheKeepalivePolicy.maxTotalCostUsd(economics)
        assertEquals(economics.coldMissExtraUsd * 0.50, budget, 1e-12)
        var spent = 0.0
        var lastCost = 0.0
        var pings = 0
        while (CacheKeepalivePolicy.shouldContinue(
                pings, 24, 0L,
                CacheKeepalivePolicy.probeCoverageMinutes(pings + 1) * 60_000L,
                spent, CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost),
                budget)) {
            lastCost = economics.cachedPingCostUsd + economics.maxOutputCostUsd
            spent += lastCost
            pings++
        }
        assertEquals(16, pings)
        assertEquals(420, CacheKeepalivePolicy.probeCoverageMinutes(pings))
        assertTrue(spent <= budget + 1e-12)
        // The 848m device return falls after the 630m last ping
        // plus its 120m spacing window (750m): dense-first
        // coverage is bought for the first hours, not overnight,
        // unless proven spacing unlocks the overnight tranche at
        // short spacing. The 30h wall itself still admits 14h
        // and 24h idle decisions with budget left.
        assertTrue(CacheKeepalivePolicy.shouldContinue(
            8, 24, 0L, 848L * 60_000L, 8 * lastCost,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost), budget))
        assertNull(CacheKeepalivePolicy.shouldContinueReason(
            8, 24, 0L, 14L * 60L * 60L * 1_000L, 8 * lastCost,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost), budget))
        assertNull(CacheKeepalivePolicy.shouldContinueReason(
            13, 24, 0L, 24L * 60L * 60L * 1_000L, 13 * lastCost,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost), budget))
        // Cost ceiling still binds first: after 16 pings the next
        // is refused on budget even though the wall has hours
        // left, so an abandoned chat cannot burn indefinitely.
        assertTrue(CacheKeepalivePolicy.shouldContinueReason(
            pings, 24, 0L,
            CacheKeepalivePolicy.probeCoverageMinutes(pings + 1) * 60_000L,
            spent, CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost),
            budget)!!.contains("budget"))
        // And the wall still binds with budget left: past 30h the
        // stop names the duration cap, terminally (never a
        // transient re-arm, and a policy stop never re-arms).
        val durationStop = CacheKeepalivePolicy.shouldContinueReason(
            1, 24, 0L, CacheKeepalivePolicy.MAX_DURATION_MS + 1,
            0.0, economics.cachedPingCostUsd, budget)!!
        assertEquals("keepalive duration cap reached (30h idle period)", durationStop)
        assertFalse(keepaliveTransientStop(durationStop))
        assertFalse(keepaliveTransientStop(
            "ping failed, not retried: HTTP 403 user_blocked"))
    }

    @Test
    fun `overnight extension tranche buys bounded extra coverage at short spacing`() {
        // 872,609-token device fixture. Cached ping 0.001745,
        // cold-miss extra 0.059337 (ratio 34). Base budget 50
        // percent buys 16 pings; at fixed 45m spacing the last
        // lands at 720m
        // and the warm window ends at 765m, before the 848m
        // overnight return. The gated extension to 60 percent
        // buys 20 pings, last at 900m, window to 945m: the 848m
        // return falls 38m after the 810m ping. Incremental
        // spend is 4 pings, about 11.8 percent of one cold-miss
        // saving, and total spend stays under 60 percent of it.
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 872_609, finalTurnBoundTokens = 0)!!
        val pingCost = economics.cachedPingCostUsd + economics.maxOutputCostUsd
        assertEquals(720, CacheKeepalivePolicy.fixedSpacingCoverageMinutes(45, 45, 16))
        assertEquals(900, CacheKeepalivePolicy.fixedSpacingCoverageMinutes(45, 45, 20))
        assertEquals(480, CacheKeepalivePolicy.fixedSpacingCoverageMinutes(30, 30, 16))
        assertEquals(600, CacheKeepalivePolicy.fixedSpacingCoverageMinutes(30, 30, 20))
        assertEquals(960, CacheKeepalivePolicy.fixedSpacingCoverageMinutes(60, 60, 16))
        // Why short spacing is not bought all the way overnight:
        // covering 848m at 30m needs 28 pings (82 percent of the
        // saving), at 25m 33 pings (97 percent). The tranche is
        // bounded instead of chasing certainty at a loss.
        assertEquals(840, CacheKeepalivePolicy.fixedSpacingCoverageMinutes(30, 30, 28))
        assertTrue(28 * pingCost > economics.coldMissExtraUsd * 0.80)
        assertTrue(33 * pingCost > economics.coldMissExtraUsd * 0.95)
        // Gates: idle, spacing, full-hit streak, AND proven
        // survival at the spacing must all hold; unknown spacing
        // (legacy record) and unproven spacing never unlock.
        val gateNow = 1_000_000L
        val proven45 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = gateNow)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            419, 45, 16, proven45, gateNow), 0.0)
        assertEquals(0.65, CacheKeepalivePolicy.budgetFraction(
            420, 45, 8, proven45, gateNow), 0.0)
        assertEquals(0.65, CacheKeepalivePolicy.budgetFraction(
            720, 30, 16, proven45, gateNow), 0.0)
        // Proven-only: no evidence, proof below spacing, or a
        // ceiling at/below proof all stay at the base fraction.
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(720, 45, 16), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            720, 45, 16,
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 30, updatedAt = gateNow), gateNow), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            720, 45, 16, proven45.copy(evictionCeilingMinutes = 45), gateNow), 0.0)
        assertEquals(0.65, CacheKeepalivePolicy.budgetFraction(
            720, 45, 16, proven45.copy(evictionCeilingMinutes = 60), gateNow), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            960, 60, 16,
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 60, updatedAt = gateNow), gateNow), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            720, 0, 16, proven45, gateNow), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            720, 45, 7, proven45, gateNow), 0.0)
        assertEquals(
            economics.coldMissExtraUsd * 0.65,
            CacheKeepalivePolicy.maxTotalCostUsd(
                economics, 720, 45, 16, proven45, gateNow), 1e-12)
        // Absolute cap still binds: at 2M tokens the 5 cent cap
        // is below even the base fraction, so no extension.
        val huge = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 2_000_000, finalTurnBoundTokens = 0)!!
        assertEquals(CacheKeepalivePolicy.MAX_TOTAL_COST_USD,
            CacheKeepalivePolicy.maxTotalCostUsd(
                huge, 720, 45, 16, proven45, gateNow), 0.0)
        // Simulate all-full-hit idle periods; the budget for the
        // next ping is evaluated at the post-ping decision point
        // (idle = last ping time, streak = pings so far), which
        // is stricter than the pre-ping recheck.
        for ((spacing, expectedPings, expectedLast) in listOf(
            Triple(45, 22, 990), Triple(30, 22, 660))) {
            var spent = 0.0
            var lastCost = 0.0
            var pings = 0
            var lastPingAt = 0
            while (CacheKeepalivePolicy.shouldContinue(
                    pings, 24, 0L,
                    CacheKeepalivePolicy.fixedSpacingCoverageMinutes(
                        spacing, spacing, pings + 1) * 60_000L,
                    spent,
                    CacheKeepalivePolicy.nextPingReserveUsd(economics, lastCost),
                    CacheKeepalivePolicy.maxTotalCostUsd(
                        economics, lastPingAt, spacing, pings,
                        proven45, gateNow))) {
                lastCost = pingCost
                spent += lastCost
                pings++
                lastPingAt = CacheKeepalivePolicy
                    .fixedSpacingCoverageMinutes(spacing, spacing, pings)
            }
            assertEquals("$spacing spacing pings", expectedPings, pings)
            assertEquals(expectedLast, lastPingAt)
            assertTrue(spent < economics.coldMissExtraUsd * 0.65)
            assertTrue(spent < economics.coldMissExtraUsd)
            // Incremental over the 16-ping base is bounded well
            // under one cold miss.
            assertTrue(spent - 16 * pingCost <
                economics.coldMissExtraUsd * 0.18)
        }
        // A partial hit resets the streak, so the extension
        // cannot unlock on trimming evidence; an eviction still
        // stops the period (threshold unchanged).
        assertEquals(0, CacheKeepalivePolicy.nextFullHitStreak(16, 97_000, 100_000))
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            720, 45, 0, proven45, gateNow), 0.0)
        assertEquals(95.0, CacheKeepalivePolicy.EVICTION_STOP_HIT_PERCENT, 0.0)
        // Dense phase ignores proven gaps (fixed 15m under 120m
        // idle); past it, spacing jumps to the proven gap capped
        // strictly below the ceiling.
        val now = 1_000_000L
        assertEquals(15, CacheKeepalivePolicy.adaptiveFirstIntervalMinutes(
            25, CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 30, evictionCeilingMinutes = 45,
                updatedAt = now), now))
        assertEquals(37, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 8,
            evidence = CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 37, evictionCeilingMinutes = 50,
                updatedAt = now), now = now))
        // Proven 30 with ceiling 30 caps at 25 (ceiling - 5):
        // spacing stays strictly below the evicting gap.
        assertEquals(25, CacheKeepalivePolicy.evidenceCapMinutes(
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 30, evictionCeilingMinutes = 30,
                updatedAt = now), now))
        assertEquals(25, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 8,
            evidence = CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 30, evictionCeilingMinutes = 30,
                updatedAt = now), now = now))
        // Re-arm inside the extension: a transient global-cap
        // stop at 12h idle, 16 pings, spend past the base budget
        // but inside the extended one re-arms only with the
        // full-hit streak; a 403 user_blocked stop never does,
        // extension state notwithstanding.
        val hour = 3_600_000L
        val rearmNow = 100 * hour
        val stopped = KeepaliveRecord(
            sessionId = "chat", state = "stopped",
            model = "muse-ember-1.1", exactOptions = true,
            systemHash = "system", contextTokens = 872_609,
            lastMainAt = rearmNow - 12 * hour,
            startedAt = rearmNow - 12 * hour,
            pingsSent = 16, totalCostUsd = 0.032,
            consecutiveFullHits = 16, currentIntervalMinutes = 45,
            detail = "global keepalive cost cap reached",
        )
        val rearmEvidence = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = rearmNow)
        assertTrue(keepaliveShouldRearmTransient(
            stopped, rearmNow, enabled = true, retentionOn = true, maxPings = 24,
            evidence = rearmEvidence))
        // Proven-only: the same stop without proven 45m survival
        // is past the base budget and does not re-arm.
        assertFalse(keepaliveShouldRearmTransient(
            stopped, rearmNow, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(consecutiveFullHits = 7),
            rearmNow, enabled = true, retentionOn = true, maxPings = 24,
            evidence = rearmEvidence))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(detail = "ping failed, not retried: HTTP 403 user_blocked"),
            rearmNow, enabled = true, retentionOn = true, maxPings = 24,
            evidence = rearmEvidence))
        assertFalse(keepaliveTransientStop(
            "ping failed, not retried: HTTP 403 user_blocked"))
    }

    @Test
    fun `retention evidence proves gaps and caps after eviction`() {
        val now = 1_000_000L
        var evidence = CacheKeepalivePolicy.Evidence()
        evidence = CacheKeepalivePolicy.recordEvidence(evidence, 30, 100.0, now)
        evidence = CacheKeepalivePolicy.recordEvidence(evidence, 45, 99.9, now)
        assertEquals(45, evidence.provenSurvivalMinutes)
        assertEquals(2, evidence.fullHitProbes)
        // Dense phase is fixed 15m even with proven 45m; past
        // 120m idle, spacing jumps straight to the proven gap
        // instead of re-climbing the ladder.
        assertEquals(15, CacheKeepalivePolicy.adaptiveFirstIntervalMinutes(25, evidence, now))
        assertEquals(15, CacheKeepalivePolicy.adaptiveIntervalMinutes(25, 1, evidence, now))
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 8,
            evidence = evidence, now = now))
        // Ambiguous partial band records neither proof nor ceiling.
        val partial = CacheKeepalivePolicy.recordEvidence(evidence, 60, 97.0, now)
        assertEquals(45, partial.provenSurvivalMinutes)
        assertEquals(0, partial.evictionCeilingMinutes)
        // Eviction beyond the proven horizon learns a ceiling
        // (provisional: one confirming eviction) and caps future
        // spacing at the largest proven gap, below the ceiling.
        val evicted = CacheKeepalivePolicy.recordEvidence(evidence, 60, 0.0, now)
        assertEquals(60, evicted.evictionCeilingMinutes)
        assertEquals(1, evicted.ceilingEvictions)
        assertEquals(now, evicted.ceilingUpdatedAt)
        assertEquals(45, CacheKeepalivePolicy.evidenceCapMinutes(evicted, now))
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 9,
            evidence = evicted, now = now))
        // Pressure eviction inside the proven horizon (device: a
        // 20m gap missed) must not shrink the cap below proof.
        val pressure = CacheKeepalivePolicy.recordEvidence(evicted, 20, 0.0, now)
        assertEquals(60, pressure.evictionCeilingMinutes)
        assertEquals(45, CacheKeepalivePolicy.evidenceCapMinutes(pressure, now))
        // A smaller ceiling replaces a larger one; proof can still
        // rise to meet it but spacing never re-probes past cap.
        val tighter = CacheKeepalivePolicy.recordEvidence(
            CacheKeepalivePolicy.Evidence(provenSurvivalMinutes = 30, updatedAt = now),
            45, 10.0, now)
        assertEquals(45, tighter.evictionCeilingMinutes)
        assertEquals(30, CacheKeepalivePolicy.evidenceCapMinutes(tighter, now))
        // Cap strictly below ceiling; 5m evidence floor, below
        // ceiling 6 cap is ceiling-1 so spacing never re-probes
        // a gap already observed to evict.
        fun cap(proven: Int, ceiling: Int) = CacheKeepalivePolicy.evidenceCapMinutes(
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = proven,
                evictionCeilingMinutes = ceiling, updatedAt = now), now)
        assertEquals(18, cap(0, 23))
        assertEquals(15, cap(0, 20))
        assertEquals(10, cap(0, 15))
        assertEquals(7, cap(0, 12))
        assertEquals(5, cap(0, 10))
        assertEquals(5, cap(0, 9))
        assertEquals(5, cap(0, 6))
        assertEquals(4, cap(0, 5))
        assertEquals(1, cap(0, 2))
        assertEquals(5, cap(3, 8))
        assertEquals(8, cap(8, 30))
        for (ceiling in 2..200) for (proven in listOf(0, 1, 4, 5, 9, 30, 120, 200)) {
            assertTrue(cap(proven, ceiling) < ceiling)
            if (ceiling >= 6) assertTrue(cap(proven, ceiling) >= 5)
        }
        assertEquals(5, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 0, fullHitStreak = 0,
            evidence = CacheKeepalivePolicy.Evidence(
                evictionCeilingMinutes = 10, updatedAt = now), now = now))
        assertEquals(5, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 8,
            evidence = CacheKeepalivePolicy.Evidence(
                evictionCeilingMinutes = 10, updatedAt = now), now = now,
            protectionIntervalMinutes = 10))
        assertEquals(20, cap(20, 25))
        assertEquals(20, cap(22, 25))
        assertEquals(45, cap(45, 60))
        assertEquals(45, cap(120, 180))
        assertEquals(45, cap(0, 0))
        // Past the dense phase the interval honors that cap.
        assertEquals(18, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 8,
            evidence = CacheKeepalivePolicy.Evidence(
                evictionCeilingMinutes = 23, updatedAt = now), now = now))
        assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 119, fullHitStreak = 7,
            evidence = CacheKeepalivePolicy.Evidence(
                evictionCeilingMinutes = 23, updatedAt = now), now = now))
    }

    @Test
    fun `stale retention evidence re-probes instead of trusting or capping`() {
        val now = 100L * 24L * 60L * 60L * 1_000L
        val stale = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 120, evictionCeilingMinutes = 180,
            fullHitProbes = 9, evictions = 1,
            updatedAt = now - CacheKeepalivePolicy.EVIDENCE_STALE_MS - 1)
        assertEquals(15, CacheKeepalivePolicy.adaptiveFirstIntervalMinutes(25, stale, now))
        assertEquals(45, CacheKeepalivePolicy.evidenceCapMinutes(stale, now))
        // Fresh proof at the cap: dense phase still pings at 15m,
        // past it spacing waits the full proven 120m gap.
        val proven = stale.copy(
            evictionCeilingMinutes = 0, updatedAt = now)
        assertEquals(15, CacheKeepalivePolicy.adaptiveFirstIntervalMinutes(25, proven, now))
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            25, idleElapsedMinutes = 120, fullHitStreak = 14,
            evidence = proven, now = now))
        // Recording after staleness starts from empty evidence.
        val restarted = CacheKeepalivePolicy.recordEvidence(stale, 30, 100.0, now)
        assertEquals(30, restarted.provenSurvivalMinutes)
        assertEquals(0, restarted.evictionCeilingMinutes)
        assertEquals(1, restarted.fullHitProbes)
    }

    @Test
    fun `upgrade re-arms immediately once and evidence ledger survives`() {
        // Source pins (manager is Android-bound): foreground
        // recovery pulls an armed record's next ping to now when
        // the app version changed and stamps the current version
        // so it fires once per upgrade; a completed ping stamps
        // it too. The retention-evidence ledger lives in prefs
        // beside the spend ledger with no version key, so an
        // upgrade neither clears nor re-probes it.
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt").readText()
        assertTrue(keepalive.contains("rearmed immediately after app update"))
        assertTrue(keepalive.contains(
            "(record.state == \"scheduled\" || record.state == \"queued\") &&\n" +
                "                    appVersionChanged(record)"))
        assertTrue(keepalive.split(
            "appVersionCode = CachePrefixLogger.currentAppVersionCode()")
            .size - 1 >= 3)
        for (key in listOf("evidenceProvenMin", "evidenceCeilingMin",
            "evidenceFullHits", "evidenceEvictions", "evidenceUpdatedAt",
            "evidenceCeilingEvictions", "evidenceCeilingUpdatedAt")) {
            assertTrue(key, keepalive.contains("\"$key\""))
        }
        assertFalse(keepalive.contains("evidenceAppVersion"))
    }

    @Test
    fun `transient stops rearm and terminal or policy stops never do`() {
        for (detail in listOf(
            "global keepalive cost cap reached",
            "global keepalive cost cap reached; rechecking when the spend window slides",
            "keepalive worker failed before pinging: IOException: boom",
            "ping failed, not retried: HTTP 500 boom",
            "ping failed after dedupe retry: HTTP 500 boom",
            "arming failed: IllegalStateException: boom",
            "disabled in settings",
            "24h retention is off",
            // Provider/key/price/eligibility gates can be fixed
            // in settings and the re-armed ping re-checks every
            // gate before billing, so they are transient, not
            // terminal. One ping failure of any non-policy code
            // is transient too.
            "provider was removed",
            "provider or model changed",
            "captured generation params changed",
            "recorded provider key unavailable or changed",
            "unknown or uneconomical price",
            "not eligible: context 50000 tokens is below the minimum",
            "not eligible: unknown price, ping cost cannot be bounded",
            "chat became active",
            "ping failed, not retried: HTTP 400 bad request",
            "ping failed, not retried: HTTP 401 unauthorized",
            "ping failed, not retried: HTTP 429 rate limited",
            "ping failed, not retried: java.net.UnknownHostException",
        )) assertTrue(detail, keepaliveTransientStop(detail))
        for (detail in listOf(
            "keepalive cached-spend budget reached",
            "keepalive duration cap reached (30h idle period)",
            "max pings cap reached (24 of 24)",
            "cache had evicted, ping repopulated it",
            "retention probe evicted at 60m idle, ping repopulated it",
            "ping usage did not report cache; stopping keepalive",
            "new user turn arrived",
            "new user turn",
            "session deleted",
            "history truncated",
            "cancelled",
            "exact prefix changed before keepalive",
            "exact prefix unavailable after process restart",
            // Policy failures never re-arm, however phrased: the
            // ping would resend blocked history unchanged.
            "ping failed, not retried: HTTP 403 user_blocked",
            "ping failed, not retried: content_policy_violation",
        )) assertFalse(detail, keepaliveTransientStop(detail))
        assertFalse(isRecoverableStaleStop(
            "ping failed, not retried: HTTP 403 user_blocked"))
    }

    @Test
    fun `one ping failure schedules bounded backoff retry not terminal stop`() {
        val minute = 60_000L
        // The incident shape: one HTTP 400 on an idle phone. It
        // must schedule its own retry, not stop until foreground.
        val one400 = "ping failed, not retried: HTTP 400 bad request"
        assertTrue(keepaliveShouldScheduleFailureRetry(one400, 0))
        assertTrue(keepaliveShouldScheduleFailureRetry(
            "ping failed, not retried: java.net.SocketTimeoutException", 0))
        assertTrue(keepaliveShouldScheduleFailureRetry(
            "keepalive worker failed before pinging: IOException: boom", 0))
        assertTrue(keepaliveShouldScheduleFailureRetry(
            "recorded provider key unavailable or changed", 0))
        assertTrue(keepaliveShouldScheduleFailureRetry(
            "provider was removed", 0))
        assertTrue(keepaliveShouldScheduleFailureRetry(
            "unknown or uneconomical price", 0))
        assertTrue(keepaliveShouldScheduleFailureRetry(
            "not eligible: unknown price, ping cost cannot be bounded", 0))
        // Bounded series: 5m, 10m, 20m, then exhausted and the
        // stop is terminal for the idle period. Backoff itself
        // is capped, never infinite.
        assertEquals(5 * minute, keepaliveFailureBackoffMs(0))
        assertEquals(10 * minute, keepaliveFailureBackoffMs(1))
        assertEquals(20 * minute, keepaliveFailureBackoffMs(2))
        assertEquals(30 * minute, keepaliveFailureBackoffMs(3))
        assertEquals(30 * minute, keepaliveFailureBackoffMs(99))
        assertTrue(keepaliveShouldScheduleFailureRetry(one400, 2))
        assertFalse(keepaliveShouldScheduleFailureRetry(
            one400, KEEPALIVE_MAX_CONSECUTIVE_FAILURE_RETRIES))
        // Never self-retry: policy, user-disabled, retention off,
        // caps, deletion, new turn, exact-prefix identity, and
        // the already-deferred global cap / arming failure.
        for (detail in listOf(
            "ping failed, not retried: HTTP 403 user_blocked",
            "ping failed, not retried: content_policy_violation",
            "disabled in settings",
            "24h retention is off",
            "global keepalive cost cap reached",
            "arming failed: IllegalStateException: boom",
            "keepalive cached-spend budget reached",
            "keepalive duration cap reached (30h idle period)",
            "max pings cap reached (24 of 24)",
            "session deleted",
            "history truncated",
            "new user turn arrived",
            "exact prefix unavailable after process restart",
            "cache had evicted, ping repopulated it",
        )) assertFalse(detail, keepaliveShouldScheduleFailureRetry(detail, 0))
        // Failure counter round-trips; legacy records default 0.
        val failed = KeepaliveRecord(
            sessionId = "s", state = "scheduled",
            detail = one400 + "; backoff retry scheduled",
            consecutivePingFailures = 2)
        assertEquals(2, KeepaliveRecord.fromJson(failed.toJson())!!
            .consecutivePingFailures)
        val legacy = failed.toJson().apply {
            remove("consecutivePingFailures")
        }
        assertEquals(0, KeepaliveRecord.fromJson(legacy)!!
            .consecutivePingFailures)
        // Wiring pins: ping failure and gate stops route through
        // the retry decision, and re-enabling in settings forces
        // a recovery pass.
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
                .readText()
        assertTrue(keepalive.contains("backoff retry scheduled"))
        assertTrue(keepalive.contains(
            "stopOrRetry(\"recorded provider key unavailable or changed\""))
        assertTrue(keepalive.contains("consecutivePingFailures = 0"))
    }

    @Test
    fun `failure rearm waits bounded backoff and old stop rearms due now`() {
        val minute = 60_000L
        val now = 10_000 * minute
        val failed = KeepaliveRecord(
            sessionId = "chat", state = "stopped",
            lastMainAt = now - 60 * minute, lastPingAt = 0L,
            currentIntervalMinutes = 25,
            detail = "ping failed, not retried: HTTP 400 bad request",
            stoppedAt = now - minute,
            consecutivePingFailures = 1,
        )
        // Foreground a minute after the failure: re-arm is
        // scheduled but waits the remaining backoff (10m from the
        // stop), so resume churn cannot re-fire the ping at once.
        assertEquals(now + 9 * minute, keepaliveRearmNextPingAt(failed, now))
        // Stopped hours ago (the idle-528m shape): the floor is
        // long past, re-arm is due now, never pushed indefinitely.
        assertEquals(now, keepaliveRearmNextPingAt(
            failed.copy(stoppedAt = now - 528 * minute), now))
        // Non-failure transient stops keep the old anchoring.
        assertEquals(now, keepaliveRearmNextPingAt(
            failed.copy(
                detail = "global keepalive cost cap reached",
                stoppedAt = now - minute), now))
    }

    @Test
    fun `global cap defers to when the spend window slides`() {
        val hour = 3_600_000L
        val now = 100 * hour
        // Spent 0.16 in the window; the oldest entry expiring in
        // one hour frees more than the excess over the cap.
        val entries = listOf(now - 9 * hour to 0.10, now - hour to 0.06)
        assertEquals(
            now + hour,
            keepaliveGlobalCapRetryAt(entries, now, 0.001, startedAt = now - hour))
        // Overnight idle period (14h in, past the old 10h wall):
        // the slide still lands inside the 30h duration cap, so
        // the deferral is offered instead of a terminal stop.
        assertEquals(
            now + hour,
            keepaliveGlobalCapRetryAt(entries, now, 0.001, startedAt = now - 14 * hour))
        // Same window, but this idle period's duration cap lands
        // before the slide: terminal, no deferral.
        assertNull(keepaliveGlobalCapRetryAt(
            entries, now, 0.001, startedAt = now - 59 * hour / 2))
        // Under the cap already: retry now.
        assertEquals(
            now,
            keepaliveGlobalCapRetryAt(
                listOf(now - hour to 0.10), now, 0.001, startedAt = now - hour))
        // The first expiry frees too little; wait for the second.
        assertEquals(
            now + 2 * hour,
            keepaliveGlobalCapRetryAt(
                listOf(now - 9 * hour to 0.005, now - 8 * hour to 0.20),
                now, 0.0, startedAt = now - hour))
    }

    @Test
    fun `uncovered transient record rearms only inside every cap`() {
        val hour = 3_600_000L
        val now = 100 * hour
        val stopped = KeepaliveRecord(
            sessionId = "chat", state = "stopped",
            model = "muse-ember-1.1", exactOptions = true,
            systemHash = "system", contextTokens = 400_000,
            lastMainAt = now - hour, startedAt = now - hour,
            pingsSent = 2, totalCostUsd = 0.001,
            detail = "global keepalive cost cap reached",
        )
        assertTrue(keepaliveShouldRearmTransient(
            stopped, now, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped, now, enabled = false, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped, now, enabled = true, retentionOn = false, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(detail = "keepalive cached-spend budget reached"),
            now, enabled = true, retentionOn = true, maxPings = 24))
        // exactOptions only bounds reconstruction; stored bytes
        // surviving a transient stop can still replay, and the
        // ping verifies before billing, so re-arm is allowed.
        assertTrue(keepaliveShouldRearmTransient(
            stopped.copy(exactOptions = false),
            now, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(systemHash = null),
            now, enabled = true, retentionOn = true, maxPings = 24))
        // 11h idle is inside the 30h duration cap (overnight
        // re-arm); past 30h the stop is terminal.
        assertTrue(keepaliveShouldRearmTransient(
            stopped.copy(startedAt = now - 11 * hour),
            now, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(startedAt = now - 31 * hour),
            now, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(totalCostUsd = 1.0),
            now, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(pingsSent = 24),
            now, enabled = true, retentionOn = true, maxPings = 24))
        assertFalse(keepaliveShouldRearmTransient(
            stopped.copy(state = "scheduled"),
            now, enabled = true, retentionOn = true, maxPings = 24))
    }

    @Test
    fun `billed ping never retries and oversized tail never rides`() {
        val failure = "HTTP 400 Duplicate item found. Try again"
        assertTrue(shouldRetryKeepaliveDuplicate(
            failure, attempt = 1, usageReceived = false))
        // Usage already arrived: that attempt billed, a retry
        // would bill again past both ceilings.
        assertFalse(shouldRetryKeepaliveDuplicate(
            failure, attempt = 1, usageReceived = true))
        val captured = listOf(ChatMessage(Role.USER, "first", id = "u1"))
        val hugeTail = listOf(ChatMessage(
            Role.TOOL, "x".repeat(KEEPALIVE_MAX_TAIL_TOKENS * 4 + 1), id = "t1"))
        assertEquals(
            listOf("first", "Cache keepalive. Reply OK. Do not call tools."),
            cacheKeepaliveMessages(captured, hugeTail).map { it.text })
        val imageTail = listOf(ChatMessage(
            Role.ASSISTANT, "look", id = "a1",
            images = listOf(com.androidharness.app.core.ImageRef(
                name = "a.png", mime = "image/png"))))
        assertEquals(
            listOf("first", "Cache keepalive. Reply OK. Do not call tools."),
            cacheKeepaliveMessages(captured, imageTail).map { it.text })
        val smallTail = listOf(ChatMessage(Role.ASSISTANT, "final", id = "a2"))
        assertEquals(
            listOf("first", "final", "Cache keepalive. Reply OK. Do not call tools."),
            cacheKeepaliveMessages(captured, smallTail).map { it.text })
    }

    @Test
    fun `arming failure traces and pings serialize against the ceiling`() {
        // Source pins (manager is Android-bound): a schedule throw
        // records a transient stop instead of leaving no record,
        // pings serialize so the global check sees prior spend,
        // the global cap defers instead of stopping, and billed
        // failure usage lands in the ledger beside success usage.
        val source = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
                .readText()
        assertTrue(source.contains("arming failed: "))
        assertTrue(source.contains("pingMutex.withLock"))
        assertTrue(source.contains(
            "rechecking when the spend window slides"))
        assertTrue(source.contains("keepaliveShouldRearmTransient("))
        // 4.1-171: both billed paths charge the global ledger via
        // globalLedgerCostUsd (forward spend only), never raw cost.
        assertTrue(source.split("globalLedgerCostUsd(").size - 1 >= 2)
        assertFalse(source.contains("recordGlobalSpend(cost)"))
    }

    @Test
    fun `foreground recovery never steals a live ping`() {
        val minute = 60_000L
        val now = 10_000 * minute
        // First ping in flight: last main turn was a full
        // interval ago, which the old stale check aged from, so
        // any activity resume flipped it to scheduled and
        // REPLACE-cancelled the running worker.
        val live = KeepaliveRecord(
            sessionId = "chat", state = "pinging",
            lastMainAt = now - 30 * minute, lastPingAt = 0L,
            pingStartedAt = now - minute,
        )
        assertFalse(keepalivePingingStale(live, now))
        // Later pings: previous ping one interval ago, this one
        // just started.
        assertFalse(keepalivePingingStale(
            live.copy(lastPingAt = now - 30 * minute), now))
        // Genuinely dead: started past the stale bound, or a
        // legacy record with no stamp (its process is gone).
        assertTrue(keepalivePingingStale(
            live.copy(pingStartedAt = now - 16 * minute), now))
        assertTrue(keepalivePingingStale(
            live.copy(pingStartedAt = 0L), now))
        // Exactly at the bound is still live; a backwards clock
        // never reads as stale; non-pinging states never stale.
        assertFalse(keepalivePingingStale(
            live.copy(pingStartedAt = now - KEEPALIVE_PING_STALE_MS), now))
        assertFalse(keepalivePingingStale(
            live.copy(pingStartedAt = now + minute), now))
        assertFalse(keepalivePingingStale(
            live.copy(state = "scheduled", pingStartedAt = 0L), now))
        // The stamp round-trips; legacy JSON defaults to 0.
        assertEquals(now - minute,
            KeepaliveRecord.fromJson(live.toJson())!!.pingStartedAt)
        val legacy = live.toJson().apply { remove("pingStartedAt") }
        assertEquals(0L, KeepaliveRecord.fromJson(legacy)!!.pingStartedAt)
        // Cancelling clears the stamp with the state.
        assertEquals(0L, keepaliveAfterCancel(live, "new user turn", now)
            .pingStartedAt)
    }

    @Test
    fun `foreground rearm anchors to last warm activity`() {
        val minute = 60_000L
        val now = 10_000 * minute
        // Stop landed right after a successful ping (global cap,
        // toggle off/on): re-arm waits out the interval from
        // that ping instead of firing an immediate extra ping.
        val justPinged = KeepaliveRecord(
            sessionId = "chat", state = "stopped",
            lastMainAt = now - 120 * minute,
            lastPingAt = now - 5 * minute,
            currentIntervalMinutes = 30,
            detail = "global keepalive cost cap reached",
        )
        assertEquals(now + 25 * minute,
            keepaliveRearmNextPingAt(justPinged, now))
        // Failure at its due time: anchor already past, retry now.
        assertEquals(now, keepaliveRearmNextPingAt(
            justPinged.copy(lastPingAt = now - 31 * minute), now))
        // No ping yet: anchor is the last main turn; unset
        // interval falls back to the 15m start interval, so a
        // main turn 10m ago re-arms due in 5m.
        assertEquals(now + 5 * minute, keepaliveRearmNextPingAt(
            justPinged.copy(
                lastMainAt = now - 10 * minute, lastPingAt = 0L,
                currentIntervalMinutes = 0), now))
    }

    @Test
    fun `foreground recovery is throttled and detail rewrite idempotent`() {
        val now = 1_000_000_000L
        // Process start and first return after a long gap run.
        assertTrue(keepaliveForegroundRecoverDue(0L, now))
        assertTrue(keepaliveForegroundRecoverDue(
            now - KEEPALIVE_FOREGROUND_RECOVER_MIN_INTERVAL_MS, now))
        // Resume churn inside the window is skipped; a backwards
        // clock never blocks recovery.
        assertFalse(keepaliveForegroundRecoverDue(now - 1_000L, now))
        assertTrue(keepaliveForegroundRecoverDue(now + 1_000L, now))
        // Overdue detail: generic note lands once, specific
        // re-arm/global-cap reasons survive it.
        assertTrue(keepaliveShouldMarkRecoveredOnForeground(
            "waiting for idle interval"))
        assertFalse(keepaliveShouldMarkRecoveredOnForeground(
            "recovered on foreground; background work cannot run while force-stopped"))
        assertFalse(keepaliveShouldMarkRecoveredOnForeground(
            "rearmed immediately after app update"))
        assertFalse(keepaliveShouldMarkRecoveredOnForeground(
            "rearmed after transient stop: ping failed"))
        assertFalse(keepaliveShouldMarkRecoveredOnForeground(
            "global keepalive cost cap reached; rechecking when the spend window slides"))
        // Source pins (manager is Android-bound): the ping
        // stamps its start, recovery consults the stale/throttle
        // helpers, and the transient sweep is single-flight.
        val source = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
                .readText()
        assertTrue(source.contains("pingStartedAt = System.currentTimeMillis()"))
        assertTrue(source.contains("keepalivePingingStale(record, now)"))
        assertTrue(source.contains(
            "keepaliveForegroundRecoverDue(lastForegroundRecoverAt, now)"))
        assertTrue(source.contains(
            "transientSweepInFlight.compareAndSet(false, true)"))
        assertFalse(source.contains(
            "now - maxOf(record.lastPingAt, record.lastMainAt) > 15"))
    }

    @Test
    fun `unreported or invalid ping usage is not a retention measurement`() {
        // Unreported carries cached=0 by construction; that is not a
        // proven eviction and must not set evidence or stop as one.
        assertFalse(CacheKeepalivePolicy.isMeasuredPing(false, 400_000, 0, 0))
        assertFalse(CacheKeepalivePolicy.isMeasuredPing(true, 400_000, 400_001, 0))
        assertFalse(CacheKeepalivePolicy.isMeasuredPing(true, 400_000, 300_000, 100_001))
        assertFalse(CacheKeepalivePolicy.isMeasuredPing(true, 0, 0, 0))
        assertTrue(CacheKeepalivePolicy.isMeasuredPing(true, 400_000, 0, 0))
        assertTrue(CacheKeepalivePolicy.isMeasuredPing(true, 400_000, 399_000, 500))
    }

    @Test
    fun `ping ledger cost clamps cached to billed input`() {
        val prices = com.androidharness.app.llm.ModelsDev
            .metaCachePrices("muse-ember-1.1", 400_000)!!
        // 100k fresh at 0.07 + 300k cached at 0.002 + 16 output
        // at 0.35, per 1M: output at the full ping cap.
        assertEquals(0.007 + 0.0006 + 0.0000056,
            CacheKeepalivePolicy.pingCostUsd(
                prices, 400_000, 300_000,
                CacheKeepalivePolicy.PING_MAX_OUTPUT_TOKENS), 1e-12)
        // Bogus cached > input charges at most the prompt, at read rate.
        assertEquals(0.0008,
            CacheKeepalivePolicy.pingCostUsd(prices, 400_000, 900_000, 0), 1e-12)
        // Unreported split reserves full input for the spend cap.
        assertEquals(0.028,
            CacheKeepalivePolicy.pingCostUsd(prices, 400_000, 0, 0), 1e-12)
    }

    @Test
    fun `due ping uses connected future ping unmetered with metered fallback`() {
        val now = 1_700_000_000_000L
        assertEquals(androidx.work.NetworkType.CONNECTED,
            keepalivePrimaryNetworkType(now - 1, now))
        assertEquals(androidx.work.NetworkType.CONNECTED,
            keepalivePrimaryNetworkType(now, now))
        assertEquals(androidx.work.NetworkType.UNMETERED,
            keepalivePrimaryNetworkType(now + 60_000L, now))
        assertEquals(null, keepaliveMeteredFallbackDelayMs(now - 1, now))
        // Spacing <=45 (dense/protect/ladder foot): fallback at
        // due+5m keeps the actual gap near the intended spacing.
        for (spacing in listOf(10, 15, 20, 30, 45)) {
            assertEquals("spacing $spacing", 6L * 60L * 1_000L,
                keepaliveMeteredFallbackDelayMs(now + 60_000L, now, spacing))
        }
        // Wider or unknown spacing: due+30m protects metered data.
        for (spacing in listOf(46, 60, 90, 120, 0)) {
            assertEquals("spacing $spacing", 31L * 60L * 1_000L,
                keepaliveMeteredFallbackDelayMs(now + 60_000L, now, spacing))
        }
        assertEquals(31L * 60L * 1_000L,
            keepaliveMeteredFallbackDelayMs(now + 60_000L, now))
    }

    @Test
    fun `queued overdue 39m zero pings wins coverage exact regression`() {
        val now = 1_700_000_000_000L
        val selected = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("recent", 200_000, now - 10 * 60_000L),
            KeepaliveCandidate("big1", 500_000, now - 300 * 60_000L),
            KeepaliveCandidate("big2", 450_000, now - 320 * 60_000L),
            KeepaliveCandidate("queued", 300_000, now - 200 * 60_000L,
                queued = true, queuedSince = now - 39 * 60_000L,
                nextPingAt = now - 39 * 60_000L, pingsSent = 0),
        ), now = now)
        assertTrue("queued" in selected)
        assertEquals(3, selected.size)
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt").readText()
        assertTrue(keepalive.contains("enqueuePromotion(record)"))
        assertTrue(keepalive.contains("Due-time promotion"))
    }

    @Test
    fun `overdue queued chat that already pinged ages into coverage`() {
        // Starvation regression: aging used to require pingsSent == 0,
        // so a smaller chat demoted after its first ping lost every
        // deterministic selection pass to the same larger chats and
        // sat overdue-queued while its prefix went cold.
        val now = 1_700_000_000_000L
        val selected = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("recent", 200_000, now - 10 * 60_000L),
            KeepaliveCandidate("big1", 500_000, now - 300 * 60_000L,
                nextPingAt = now + 20 * 60_000L, pingsSent = 3),
            KeepaliveCandidate("big2", 450_000, now - 320 * 60_000L,
                nextPingAt = now + 22 * 60_000L, pingsSent = 3),
            KeepaliveCandidate("demoted", 300_000, now - 200 * 60_000L,
                queued = true, queuedSince = now - 50 * 60_000L,
                nextPingAt = now - 5 * 60_000L, pingsSent = 2),
        ), now = now)
        assertEquals(listOf("recent", "demoted", "big1"), selected)
        // A queued chat not yet due does not age past larger chats.
        val notDue = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("recent", 200_000, now - 10 * 60_000L),
            KeepaliveCandidate("big1", 500_000, now - 300 * 60_000L),
            KeepaliveCandidate("big2", 450_000, now - 320 * 60_000L),
            KeepaliveCandidate("waiting", 300_000, now - 200 * 60_000L,
                queued = true, queuedSince = now - 50 * 60_000L,
                nextPingAt = now + 5 * 60_000L, pingsSent = 2),
        ), now = now)
        assertEquals(listOf("recent", "big1", "big2"), notDue)
        // Longest-queued overdue chat wins the aging order.
        val ordered = selectKeepaliveSessions(listOf(
            KeepaliveCandidate("recent", 200_000, now),
            KeepaliveCandidate("queued-newer", 400_000, 2_000L,
                queued = true, queuedSince = now - 10 * 60_000L,
                nextPingAt = now - 10 * 60_000L, pingsSent = 1),
            KeepaliveCandidate("queued-older", 250_000, 1_000L,
                queued = true, queuedSince = now - 90 * 60_000L,
                nextPingAt = now - 80 * 60_000L, pingsSent = 4),
        ), now = now)
        assertEquals(listOf("recent", "queued-older", "queued-newer"), ordered)
    }

    @Test
    fun `promotion work rechecks overdue queued chat instead of dying`() {
        val now = 1_700_000_000_000L
        // Future due time: promotion fires then.
        assertEquals(25L * 60L * 1_000L,
            keepalivePromotionDelayMs(now + 25 * 60_000L, now))
        // Already due and just lost selection: bounded recheck, not
        // an immediate busy loop and not no work at all.
        assertEquals(KEEPALIVE_PROMOTION_RECHECK_MS,
            keepalivePromotionDelayMs(now, now))
        assertEquals(KEEPALIVE_PROMOTION_RECHECK_MS,
            keepalivePromotionDelayMs(now - 39 * 60_000L, now))
        // Wiring: a consumed worker clears enqueue signatures so
        // promoteQueued can re-arm the still-queued chat, and
        // enqueuePromotion uses the recheck delay.
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt").readText()
        assertTrue(keepalive.contains("enqueuedSignatures.remove(sessionId)"))
        assertTrue(keepalive.contains(
            "enqueuedSignatures.remove(sessionId + \"-promote\")"))
        assertTrue(keepalive.contains("keepalivePromotionDelayMs("))
    }

    @Test
    fun `stored exact prefix survives restart update generation and version change`() {
        // Device regression: idle 535m across an app update, msg99
        // restart, keepalive stopped exactPrefixUnavailable and
        // the return request was 0% cached despite the persisted
        // 8-chat/24MB store. Generation equality, the exactOptions
        // gate running before the store read, strict format
        // version, and stop() purging the bytes each discarded a
        // prefix whose system, tools, and routing were unchanged.
        val dir = java.nio.file.Files.createTempDirectory("keepalive-prefix").toFile()
        try {
            val tools = listOf(ToolSchema(
                "shell", "Run", Json.parseToJsonElement("{\"type\":\"object\"}").jsonObject))
            val messages = (1..99).map { i ->
                ChatMessage(
                    if (i % 2 == 1) Role.USER else Role.ASSISTANT,
                    "message $i", id = "m$i")
            }
            val identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1"
            val snapshot = CachePrefixLogger.snapshot(
                "frozen system", tools, messages, identity)
            val stored = KeepalivePrefixStore.Stored(
                generation = "gen-before-update",
                systemPrompt = "frozen system",
                tools = tools,
                messages = messages,
                chat = false,
                providerId = "meta",
                model = "muse-ember-1.1",
                baseUrl = "https://api.meta.ai/v1",
                protocol = "OPENAI_COMPAT",
                cacheRoutingClass = "main",
            )
            val store = KeepalivePrefixStore(dir)
            assertTrue(store.save("s1", stored))
            // Generation restamped by the update re-arm: strict
            // load misses, replay load still reads the bytes.
            assertNull(store.load("s1", "gen-after-update"))
            val loaded = store.loadForReplay("s1")!!
            assertEquals(messages, loaded.messages)
            assertEquals("main", loaded.cacheRoutingClass)
            // Record after restart/update: new generation, new app
            // version, exactOptions=false, and message hashes in a
            // format this build no longer produces. System, tools,
            // routing, and the DB id head are unchanged, so the
            // stored bytes must replay.
            val record = KeepaliveRecord(
                sessionId = "s1", generation = "gen-after-update",
                state = "scheduled", providerId = "meta",
                model = "muse-ember-1.1",
                baseUrl = "https://api.meta.ai/v1",
                protocol = "OPENAI_COMPAT",
                cacheRoutingClass = "main", exactOptions = false,
                chat = false, systemHash = snapshot.systemHash,
                toolsHash = snapshot.toolsHash,
                messageHashes = "legacyformat",
                appVersionCode = 141,
            )
            val persistedIds = messages.map { it.id } + "m100"
            assertTrue(keepaliveStoredPrefixAcceptable(
                record, loaded, identity, persistedIds))
            // Stored bytes do not restore custom reasoning options:
            // restart ping stops when exactOptions is false.
            assertFalse(keepaliveRestartOptionsExact(record))
            assertTrue(keepaliveRestartOptionsExact(
                record.copy(exactOptions = true)))
            // Legacy file without routing fields: hashes plus id
            // head still prove it.
            assertTrue(keepaliveStoredPrefixAcceptable(
                record,
                loaded.copy(
                    providerId = null, model = null, baseUrl = null,
                    protocol = null, cacheRoutingClass = null),
                identity, persistedIds))
            // Any real change still rejects before billing:
            // system, tools, routing class, provider, history head.
            assertFalse(keepaliveStoredPrefixAcceptable(
                record, loaded.copy(systemPrompt = "rebuilt system"),
                identity, persistedIds))
            assertFalse(keepaliveStoredPrefixAcceptable(
                record, loaded.copy(tools = emptyList()),
                identity, persistedIds))
            assertFalse(keepaliveStoredPrefixAcceptable(
                record, loaded.copy(cacheRoutingClass = "other"),
                identity, persistedIds))
            assertFalse(keepaliveStoredPrefixAcceptable(
                record, loaded.copy(providerId = "other"),
                identity, persistedIds))
            assertFalse(keepaliveStoredPrefixAcceptable(
                record, loaded, identity,
                listOf("truncated") + persistedIds.drop(1)))
            // A format version from another build is not a discard
            // gate when the fields parse and content verifies.
            val file = dir.listFiles()!!.single { it.name.endsWith(".json") }
            file.writeText(file.readText().replace(
                "\"version\":1", "\"version\":99"))
            assertEquals(messages, store.loadForReplay("s1")!!.messages)
            // Every stop keeps the bytes except deletion,
            // truncation, and policy blocks: replay re-verifies
            // content and routing before billing, so purging on
            // a new turn, provider change, or failed ping only
            // forfeited the prefix when the reason cleared.
            assertTrue(keepaliveStopKeepsStoredPrefix(
                "exact prefix unavailable after process restart (msg[99] diverged)"))
            assertTrue(keepaliveStopKeepsStoredPrefix(
                "ping failed, not retried: HTTP 500"))
            assertTrue(keepaliveStopKeepsStoredPrefix("new user turn"))
            assertTrue(keepaliveStopKeepsStoredPrefix("new user turn arrived"))
            assertTrue(keepaliveStopKeepsStoredPrefix("provider or model changed"))
            assertTrue(keepaliveStopKeepsStoredPrefix("disabled in settings"))
            assertFalse(keepaliveStopKeepsStoredPrefix("session deleted"))
            assertFalse(keepaliveStopKeepsStoredPrefix("history truncated"))
            assertFalse(keepaliveStopKeepsStoredPrefix(
                "ping failed, not retried: HTTP 403 user_blocked"))
            // Stopped exact-unavailable under the old build re-arms
            // once after an update, never without one.
            val stopped = record.copy(
                state = "stopped",
                detail = "exact prefix unavailable after process restart")
            assertTrue(keepaliveShouldRearmExactUnavailableAfterUpdate(
                stopped, appVersionChanged = true))
            assertFalse(keepaliveShouldRearmExactUnavailableAfterUpdate(
                stopped, appVersionChanged = false))
            assertFalse(keepaliveShouldRearmExactUnavailableAfterUpdate(
                stopped.copy(detail = "new user turn arrived"),
                appVersionChanged = true))
            // Wiring: exactOptions gate runs before stored-byte
            // replay, and recovery re-arms stopped-after-update.
            val keepalive = java.io.File(
                "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt").readText()
            assertTrue(keepalive.indexOf("keepaliveRestartOptionsExact(record)") in
                0 until keepalive.indexOf("loadForReplay(sessionId)"))
            assertTrue(keepalive.contains("allowReprobe = false"))
            assertTrue(keepalive.contains(
                "keepaliveShouldRearmExactUnavailableAfterUpdate("))
            assertTrue(keepalive.contains("keepaliveStopKeepsStoredPrefix(reason)"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `update and failed ping retain exact prefix and registration`() {
        // Device shape: update + 528m idle, chats0 covered0
        // pings0, return cold 0/230204 with system/tools/routing
        // same and append+3. Simulate the full persistence leg:
        // store under the old build, reload through a fresh store
        // instance (process death) with a bumped versionCode and
        // restamped generation, fail a ping, and prove the bytes
        // and the re-arm registration both survive.
        val dir = java.nio.file.Files.createTempDirectory("keepalive-prefix").toFile()
        try {
            val tools = listOf(ToolSchema(
                "shell", "Run", Json.parseToJsonElement("{\"type\":\"object\"}").jsonObject))
            // One synthetic message with no DB id between anchored
            // ones: the id-head rescue must not die on it.
            val messages = listOf(
                ChatMessage(Role.USER, "goal", id = "m1"),
                ChatMessage(Role.ASSISTANT, "compaction summary"),
                ChatMessage(Role.USER, "next", id = "m3"),
            )
            val identity = "OPENAI_COMPAT|https://api.meta.ai/v1|muse-ember-1.1"
            val snapshot = CachePrefixLogger.snapshot(
                "frozen system", tools, messages, identity)
            val stored = KeepalivePrefixStore.Stored(
                generation = "gen-v141", systemPrompt = "frozen system",
                tools = tools, messages = messages, chat = false,
                providerId = "meta", model = "muse-ember-1.1",
                baseUrl = "https://api.meta.ai/v1",
                protocol = "OPENAI_COMPAT", cacheRoutingClass = "main",
            )
            assertTrue(KeepalivePrefixStore(dir).save("s1", stored))
            // App update: new process, new store instance, record
            // JSON round-tripped with versionCode 141 -> 142 and a
            // restamped generation; system/tools/routing identical.
            val record = KeepaliveRecord.fromJson(KeepaliveRecord(
                sessionId = "s1", generation = "gen-v142",
                state = "scheduled", providerId = "meta",
                model = "muse-ember-1.1",
                baseUrl = "https://api.meta.ai/v1",
                protocol = "OPENAI_COMPAT", cacheRoutingClass = "main",
                chat = false, systemHash = snapshot.systemHash,
                toolsHash = snapshot.toolsHash,
                messageHashes = "legacyformat",
                contextTokens = 230_204,
                startedAt = 1_000L, lastMainAt = 1_000L,
                appVersionCode = 142,
            ).toJson())!!
            val persistedIds = listOf("m1", "m2", "m3", "m4", "m5", "m6")
            val loaded = KeepalivePrefixStore(dir).loadForReplay("s1")!!
            assertTrue(keepaliveStoredPrefixAcceptable(
                record, loaded, identity, persistedIds))
            // Anchored head edited: rescue still rejects.
            assertFalse(keepaliveStoredPrefixAcceptable(
                record, loaded, identity,
                listOf("other", "m2", "m3")))
            // Failed ping: stop detail keeps bytes and the
            // registration stays transient-rearmable.
            val failed = record.copy(
                state = "stopped",
                detail = keepaliveFailureDetail("HTTP 500", 0, false),
                stoppedAt = 2_000L,
            )
            assertTrue(keepaliveStopKeepsStoredPrefix(failed.detail))
            assertTrue(keepaliveShouldRearmTransient(
                failed, now = 2_000L + 26 * 60_000L,
                enabled = true, retentionOn = true, maxPings = 24))
            assertEquals(messages,
                KeepalivePrefixStore(dir).loadForReplay("s1")!!.messages)
            // Update-fixable stops re-arm once after a version
            // change; caps, new turns, and policy never do.
            for (detail in listOf(
                "exact prefix unavailable after process restart",
                "recorded provider key unavailable or changed",
                "provider was removed",
                "provider or model changed",
                "unknown or uneconomical price",
                "not eligible: no captured main request to replay exactly",
            )) {
                assertTrue(detail, keepaliveShouldRearmAfterUpdate(
                    failed.copy(detail = detail), appVersionChanged = true))
                assertFalse(detail, keepaliveShouldRearmAfterUpdate(
                    failed.copy(detail = detail), appVersionChanged = false))
            }
            for (detail in listOf(
                "new user turn arrived",
                "keepalive duration cap reached (30h idle period)",
                "cache had evicted, ping repopulated it",
                "ping failed, not retried: HTTP 403 user_blocked",
            )) assertFalse(detail, keepaliveShouldRearmAfterUpdate(
                failed.copy(detail = detail), appVersionChanged = true))
            // A failed/oversized overwrite never destroys the
            // previously stored good prefix.
            val small = KeepalivePrefixStore(dir, maxFileBytes = 4096)
            assertFalse(small.save("s1", stored.copy(
                systemPrompt = "x".repeat(8192))))
            assertEquals("frozen system",
                small.loadForReplay("s1")!!.systemPrompt)
            // Eviction: a covered chat's prefix is protected while
            // unprotected LRU files evict around it.
            val bounded = KeepalivePrefixStore(
                dir, maxFileBytes = 100_000, maxFiles = 2)
            assertTrue(bounded.save("covered", stored))
            assertTrue(bounded.save("other1", stored))
            assertTrue(bounded.save(
                "other2", stored, protectedSessionIds = setOf("covered")))
            assertTrue(bounded.loadForReplay("covered") != null)
            assertTrue(bounded.loadForReplay("other2") != null)
            // Wiring pins: gate stop preserves prior routing and
            // coverage, schedule protects live registrations from
            // eviction, recovery uses the generalized update
            // re-arm, and no purge path bypasses the predicate.
            val keepalive = java.io.File(
                "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt").readText()
            assertTrue(keepalive.contains("priorHasPrefix"))
            assertTrue(keepalive.contains("protectedSessionIds = records.values"))
            assertTrue(keepalive.contains("keepaliveShouldRearmAfterUpdate("))
            assertEquals(
                Regex("prefixStore\\.delete\\(sessionId\\)")
                    .findAll(keepalive).count(),
                Regex("if \\(!keepaliveStopKeepsStoredPrefix\\(reason\\)\\) \\{\\s+prefixStore\\.delete\\(sessionId\\)")
                    .findAll(keepalive).count())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `arm diagnostic separates not eligible from not rearmed`() {
        // No record at all: arming never landed.
        assertEquals("noneNoRecord", keepaliveArmDiagnostic(null))
        val base = KeepaliveRecord(sessionId = "s")
        assertEquals("armed", keepaliveArmDiagnostic(
            base.copy(state = "scheduled")))
        assertEquals("armed", keepaliveArmDiagnostic(
            base.copy(state = "pinging")))
        assertEquals("queued", keepaliveArmDiagnostic(
            base.copy(state = "queued")))
        assertEquals("armedBeforeTurn", keepaliveArmDiagnostic(
            base.copy(state = "stopped", detail = "new user turn",
                coveredBeforeTurn = true)))
        // Gate stop: genuinely not eligible, reason in the stop.
        assertEquals("notEligible", keepaliveArmDiagnostic(
            base.copy(state = "stopped",
                detail = "not eligible: no recorded key identity")))
        assertEquals("disabled", keepaliveArmDiagnostic(
            base.copy(state = "stopped", detail = "disabled in settings")))
        // Eligible but transiently stopped and not re-armed:
        // the registration-bug signature after update/foreground.
        assertEquals("transientNotRearmed", keepaliveArmDiagnostic(
            base.copy(state = "stopped",
                detail = "ping failed, not retried: HTTP 400 boom")))
        assertEquals("transientNotRearmed", keepaliveArmDiagnostic(
            base.copy(state = "stopped",
                detail = "awaiting next main turn after duplicate-item fix")))
        // Diagnostics run after the turn-start cancel overwrote
        // the detail; the preserved prior detail decides.
        assertEquals("transientNotRearmedBeforeTurn",
            keepaliveArmDiagnostic(base.copy(
                state = "stopped", detail = "new user turn",
                priorDetail = "ping failed, not retried: HTTP 400 boom")))
        assertEquals("notEligibleBeforeTurn", keepaliveArmDiagnostic(
            base.copy(state = "stopped", detail = "new user turn",
                priorDetail = "not eligible: context below minimum")))
        assertEquals("stoppedTerminal", keepaliveArmDiagnostic(
            base.copy(state = "stopped",
                detail = "keepalive cached-spend budget reached")))
        // The token survives identity sanitization.
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "keepaliveArm=transientNotRearmed;keepaliveChats=0")!!
        assertTrue(identity, identity.contains(
            "keepaliveArm=transientNotRearmed"))
    }

    @Test
    fun `transient rearm is due now on update and anchored otherwise`() {
        val minute = 60_000L
        val now = 10_000 * minute
        val stopped = KeepaliveRecord(
            sessionId = "s", state = "stopped",
            model = "muse-ember-1.1", systemHash = "system",
            contextTokens = 400_000, exactOptions = false,
            lastMainAt = now - 10 * minute, startedAt = now - 10 * minute,
            currentIntervalMinutes = 25,
            detail = "ping failed, not retried: HTTP 400 boom",
        )
        // Arm-on-update/foreground: eligible transient stop
        // re-arms (exactOptions=false does not block it) and the
        // ping is due now under the new build.
        assertTrue(keepaliveShouldRearmTransient(
            stopped, now, enabled = true, retentionOn = true, maxPings = 24))
        assertEquals(now, keepaliveTransientRearmNextPingAt(
            stopped, now, appVersionChanged = true))
        // No update: interval anchors to last warm activity.
        assertEquals(now + 15 * minute, keepaliveTransientRearmNextPingAt(
            stopped, now, appVersionChanged = false))
        // Due ping executes on any connected network; a future
        // ping stays unmetered with the metered fallback (unknown
        // spacing here, so due+30m; dense spacing is due+5m).
        assertEquals("CONNECTED",
            keepalivePrimaryNetworkType(now, now).name)
        assertEquals("UNMETERED",
            keepalivePrimaryNetworkType(now + minute, now).name)
        assertEquals(31 * minute,
            keepaliveMeteredFallbackDelayMs(now + minute, now))
        assertEquals(6 * minute,
            keepaliveMeteredFallbackDelayMs(now + minute, now, spacingMinutes = 15))
        assertNull(keepaliveMeteredFallbackDelayMs(now, now))
    }

    @Test
    fun `arming failure keeps a landed scheduled record`() {
        // Turn-end arm: record landed, enqueue threw. Keeping
        // the registration lets foreground re-enqueue it instead
        // of a stopped gate record un-arming an eligible chat.
        assertTrue(keepaliveArmingFailureKeepsRecord(
            KeepaliveRecord(sessionId = "s", state = "scheduled")))
        assertTrue(keepaliveArmingFailureKeepsRecord(
            KeepaliveRecord(sessionId = "s", state = "queued")))
        assertFalse(keepaliveArmingFailureKeepsRecord(
            KeepaliveRecord(sessionId = "s", state = "stopped")))
        assertFalse(keepaliveArmingFailureKeepsRecord(null))
        // Arm-on-turn-end itself: any warmed main request arms,
        // a policy block never does.
        assertTrue(keepaliveShouldArmAfterTurn(400_000, policyBlocked = false))
        assertFalse(keepaliveShouldArmAfterTurn(400_000, policyBlocked = true))
        assertFalse(keepaliveShouldArmAfterTurn(0, policyBlocked = false))
    }

    @Test
    fun `registration wiring reenqueues and never poisons signatures`() {
        // Source pins (manager is Android-bound): enqueue
        // signatures record only after WorkManager accepted the
        // work, the early-worker return re-arms, the overdue
        // foreground rewrite is once-only, and the transient
        // sweep stamps the version it re-armed under.
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
                .readText()
        assertTrue(keepalive.indexOf(
            "enqueuedSignatures[record.sessionId] = signature") >
            keepalive.indexOf("cancelUniqueWork(workName(record.sessionId) + \"-metered\")"))
        assertTrue(keepalive.contains(
            "keepaliveTransientRearmNextPingAt("))
        assertTrue(keepalive.contains("keepaliveArmDiagnostic(record)"))
        assertTrue(keepalive.contains(
            "keepaliveArmingFailureKeepsRecord(loadRecords()[sessionId])"))
        assertFalse(keepalive.contains(
            "awaiting next main turn after duplicate-item fix\")"))
    }

    @Test
    fun `budget fractions tranche by idle and overnight is proven only`() {
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, finalTurnBoundTokens = 128)!!
        assertEquals(34.0, economics.breakEvenPings, 1e-9)
        assertEquals(0.25, CacheKeepalivePolicy.DENSE_BUDGET_FRACTION, 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.EARLY_BUDGET_FRACTION, 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.BASE_BUDGET_FRACTION, 0.0)
        assertEquals(0.65, CacheKeepalivePolicy.OVERNIGHT_BUDGET_FRACTION, 0.0)
        // Tranche boundaries: idle <120 dense, 120..240 early, else base.
        assertEquals(0.25, CacheKeepalivePolicy.budgetFraction(0, 15, 0), 0.0)
        assertEquals(0.25, CacheKeepalivePolicy.budgetFraction(119, 15, 8), 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.budgetFraction(120, 15, 8), 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.budgetFraction(121, 20, 8), 0.0)
        assertEquals(0.40, CacheKeepalivePolicy.budgetFraction(240, 30, 10), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(241, 45, 11), 0.0)
        // Overnight 0.65 only with proven survival at the spacing.
        val now = 1_000_000L
        val proven45 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = now)
        assertEquals(0.65, CacheKeepalivePolicy.budgetFraction(
            420, 45, 8, proven45, now), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(420, 45, 8), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            720, 45, 16,
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 44, updatedAt = now), now), 0.0)
        // Budgets at the decision point follow the same fractions.
        assertEquals(economics.coldMissExtraUsd * 0.25,
            CacheKeepalivePolicy.maxTotalCostUsd(economics, 119, 15, 8), 1e-12)
        assertEquals(economics.coldMissExtraUsd * 0.40,
            CacheKeepalivePolicy.maxTotalCostUsd(economics, 120, 15, 8), 1e-12)
        assertEquals(economics.coldMissExtraUsd * 0.40,
            CacheKeepalivePolicy.maxTotalCostUsd(economics, 121, 20, 8), 1e-12)
        assertEquals(economics.coldMissExtraUsd * 0.50,
            CacheKeepalivePolicy.maxTotalCostUsd(economics, 241, 45, 11), 1e-12)
        assertEquals(economics.coldMissExtraUsd * 0.65,
            CacheKeepalivePolicy.maxTotalCostUsd(
                economics, 720, 45, 16, proven45, now), 1e-12)
        // Forward spend excludes the sunk repopulation baseline.
        assertEquals(0.002, CacheKeepalivePolicy.forwardSpentUsd(0.030, 0.028), 1e-12)
        assertEquals(0.0, CacheKeepalivePolicy.forwardSpentUsd(0.020, 0.028), 0.0)
        assertEquals(0.030, CacheKeepalivePolicy.forwardSpentUsd(0.030, -1.0), 1e-12)
        // Next-ping reserve: cached floor, partial actual, capped
        // at the 95%-hit cost so a cold ping never reserves cold.
        val thresholdCost = economics.cachedPingCostUsd +
            0.05 * economics.coldMissExtraUsd + economics.maxOutputCostUsd
        assertEquals(economics.cachedPingCostUsd,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, 0.0), 1e-12)
        assertEquals(0.0015,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, 0.0015), 1e-12)
        assertEquals(thresholdCost,
            CacheKeepalivePolicy.nextPingReserveUsd(
                economics, economics.coldPingCostUsd), 1e-12)
        assertEquals(thresholdCost,
            CacheKeepalivePolicy.nextPingReserveUsd(economics, 1.0), 1e-12)
    }

    @Test
    fun `first eviction repopulates and protects second eviction stops`() {
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, finalTurnBoundTokens = 128)!!
        val now = 10_000_000L
        val worst = economics.worstCachedPingCostUsd
        // 94.9% is below the 95% stop threshold: the ping already
        // repopulated the prefix, so keepalive continues into
        // protection instead of stopping. Baseline is the total
        // after the cold ping, so forward spend restarts at zero;
        // protection is at most 8 pings inside a 2h window, at
        // the 10m fallback spacing after a short (<=20m) gap.
        val totalAfterCold = 0.001 + economics.coldPingCostUsd
        val repopulated = afterPing(
            economics, hitPercent = 94.9, idleGapMinutes = 15,
            totalCostUsdAfter = totalAfterCold,
            lastCostUsd = economics.coldPingCostUsd)
        assertNull(repopulated.stopDetail)
        assertEquals(1, repopulated.repopulations)
        assertEquals(totalAfterCold, repopulated.budgetBaselineUsd, 1e-12)
        assertEquals(0.0, CacheKeepalivePolicy.forwardSpentUsd(
            totalAfterCold, repopulated.budgetBaselineUsd), 0.0)
        assertEquals(CacheKeepalivePolicy.PROTECT_MAX_PINGS,
            repopulated.protectionPingsRemaining)
        assertEquals(now + CacheKeepalivePolicy.PROTECTION_WINDOW_MS,
            repopulated.protectionEndsAt)
        assertEquals(10, repopulated.protectionIntervalMinutes)
        assertTrue(repopulated.detail, repopulated.detail.contains("protecting"))
        assertEquals(0.25, repopulated.capFraction, 0.0)
        // A longer evicting gap protects at dense 15m, and the
        // detail names the evidence cap strictly below ceiling.
        val probeEvicted = afterPing(
            economics, hitPercent = 0.0, idleGapMinutes = 30,
            evidence = CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 15, evictionCeilingMinutes = 30,
                updatedAt = now),
            provenSurvivalMinutesBefore = 15,
            startedAt = now - 120 * 60_000L,
            totalCostUsdAfter = totalAfterCold,
            lastCostUsd = economics.coldPingCostUsd)
        assertNull(probeEvicted.stopDetail)
        assertEquals(15, probeEvicted.protectionIntervalMinutes)
        assertTrue(probeEvicted.detail,
            probeEvicted.detail.contains("capped at 15m spacing"))
        // Exactly 95% continues as a normal (non-repopulating) ping.
        val threshold = economics.cachedPingCostUsd +
            0.05 * economics.coldMissExtraUsd + economics.maxOutputCostUsd
        val atThreshold = afterPing(
            economics, hitPercent = 95.0, idleGapMinutes = 15,
            totalCostUsdAfter = threshold, lastCostUsd = threshold)
        assertNull(atThreshold.stopDetail)
        assertEquals(0, atThreshold.repopulations)
        assertEquals(0.0, atThreshold.budgetBaselineUsd, 0.0)
        assertEquals(0, atThreshold.protectionPingsRemaining)
        // Protection pings decrement the tranche; exhausting it stops.
        val protecting = afterPing(
            economics, hitPercent = 100.0, idleGapMinutes = 15,
            startedAt = now - 45 * 60_000L,
            totalCostUsdAfter = totalAfterCold + worst, lastCostUsd = worst,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionEndsAt = now + 60 * 60_000L,
            priorProtectionPingsRemaining = 8)
        assertNull(protecting.stopDetail)
        assertEquals(7, protecting.protectionPingsRemaining)
        assertEquals(15, protecting.protectionIntervalMinutes)
        val exhausted = afterPing(
            economics, hitPercent = 100.0, idleGapMinutes = 15,
            startedAt = now - 45 * 60_000L,
            totalCostUsdAfter = totalAfterCold + worst, lastCostUsd = worst,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionEndsAt = now + 60 * 60_000L,
            priorProtectionPingsRemaining = 1)
        assertEquals(0, exhausted.protectionPingsRemaining)
        // Trailing full hit: no cliff stop. Graduated to normal caps
        // with the spent repopulation kept, never refunded.
        assertNull(exhausted.stopDetail)
        assertEquals(1, exhausted.repopulations)
        assertTrue(exhausted.protectionGraduated)
        assertEquals(0L, exhausted.protectionEndsAt)
        // Partial trailing hit at exhaustion keeps the stop.
        val partialExhausted = afterPing(
            economics, hitPercent = 97.0, idleGapMinutes = 15,
            startedAt = now - 45 * 60_000L,
            totalCostUsdAfter = totalAfterCold + worst, lastCostUsd = worst,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionEndsAt = now + 60 * 60_000L,
            priorProtectionPingsRemaining = 1)
        assertTrue(partialExhausted.stopDetail!!,
            partialExhausted.stopDetail.contains("protection exhausted"))
        assertFalse(partialExhausted.protectionGraduated)
        // Full hit but forward spend plus reserve over the normal
        // budget: budget stop, not graduation.
        val overBudgetExhausted = afterPing(
            economics, hitPercent = 100.0, idleGapMinutes = 15,
            startedAt = now - 45 * 60_000L,
            totalCostUsdAfter = totalAfterCold + 0.0068, lastCostUsd = worst,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionEndsAt = now + 60 * 60_000L,
            priorProtectionPingsRemaining = 1)
        assertTrue(overBudgetExhausted.stopDetail!!,
            overBudgetExhausted.stopDetail.contains("cached-spend budget"))
        // Later eviction after graduation is the second eviction:
        // stop, never a second repopulation.
        val evictedAfterGraduation = afterPing(
            economics, hitPercent = 0.0, idleGapMinutes = 22,
            startedAt = now - 300 * 60_000L,
            totalCostUsdAfter = totalAfterCold + worst +
                economics.coldPingCostUsd,
            lastCostUsd = economics.coldPingCostUsd,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionEndsAt = 0L,
            priorProtectionPingsRemaining = 0,
            priorProtectionGraduated = true)
        assertEquals(1, evictedAfterGraduation.repopulations)
        assertTrue(evictedAfterGraduation.stopDetail!!,
            evictedAfterGraduation.stopDetail.contains("evicted again"))
        // Graduated full hits keep pinging under normal caps, and
        // the global cap still binds (deferred to the window slide).
        val graduatedPing = afterPing(
            economics, hitPercent = 100.0, idleGapMinutes = 22,
            startedAt = now - 300 * 60_000L,
            totalCostUsdAfter = totalAfterCold + worst, lastCostUsd = worst,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionGraduated = true)
        assertNull(graduatedPing.stopDetail)
        assertEquals(1, graduatedPing.repopulations)
        assertTrue(graduatedPing.protectionGraduated)
        val globalCapped = afterPing(
            economics, hitPercent = 100.0, idleGapMinutes = 22,
            startedAt = now - 300 * 60_000L,
            totalCostUsdAfter = totalAfterCold + worst, lastCostUsd = worst,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionGraduated = true,
            globalEntries = listOf(now to
                CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD))
        assertNull(globalCapped.stopDetail)
        assertTrue(globalCapped.detail,
            globalCapped.detail.contains("global keepalive cost cap"))
        assertTrue(globalCapped.globalRetryAt != null)
        // Second eviction in the same idle period stops, keeping
        // the original baseline; unmeasured usage stops guessing.
        val second = afterPing(
            economics, hitPercent = 94.9, idleGapMinutes = 15,
            startedAt = now - 45 * 60_000L,
            totalCostUsdAfter = totalAfterCold + economics.coldPingCostUsd,
            lastCostUsd = economics.coldPingCostUsd,
            priorRepopulations = 1, priorBudgetBaselineUsd = totalAfterCold,
            priorProtectionEndsAt = now + 60 * 60_000L,
            priorProtectionPingsRemaining = 7)
        assertEquals(1, second.repopulations)
        assertEquals(totalAfterCold, second.budgetBaselineUsd, 1e-12)
        assertTrue(second.stopDetail!!,
            second.stopDetail.contains("evicted again after repopulation"))
        val unmeasured = afterPing(economics, measured = false, hitPercent = 0.0)
        assertTrue(unmeasured.stopDetail!!,
            unmeasured.stopDetail.contains("did not report cache"))
        assertEquals(0, unmeasured.repopulations)
    }

    @Test
    fun `pre-fire gate skips likely cold and unaffordable pings`() {
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, finalTurnBoundTokens = 128)!!
        val now = 10_000_000L
        val worst = economics.worstCachedPingCostUsd
        // Ordinary dense ping fires.
        assertNull(preFire(economics, lastPingCostUsd = worst))
        // Past a learned ceiling with the one repopulation already
        // spent: skip for $0 instead of paying cold again. With
        // the repopulation still available, the ping may fire.
        val ceiling = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 30, evictionCeilingMinutes = 45,
            updatedAt = now)
        assertNull(preFire(
            economics, startedAt = now - 60 * 60_000L,
            lastPingCostUsd = worst, spacingMinutes = 30,
            evidence = ceiling, idleGapMinutes = 60))
        val pastCeiling = preFire(
            economics, startedAt = now - 60 * 60_000L,
            totalCostUsd = 0.030, budgetBaselineUsd = 0.030,
            lastPingCostUsd = worst, evidence = ceiling,
            idleGapMinutes = 60, repopulations = 1,
            protectionEndsAt = now + 60 * 60_000L,
            protectionPingsRemaining = 8)
        assertTrue(pastCeiling!!, pastCeiling.contains("likely cold past"))
        // Likely cold after an app update past proven/dense gap.
        val afterUpdate = preFire(
            economics, startedAt = now - 60 * 60_000L,
            lastPingCostUsd = worst, spacingMinutes = 30,
            evidence = ceiling.copy(evictionCeilingMinutes = 0),
            idleGapMinutes = 60, appVersionChanged = true)
        assertTrue(afterUpdate!!, afterUpdate.contains("likely cold after app update"))
        assertNull(preFire(
            economics, lastPingCostUsd = worst,
            idleGapMinutes = 15, appVersionChanged = true))
        // Protection tranche exhausted by count or by window: a
        // partial trailing hit stops, a trailing full hit graduates
        // into the normal caps instead of cliff-stopping.
        assertTrue(preFire(
            economics, repopulations = 1, protectionPingsRemaining = 0,
            trailingHitPercent = 97.0)!!.contains("protection exhausted"))
        assertTrue(preFire(
            economics, repopulations = 1, protectionPingsRemaining = 8,
            protectionEndsAt = now - 1,
            trailingHitPercent = 97.0)!!.contains("protection exhausted"))
        assertNull(preFire(
            economics, startedAt = now - 300 * 60_000L,
            totalCostUsd = 0.030, budgetBaselineUsd = 0.025,
            lastPingCostUsd = worst, spacingMinutes = 22,
            idleGapMinutes = 22, repopulations = 1,
            protectionPingsRemaining = 0, trailingHitPercent = 100.0))
        // Graduated records are not tranche-gated at all.
        assertNull(preFire(
            economics, startedAt = now - 300 * 60_000L,
            totalCostUsd = 0.030, budgetBaselineUsd = 0.025,
            lastPingCostUsd = worst, spacingMinutes = 22,
            idleGapMinutes = 22, repopulations = 1,
            protectionPingsRemaining = 0, trailingHitPercent = 97.0,
            protectionGraduated = true))
        // Normal caps still bind at graduation: max pings, budget.
        assertTrue(preFire(
            economics, pingsSent = 36, maxPings = 36,
            startedAt = now - 300 * 60_000L,
            totalCostUsd = 0.030, budgetBaselineUsd = 0.025,
            lastPingCostUsd = worst, spacingMinutes = 22,
            idleGapMinutes = 22, repopulations = 1,
            protectionPingsRemaining = 0,
            trailingHitPercent = 100.0)!!.contains("max pings"))
        assertTrue(preFire(
            economics, startedAt = now - 300 * 60_000L,
            totalCostUsd = 0.040, budgetBaselineUsd = 0.025,
            lastPingCostUsd = worst, spacingMinutes = 22,
            idleGapMinutes = 22, repopulations = 1,
            protectionPingsRemaining = 0,
            trailingHitPercent = 100.0)!!.contains("cached-spend budget"))
        // Likely cold and the remaining budget cannot fund
        // protection (fewer than 4 worst-case cached pings).
        val unaffordable = preFire(
            economics, startedAt = now - 300 * 60_000L,
            totalCostUsd = 0.012, lastPingCostUsd = worst,
            idleGapMinutes = 100)
        assertTrue(unaffordable!!, unaffordable.contains("protection unaffordable"))
        // Plain budget gate still names the cached-spend budget.
        val overBudget = preFire(
            economics, totalCostUsd = 0.0065, lastPingCostUsd = worst)
        assertTrue(overBudget!!, overBudget.contains("cached-spend budget"))
    }

    @Test
    fun `provisional ceiling decays locks on confirmation and clears on hit`() {
        val day = 24L * 60L * 60L * 1_000L
        val t0 = 1_000_000_000L
        assertEquals(7L * day, CacheKeepalivePolicy.PROVISIONAL_CEILING_TTL_MS)
        assertEquals(2, CacheKeepalivePolicy.CEILING_CONFIRMATIONS_TO_LOCK)
        // One eviction past proof: provisional ceiling.
        val provisional = CacheKeepalivePolicy.recordEvidence(
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 20, updatedAt = t0),
            idleGapMinutes = 25, hitPercent = 0.0, now = t0)
        assertEquals(25, provisional.evictionCeilingMinutes)
        assertEquals(1, provisional.ceilingEvictions)
        assertEquals(t0, provisional.ceilingUpdatedAt)
        assertEquals(20, CacheKeepalivePolicy.evidenceCapMinutes(provisional, t0))
        // Decays after 7d (strictly past), keeping proof and counts.
        assertEquals(25, provisional.fresh(
            t0 + CacheKeepalivePolicy.PROVISIONAL_CEILING_TTL_MS)
            .evictionCeilingMinutes)
        val decayed = provisional.fresh(
            t0 + CacheKeepalivePolicy.PROVISIONAL_CEILING_TTL_MS + 1)
        assertEquals(0, decayed.evictionCeilingMinutes)
        assertEquals(0, decayed.ceilingEvictions)
        assertEquals(0L, decayed.ceilingUpdatedAt)
        assertEquals(20, decayed.provenSurvivalMinutes)
        assertEquals(1, decayed.evictions)
        assertEquals(45, CacheKeepalivePolicy.evidenceCapMinutes(
            provisional, t0 + CacheKeepalivePolicy.PROVISIONAL_CEILING_TTL_MS + 1))
        // A near-ceiling eviction (gap <= ceiling + 15) confirms
        // and locks the ceiling to the 30d stale horizon.
        val confirmed = CacheKeepalivePolicy.recordEvidence(
            provisional, idleGapMinutes = 40, hitPercent = 0.0, now = t0 + day)
        assertEquals(25, confirmed.evictionCeilingMinutes)
        assertEquals(2, confirmed.ceilingEvictions)
        assertEquals(t0 + day, confirmed.ceilingUpdatedAt)
        assertEquals(25, confirmed.fresh(t0 + 9 * day).evictionCeilingMinutes)
        assertEquals(25, confirmed.fresh(
            t0 + day + CacheKeepalivePolicy.EVIDENCE_STALE_MS)
            .evictionCeilingMinutes)
        assertEquals(CacheKeepalivePolicy.Evidence(), confirmed.fresh(
            t0 + day + CacheKeepalivePolicy.EVIDENCE_STALE_MS + 1))
        // A far-larger gap evicting does not confirm the tight
        // ceiling: it stays provisional and still decays from the
        // original ceiling stamp despite the newer update.
        val far = CacheKeepalivePolicy.recordEvidence(
            provisional, idleGapMinutes = 100, hitPercent = 0.0, now = t0 + day)
        assertEquals(25, far.evictionCeilingMinutes)
        assertEquals(1, far.ceilingEvictions)
        assertEquals(t0, far.ceilingUpdatedAt)
        assertEquals(2, far.evictions)
        assertEquals(0, far.fresh(
            t0 + CacheKeepalivePolicy.PROVISIONAL_CEILING_TTL_MS + 1)
            .evictionCeilingMinutes)
        // A full hit at/past the ceiling disproves and clears it;
        // a full hit below it keeps the provisional ceiling.
        val cleared = CacheKeepalivePolicy.recordEvidence(
            provisional, idleGapMinutes = 25, hitPercent = 100.0, now = t0 + day)
        assertEquals(25, cleared.provenSurvivalMinutes)
        assertEquals(0, cleared.evictionCeilingMinutes)
        assertEquals(0, cleared.ceilingEvictions)
        assertEquals(0L, cleared.ceilingUpdatedAt)
        val below = CacheKeepalivePolicy.recordEvidence(
            provisional, idleGapMinutes = 24, hitPercent = 100.0, now = t0 + day)
        assertEquals(24, below.provenSurvivalMinutes)
        assertEquals(25, below.evictionCeilingMinutes)
        assertEquals(1, below.ceilingEvictions)
        // Legacy evidence (no ceiling stamp/count) decays from
        // its update stamp instead of locking for 30d.
        val legacy = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 20, evictionCeilingMinutes = 25,
            evictions = 1, updatedAt = t0)
        assertEquals(25, legacy.fresh(t0 + 7 * day).evictionCeilingMinutes)
        assertEquals(0, legacy.fresh(t0 + 7 * day + 1).evictionCeilingMinutes)
    }

    @Test
    fun `legacy eviction stop rearms once only fresh after update`() {
        val minute = 60_000L
        val now = 10_000 * minute
        val anchor = now - 60 * minute
        val legacy = KeepaliveRecord(
            sessionId = "s", state = "stopped", systemHash = "system",
            detail = "cache had evicted, ping repopulated it; stopping keepalive",
            lastPingAt = anchor, stoppedAt = anchor)
        assertTrue(keepaliveLegacyEvictionStop(legacy))
        // Fresh (<=2h protection window) after an update: re-arm.
        assertTrue(keepaliveShouldRearmAfterUpdate(
            legacy, appVersionChanged = true, now = now))
        assertTrue(keepaliveShouldRearmAfterUpdate(
            legacy, appVersionChanged = true,
            now = anchor + CacheKeepalivePolicy.PROTECTION_WINDOW_MS))
        // Stale, no update, already repopulated, or already
        // baselined: never re-arm (once only).
        assertFalse(keepaliveShouldRearmAfterUpdate(
            legacy, appVersionChanged = true,
            now = anchor + CacheKeepalivePolicy.PROTECTION_WINDOW_MS + 1))
        assertFalse(keepaliveShouldRearmAfterUpdate(
            legacy, appVersionChanged = false, now = now))
        assertFalse(keepaliveLegacyEvictionStop(legacy.copy(repopulations = 1)))
        assertFalse(keepaliveShouldRearmAfterUpdate(
            legacy.copy(repopulations = 1), appVersionChanged = true, now = now))
        assertFalse(keepaliveShouldRearmAfterUpdate(
            legacy.copy(budgetBaselineUsd = 0.01),
            appVersionChanged = true, now = now))
        assertFalse(keepaliveShouldRearmAfterUpdate(
            legacy.copy(state = "scheduled"), appVersionChanged = true, now = now))
        // The retention-probe wording is the same legacy stop.
        val probe = legacy.copy(
            detail = "retention probe evicted at 60m idle, ping repopulated it")
        assertTrue(keepaliveLegacyEvictionStop(probe))
        assertTrue(keepaliveShouldRearmAfterUpdate(
            probe, appVersionChanged = true, now = now))
        assertFalse(keepaliveShouldRearmAfterUpdate(
            probe.copy(repopulations = 1), appVersionChanged = true, now = now))
    }

    @Test
    fun `diagnostic scheduled interval is 15 for stored auto`() {
        // Schedule seam: stored 25 (auto) schedules dense 15m, so
        // the diagnostic interval for a freshly armed chat is 15;
        // sparse 45 stays 45. Source pin (manager is Android-bound).
        val none = CacheKeepalivePolicy.Evidence()
        assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(25, 0, 0, none, 0L))
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(45, 0, 0, none, 0L))
        val keepalive = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .takeIf { it.isFile }?.readText()
            ?: java.io.File(
                "app/src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
                .readText()
        assertTrue(keepalive.contains(
            "val interval = CacheKeepalivePolicy.nextIntervalMinutes(\n" +
                "            settings.cacheKeepaliveIntervalMinutes, 0, 0,"))
        assertTrue(keepalive.contains("currentIntervalMinutes = interval,"))
        assertTrue(keepalive.contains(
            "nextPingAt = now + TimeUnit.MINUTES.toMillis(interval.toLong()),"))
        assertTrue(keepalive.contains(
            "\"keepaliveIntervalMin=\${record.currentIntervalMinutes}\""))
        assertTrue(keepalive.contains(
            "\"keepalivePhase=\${keepalivePhase(record, now)}\""))
        assertTrue(keepalive.contains(
            "\"keepaliveScheduledGapMin=\${record.lastScheduledGapMin}\""))
        // Phase names the dense/ladder/protect state by idle age.
        val now = 10_000_000L
        assertEquals("dense", keepalivePhase(
            KeepaliveRecord(sessionId = "s", startedAt = now - 60 * 60_000L), now))
        assertEquals("ladder", keepalivePhase(
            KeepaliveRecord(sessionId = "s", startedAt = now - 120 * 60_000L), now))
        assertEquals("protect", keepalivePhase(
            KeepaliveRecord(
                sessionId = "s", startedAt = now - 60 * 60_000L,
                repopulations = 1, protectionPingsRemaining = 8,
                protectionEndsAt = now + 60 * 60_000L), now))
        // Telemetry row carries phase/gaps/repopulation/forward/cap.
        assertEquals(
            "event=ping idleSinceLastTouchMin=15 prefixTokens=400000 " +
                "cachedTokens=400000 outputTokens=1 intervalMin=15 " +
                "appVersionChanged=0 phase=dense scheduledGapMin=15 " +
                "actualGapMin=15 repopulated=0 repopulations=0 " +
                "forwardSpentUsd=0.000806 capFraction=0.250",
            keepaliveTelemetryRow(
                "ping", 15, 400_000, 400_000, 1, 15, false,
                phase = "dense", scheduledGapMin = 15, actualGapMin = 15,
                repopulated = false, repopulations = 0,
                forwardSpentUsd = 0.000806, capFraction = 0.25))
    }
    @Test
    fun `no retention stays dense and never earns overnight budget`() {
        val none = CacheKeepalivePolicy.Evidence()
        for (idle in listOf(0, 119, 120, 500)) {
            for (streak in listOf(0, 8, 26)) {
                assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(
                    15, idle, streak, none, 0L, noRetention = true))
            }
        }
        // Sparse opt-out still exact; protection still wins.
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            45, 500, 26, none, 0L, noRetention = true))
        assertEquals(10, CacheKeepalivePolicy.nextIntervalMinutes(
            15, 500, 26, none, 0L,
            protectionIntervalMinutes = 10, noRetention = true))
        // Budget: .25 dense, then .50 base, never .40/.60.
        assertEquals(0.25, CacheKeepalivePolicy.budgetFraction(
            119, 15, 8, noRetention = true), 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            120, 15, 8, noRetention = true), 0.0)
        val now = 1_000_000L
        val proven = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = now)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            420, 15, 8, proven, now, noRetention = true), 0.0)
        // Telemetry names the regime.
        val row = keepaliveTelemetryRow(
            event = "ping", idleSinceLastTouchMin = 200,
            prefixTokens = 1000, cachedTokens = 900, outputTokens = 1,
            intervalMin = 15, appVersionChanged = false,
            phase = "dense", noRetention = true)
        assertTrue(row.contains("noRetention=1"))
        assertTrue(row.contains("phase=dense"))
    }

    @Test
    fun `incident vector graduates past tranche expiry at base fraction`() {
        // 4.1-149 device vector: 18 pings, repopulations=1, forward
        // $0.005278, streak 7, gap 22m, trailing 100%. Streak 7 never
        // reaches the overnight 0.65 fraction; base 0.50 applies and
        // forward plus reserve fits, so pinging continues.
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 376_093, finalTurnBoundTokens = 128)!!
        val now = 10_000_000L
        assertNull(preFire(
            economics, pingsSent = 18, maxPings = 36,
            startedAt = now - 543 * 60_000L,
            totalCostUsd = 0.025278, budgetBaselineUsd = 0.020,
            lastPingCostUsd = 0.0008, spacingMinutes = 22,
            fullHitStreak = 7, idleGapMinutes = 22,
            repopulations = 1, protectionPingsRemaining = 0,
            trailingHitPercent = 100.0))
        val decision = afterPing(
            economics, hitPercent = 100.0, idleGapMinutes = 22,
            pingsSentAfter = 18, maxPingsSetting = 36,
            startedAt = now - 543 * 60_000L,
            totalCostUsdAfter = 0.025278, lastCostUsd = 0.0008,
            nextIntervalMinutes = 22, fullHitStreak = 7,
            priorRepopulations = 1, priorBudgetBaselineUsd = 0.020,
            priorProtectionEndsAt = now - 1,
            priorProtectionPingsRemaining = 3)
        assertNull(decision.stopDetail)
        assertEquals(1, decision.repopulations)
        assertTrue(decision.protectionGraduated)
        assertEquals(0.50, decision.capFraction, 0.0)
        // Streak 8 with proven survival at idle >= 420m still earns
        // the overnight fraction; streak 7 does not.
        val proven = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = now)
        assertEquals(0.50, CacheKeepalivePolicy.budgetFraction(
            543, 22, 7, proven, now), 0.0)
        assertEquals(0.65, CacheKeepalivePolicy.budgetFraction(
            543, 22, 8, proven, now), 0.0)
    }

    @Test fun `large prefix spacing spreads budget overnight`() {
        val none = CacheKeepalivePolicy.Evidence()
        val now = 1_000_000L
        val proven45 = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 45, updatedAt = now)
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(25, 500, 26, none, 0L))
        // Overnight tranche (fraction 0.65): ladder/proven spacing
        // up to the 45m probe cap, never the old dense 15m cliff.
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 500, 26, proven45, now, prefixTokens = 602_977,
            budgetFraction = 0.65))
        // Proven spacing stretches in the base tranche too; cap
        // 25m only while survival past 25m is unproven. User
        // sparse spacing stays exact.
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 500, 26, proven45, now, prefixTokens = 602_977,
            budgetFraction = 0.50))
        assertEquals(25, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 500, 26, none, 0L, prefixTokens = 602_977,
            budgetFraction = 0.50))
        assertEquals(30, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 500, 26,
            CacheKeepalivePolicy.Evidence(
                provenSurvivalMinutes = 30, updatedAt = now),
            now, prefixTokens = 602_977, budgetFraction = 0.50))
        assertEquals(45, CacheKeepalivePolicy.nextIntervalMinutes(
            45, 500, 26, none, 0L, prefixTokens = 783_016))
        // Dense phase: proven 25m+ survival spreads at 25m instead
        // of front-loading 15m; unproven large prefixes stay dense.
        assertEquals(25, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 0, 0, proven45, now, prefixTokens = 602_977))
        assertEquals(15, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 0, 0, none, 0L, prefixTokens = 602_977))
        // Evidence ceiling still binds below the overnight cap:
        // proven 20m with a 25m ceiling caps spacing at 20m.
        val ceiling = CacheKeepalivePolicy.Evidence(
            provenSurvivalMinutes = 20, evictionCeilingMinutes = 25,
            updatedAt = now)
        assertEquals(20, CacheKeepalivePolicy.nextIntervalMinutes(
            25, 500, 26, ceiling, now, prefixTokens = 602_977,
            budgetFraction = 0.65))
        // Economics fixture, Dec 31, 2026 shape: 602,977 tokens,
        // proven 45m survival. Fewer early dense pings (25m dense
        // when proven) plus proven 45m spacing: ping 19 lands at
        // 755m and ping 21 at 845m inside the old 21-ping count,
        // so a 756m return is warm without the fraction increase.
        // Unproven survival does not cover 756m on this budget:
        // 25m cap until overnight, then 45m probe, ping 21 at
        // 440m scheduled. The 0.65 overnight fraction buys about
        // 2 extra pings (~5.9 percent of one miss) for the
        // proven-30m case, whose ping 22 lands at 740m.
        var idle = 0
        var lastPing = 0
        for (streak in 0 until 21) {
            val fraction = if (idle >= 420) 0.65 else 0.50
            idle += CacheKeepalivePolicy.nextIntervalMinutes(
                25, idle, streak, proven45, now,
                prefixTokens = 602_977, budgetFraction = fraction)
            lastPing = idle
            if (streak == 18) assertEquals(755, idle)
        }
        assertEquals(845, lastPing)
        assertTrue(lastPing >= 756)
        assertEquals(0.65, CacheKeepalivePolicy.OVERNIGHT_BUDGET_FRACTION, 0.0)
        assertEquals(0.50, CacheKeepalivePolicy.BASE_BUDGET_FRACTION, 0.0)
    }
    @Test fun `prefix exact requires no mismatch or offset, dedupe stays exact`() {
        val exact = KeepaliveRecord(
            sessionId = "s", lastInputTokens = 783_016,
            lastPrefixHash = "full", lastMismatchBucket = "none",
            lastFirstDiffOffset = -1, lastDedupedCount = 0)
        assertTrue(keepalivePrefixExact(exact))
        assertFalse(keepalivePrefixExact(
            exact.copy(lastMismatchBucket = "tools")))
        assertFalse(keepalivePrefixExact(
            exact.copy(lastFirstDiffOffset = 0)))
        // Main serializer dedupes the same way, so a deduped ping
        // prefix is the main wire prefix (Dec 30, 2026 double-cold).
        assertTrue(keepalivePrefixExact(
            exact.copy(lastDedupedCount = 1)))
    }

    @Test fun `gap rule names ladder protect interval and carried`() {
        assertEquals("ladder", keepaliveGapRule(20, 15, "ladder", 10))
        assertEquals("protect", keepaliveGapRule(10, 20, "protect", 10))
        assertEquals("interval", keepaliveGapRule(15, 15, "dense", 10))
        assertEquals("dense", keepaliveGapRule(15, 0, "dense", 10))
        assertEquals("sparseUser", keepaliveGapRule(45, 0, "ladder", 45))
        assertEquals("sparseUser", keepaliveGapRule(25, 25, "interval", 25))
        assertEquals("ladder", keepaliveGapRule(25, 20, "ladder", 10))
        assertEquals("carried", keepaliveGapRule(18, 15, "dense", 10))
        assertEquals("unknown", keepaliveGapRule(-1, 15, "dense", 10))
    }

    @Test fun `recent hash match requires full system tools messages`() {
        val now = 10_000_000L
        val messages = listOf("m1", "m2")
        val full = keepaliveFullPrefixHash("system", "tools", messages)
        val record = KeepaliveRecord(
            sessionId = "s", systemHash = "system", toolsHash = "tools",
            messageHashes = messages.joinToString(","),
            lastPingAt = now - 60_000L, lastPrefixHash = full,
            lastToolsHash = "tools")
        assertTrue(keepaliveRecentFullPrefixMatch(record, now))
        assertFalse(keepaliveRecentFullPrefixMatch(
            record.copy(lastToolsHash = "other-tools"), now))
        assertFalse(keepaliveRecentFullPrefixMatch(
            record.copy(lastPrefixHash = keepaliveFullPrefixHash(
                "system", "other-tools", messages)), now))
        assertFalse(keepaliveRecentFullPrefixMatch(
            record.copy(lastPrefixHash = keepaliveFullPrefixHash(
                "system", "tools", listOf("m1", "changed"))), now))
        assertFalse(keepaliveRecentFullPrefixMatch(
            record.copy(lastPrefixHash = "system"), now))
    }
    @Test fun `manual compaction guard blocks ping start until fold ends`() {
        val guard = ManualCompactionGuard()
        assertFalse(guard.active("sid"))
        assertTrue(guard.enter("sid"))
        assertTrue(guard.active("sid"))
        // Nested entry is not outermost; other chats unaffected.
        assertFalse(guard.enter("sid"))
        assertFalse(guard.active("other"))
        guard.exit("sid")
        assertFalse(guard.active("sid"))
        // Source contract: coordination marks, cancels, waits out
        // the in-flight ping on pingMutex, and both ping start and
        // re-arm check the guard, so no double-send race remains.
        val source = java.io.File(
            "src/main/java/com/androidharness/app/agent/CacheKeepalive.kt")
            .readText()
        assertTrue(source.contains("suspend fun <T> withManualCompaction"))
        assertTrue(source.contains("cancel(\"manual compaction\", sessionId)"))
        assertTrue(source.contains("pingMutex.withLock { }"))
        assertTrue(source.contains(
            "if (manualCompactionActive(sessionId)) return"))
    }
}
