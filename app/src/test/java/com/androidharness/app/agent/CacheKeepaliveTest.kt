package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.MetaReasoningSummary
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.OpenAiCompatProvider
import com.androidharness.app.llm.OpenAiResponsesProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderApiKey
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.ProviderKeyPool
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

    @Test
    fun `economics gates to large exact Meta Ember only`() {
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183)
        assertTrue(economics != null)
        assertEquals(0.001700622, economics!!.cachedPingCostUsd, 0.0000001)
        assertTrue(economics.breakEvenPings > 30.0)
        assertNull(CacheKeepalivePolicy.economics("muse-ember-1.1", 99_999))
        assertNull(CacheKeepalivePolicy.economics("muse-spark-1.3", 850_183))
        assertNull(CacheKeepalivePolicy.economics("muse-wonder-1.0", 850_183))
        assertNull(CacheKeepalivePolicy.economics("unknown-model", 850_183))
        assertTrue(CacheKeepalivePolicy.eligible(config(), 850_183))
        assertFalse(CacheKeepalivePolicy.eligible(config(baseUrl = "https://api.meta.ai.evil.example/v1"), 850_183))
        assertFalse(CacheKeepalivePolicy.eligible(config(type = ProviderType.ANTHROPIC), 850_183))
    }

    @Test
    fun `interval ping duration and cost caps are bounded`() {
        assertEquals(10, CacheKeepalivePolicy.intervalMinutes(31))
        assertEquals(10, CacheKeepalivePolicy.intervalMinutes(10))
        assertEquals(25, CacheKeepalivePolicy.intervalMinutes(25))
        assertEquals(24, CacheKeepalivePolicy.maxPings(99))
        assertTrue(CacheKeepalivePolicy.shouldContinue(11, 12, 0L, 1_000L, 0.02, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(12, 12, 0L, 1_000L, 0.02, 0.002))
        // A ping landing exactly on the 12 hour boundary is inside
        // the duration cap; one millisecond past it is not.
        assertEquals(12L * 60L * 60L * 1_000L, CacheKeepalivePolicy.MAX_DURATION_MS)
        assertTrue(CacheKeepalivePolicy.shouldContinue(35, 36, 0L, CacheKeepalivePolicy.MAX_DURATION_MS, 0.0, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(1, 12, 0L, CacheKeepalivePolicy.MAX_DURATION_MS + 1, 0.0, 0.002))
        assertFalse(CacheKeepalivePolicy.shouldContinue(1, 12, 0L, 1_000L, 0.049, 0.002))
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183)!!
        assertEquals(0.0433, CacheKeepalivePolicy.maxTotalCostUsd(economics), 0.0002)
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
            metaReasoningSummary = MetaReasoningSummary.CONCISE, temperature = 0.2,
            metaCacheRetention24h = false, debugGroup = "main-turn", debugAttempt = 3, debugKeySlot = 0,
        )
        val options = cacheKeepaliveOptions(captured, keySlot = 2)
        assertEquals("keepalive", options.cacheClass)
        assertEquals("main", options.cacheRoutingClass)
        // Captured generation params replay exactly, never current settings
        // or a thinking-off small-output variant.
        assertEquals(32_768, options.maxOutputTokens)
        assertEquals(ThinkingLevel.MAX, options.thinking)
        assertEquals(MetaReasoningSummary.CONCISE, options.metaReasoningSummary)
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
    fun `cold ping reserve bounds total spend at the explicit hard cap`() {
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 850_183, maxOutputTokens = 32_768)!!
        // Full input price on main input plus the bounded final reply,
        // plus captured max output at the output price.
        assertEquals(0.07327537, economics.coldPingCostUsd, 0.0000001)
        assertEquals(0.0114688, economics.maxOutputCostUsd, 0.0000001)
        assertEquals(economics.cachedPingCostUsd + economics.maxOutputCostUsd,
            economics.worstCachedPingCostUsd, 0.0000001)
        val budget = CacheKeepalivePolicy.maxTotalCostUsd(economics)
        val hardCap = CacheKeepalivePolicy.hardCapUsd(economics)
        // Worst-case bound: cold-miss extra plus one worst cached
        // ping, which is exactly one cold ping. The old cap
        // (budget + cold) let a streak spend the budget and then pay
        // cold on top.
        assertEquals(economics.coldMissExtraUsd + economics.worstCachedPingCostUsd,
            hardCap, 0.0000001)
        assertEquals(economics.coldPingCostUsd, hardCap, 0.0000001)
        assertTrue(hardCap < budget + economics.coldPingCostUsd)
        // First ping: spent 0 + cold reserve fits the bound exactly.
        assertTrue(CacheKeepalivePolicy.shouldContinue(
            0, 24, 0L, 1_000L, 0.0, economics.cachedPingCostUsd, budget,
            worstCaseNextPingCostUsd = economics.coldPingCostUsd, hardCapUsd = hardCap))
        // After one cached ping, a second ping's worst case breaks
        // the bound however likely a hit is: refused, named hard cap.
        val afterOne = economics.cachedPingCostUsd
        assertFalse(CacheKeepalivePolicy.shouldContinue(
            1, 24, 0L, 1_000L, afterOne, economics.cachedPingCostUsd, budget,
            worstCaseNextPingCostUsd = economics.coldPingCostUsd, hardCapUsd = hardCap))
        assertTrue(CacheKeepalivePolicy.shouldContinueReason(
            1, 24, 0L, 1_000L, afterOne, economics.cachedPingCostUsd, budget,
            worstCaseNextPingCostUsd = economics.coldPingCostUsd,
            hardCapUsd = hardCap)!!.contains("hard cost cap"))
        // A tighter hard cap binds on the reserve even at spent 0.
        assertFalse(CacheKeepalivePolicy.shouldContinue(
            0, 24, 0L, 1_000L, 0.0, economics.cachedPingCostUsd, budget,
            worstCaseNextPingCostUsd = economics.coldPingCostUsd,
            hardCapUsd = economics.coldPingCostUsd - 0.001))
    }

    @Test
    fun `worst case bound arithmetic at 400k ember tokens`() {
        // Gemini review fixture: 400,000 tokens, cached $0.002/1M,
        // uncached $0.07/1M, output $0.35/1M, max output 128.
        val economics = CacheKeepalivePolicy.economics(
            "muse-ember-1.1", 400_000, maxOutputTokens = 128)!!
        assertEquals(0.00080026, economics.cachedPingCostUsd, 1e-8)
        assertEquals(0.02720870, economics.coldMissExtraUsd, 1e-8)
        assertEquals(0.00084506, economics.worstCachedPingCostUsd, 1e-8)
        assertEquals(0.02805376, economics.coldPingCostUsd, 1e-8)
        val hardCap = CacheKeepalivePolicy.hardCapUsd(economics)
        assertEquals(0.02805376, hardCap, 1e-8)
        // The old shape: 19 cached pings then an unexpected cold
        // ping totalled $0.0433, 1.59x the cold-miss extra.
        val oldTotal = 19 * economics.cachedPingCostUsd + economics.coldPingCostUsd
        assertEquals(0.04325862, oldTotal, 1e-8)
        assertTrue(oldTotal > economics.coldMissExtraUsd * 1.5)
        // Under the bound that streak can never form: ping 2 is
        // already refused because spent + cold would exceed
        // extra + one worst cached ping.
        val budget = CacheKeepalivePolicy.maxTotalCostUsd(economics)
        assertTrue(economics.cachedPingCostUsd + economics.coldPingCostUsd > hardCap)
        assertFalse(CacheKeepalivePolicy.shouldContinue(
            1, 24, 0L, 1_000L, economics.cachedPingCostUsd,
            economics.cachedPingCostUsd, budget,
            worstCaseNextPingCostUsd = economics.coldPingCostUsd,
            hardCapUsd = hardCap))
        // And any single ping's worst case is within the bound.
        assertTrue(economics.coldPingCostUsd <= hardCap + 1e-12)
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
        assertEquals(MetaReasoningSummary.DETAILED, ping.metaReasoningSummary)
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
        assertEquals(8 * 60_000L, keepaliveDelayMs(last, 10, last + 2 * 60_000L))
        assertEquals(0L, keepaliveDelayMs(last, 10, last + 10 * 60_000L))
        assertEquals(0L, keepaliveDelayMs(last, 10, last + 60 * 60_000L))
        // Invalid intervals fall back to the existing 10 minute option.
        assertEquals(10 * 60_000L, keepaliveDelayMs(last, 11, last))
    }

    @Test
    fun `multi chat coverage picks largest then most recent within cap`() {
        val selected = selectKeepaliveSessions(listOf(
            Triple("small-recent", 150_000, 9_000L),
            Triple("largest", 900_000, 1_000L),
            Triple("middle-old", 500_000, 2_000L),
            Triple("middle-recent", 500_000, 8_000L),
            Triple("tiny", 100_000, 10_000L),
        ))
        assertEquals(listOf("largest", "middle-recent", "middle-old"), selected)
        assertEquals(3, CacheKeepalivePolicy.MAX_COVERED_CHATS)
        assertEquals(0.15, CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD, 0.0)
    }

    @Test
    fun `global cap reserves worst case ping cost not optimistic cached`() {
        val economics = CacheKeepalivePolicy.economics("muse-ember-1.1", 443_820, 128)!!
        // Worst case is the cold ping, which covers worst cached.
        assertEquals(
            economics.coldPingCostUsd,
            CacheKeepalivePolicy.globalReserveUsd(economics, lastPingCostUsd = 0.0),
            1e-12)
        assertTrue(economics.coldPingCostUsd >= economics.worstCachedPingCostUsd)
        assertTrue(
            CacheKeepalivePolicy.globalReserveUsd(economics, 0.0) >
                CacheKeepalivePolicy.nextPingReserveUsd(economics, 0.0))
        // A last ping pricier than the cold bound still reserves itself.
        assertEquals(
            0.20,
            CacheKeepalivePolicy.globalReserveUsd(economics, lastPingCostUsd = 0.20),
            1e-12)
        // Window nearly spent: optimistic reserve would send, worst
        // case reserve stops, so actual spend cannot overshoot.
        val globalSpent = CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD - 0.01
        assertTrue(globalSpent +
            CacheKeepalivePolicy.nextPingReserveUsd(economics, 0.0) <=
            CacheKeepalivePolicy.MAX_GLOBAL_CACHED_COST_USD)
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
        val stopEval = text.indexOf("val stopDetail = when {")
        val recordWrite = text.indexOf("updateRecord(record, onlyIfGeneration = true)", stopEval)
        assertTrue(stopEval >= 0 && recordWrite > stopEval)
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
            .contains("muse-ember-1.1 only"))
        assertTrue(CacheKeepalivePolicy.ineligibilityReason(config(), 99_999)!!
            .contains("below the 100000 token"))
        // eligible() and the reason never disagree.
        for (candidate in listOf(
            config(), config(model = "muse-wonder-1.0"),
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
        assertTrue(CacheKeepalivePolicy.shouldContinueReason(
            1, 12, 0L, 1_000L, 0.0, 0.002,
            worstCaseNextPingCostUsd = 0.06, hardCapUsd = 0.05)!!
            .contains("hard cost cap"))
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
        assertEquals("hardCostCap", keepaliveStopCap(
            CacheKeepalivePolicy.shouldContinueReason(
                1, 36, 0L, 1_000L, 0.0, 0.002,
                worstCaseNextPingCostUsd = 0.06, hardCapUsd = 0.05)!!))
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
    fun `backoff stretches after consecutive full hits and reverts on partial`() {
        // Default base 10: two full hits per ladder step, cap 30.
        val progression = (0..8).map {
            CacheKeepalivePolicy.backoffIntervalMinutes(10, it)
        }
        assertEquals(listOf(10, 10, 15, 15, 25, 25, 30, 30, 30), progression)
        // User base is the starting point and the floor: a 25 base
        // stretches only to 30, a 45 base never stretches or shortens.
        assertEquals(25, CacheKeepalivePolicy.backoffIntervalMinutes(25, 0))
        assertEquals(30, CacheKeepalivePolicy.backoffIntervalMinutes(25, 2))
        assertEquals(45, CacheKeepalivePolicy.backoffIntervalMinutes(45, 26))
        assertEquals(60, CacheKeepalivePolicy.backoffIntervalMinutes(60, 26))
        // Streak: full hits accumulate, a partial or miss resets to
        // base. The tiny uncached ping tail still counts as full.
        var streak = 0
        repeat(6) {
            streak = CacheKeepalivePolicy.nextFullHitStreak(streak, 365_854, 365_854)
        }
        assertEquals(6, streak)
        assertEquals(30, CacheKeepalivePolicy.backoffIntervalMinutes(10, streak))
        assertEquals(7, CacheKeepalivePolicy.nextFullHitStreak(streak, 365_000, 365_854))
        assertEquals(0, CacheKeepalivePolicy.nextFullHitStreak(streak, 300_000, 365_854))
        assertEquals(0, CacheKeepalivePolicy.nextFullHitStreak(streak, 0, 365_854))
        assertEquals(10, CacheKeepalivePolicy.backoffIntervalMinutes(10, 0))
        // Device fixture: 604 idle minutes, 26 full-hit pings spent
        // the budget at a fixed 10 minutes (last ping ~260m, stop
        // 341m before return). Same 26 pings with backoff land the
        // last ping at 700m, covering the 604m return; the 12h
        // duration cap does not cut it off first.
        assertEquals(260, 26 * 10)
        assertEquals(700, CacheKeepalivePolicy.backoffCoverageMinutes(10, 26))
        assertTrue(CacheKeepalivePolicy.backoffCoverageMinutes(10, 26) > 604)
        assertTrue(CacheKeepalivePolicy.shouldContinue(
            25, 36, 0L, 700 * 60_000L, 0.0175, 0.0007,
            maxTotalCostUsd = 0.0188))
        // Ping detail names the stretched interval and why.
        val detail = keepalivePingDetail(
            ping = 7, idleMinutes = 30, hitPercent = 100.0,
            dedupedCount = 0, recovered = false,
            nextIntervalMinutes = 30, baseIntervalMinutes = 10,
            fullHitStreak = 7)
        assertTrue(detail, detail.contains("next ping in 30m"))
        assertTrue(detail, detail.contains("backoff after 7 consecutive full hits"))
    }

    @Test
    fun `backoff state persists in the durable record`() {
        val record = KeepaliveRecord(
            sessionId = "s", state = "scheduled", pingsSent = 26,
            consecutiveFullHits = 26, currentIntervalMinutes = 30,
            stoppedAt = 123_456L,
        )
        val restored = KeepaliveRecord.fromJson(record.toJson())!!
        assertEquals(26, restored.consecutiveFullHits)
        assertEquals(30, restored.currentIntervalMinutes)
        assertEquals(123_456L, restored.stoppedAt)
        // Legacy records predate backoff: base interval, no streak.
        val legacy = record.toJson().apply {
            remove("consecutiveFullHits")
            remove("currentIntervalMinutes")
            remove("stoppedAt")
        }
        val fromLegacy = KeepaliveRecord.fromJson(legacy)!!
        assertEquals(0, fromLegacy.consecutiveFullHits)
        assertEquals(0, fromLegacy.currentIntervalMinutes)
        assertEquals(0L, fromLegacy.stoppedAt)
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
        assertFalse(isRecoverableStaleStop("not eligible"))
        assertFalse(isRecoverableStaleStop("waiting for idle interval"))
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
}
