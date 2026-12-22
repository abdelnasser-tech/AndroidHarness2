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
import com.androidharness.app.llm.ModelsDev
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.ProviderKeyPool
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Pure economics and eligibility rules for Meta cache keepalive. */
internal object CacheKeepalivePolicy {
    const val MIN_CONTEXT_TOKENS = 100_000
    const val MAX_PING_COST_USD = 0.01
    const val MAX_TOTAL_COST_USD = 0.05
    const val MAX_DURATION_MS = 6L * 60L * 60L * 1_000L
    val INTERVALS = listOf(10, 15, 25, 30, 45, 60)
    val MAX_PINGS = listOf(4, 8, 12, 24, 36)

    data class Economics(
        /** Input cost of one ping when the prefix hits, at the cache-read price. */
        val cachedPingCostUsd: Double,
        /** Extra input cost of one ping when the prefix has evicted, over a hit. */
        val coldMissExtraUsd: Double,
        val breakEvenPings: Double,
        /**
         * Worst case cost of one ping that misses: the whole input at the
         * full input price plus the captured max output at the output price.
         * This is the reserve the cap check holds back; see [hardCapUsd].
         */
        val coldPingCostUsd: Double = 0.0,
        /** Worst case output cost of one ping at the captured max output. */
        val maxOutputCostUsd: Double = 0.0,
    ) {
        /** Worst case cost of one ping that hits, output included. */
        val worstCachedPingCostUsd: Double get() = cachedPingCostUsd + maxOutputCostUsd
    }

    fun economics(model: String, inputTokens: Int, maxOutputTokens: Int = 128): Economics? {
        // Default-on background spending is deliberately Ember 1.1 only.
        // Spark break-even is much tighter and Wonder is far more expensive;
        // unknown or tiered prices never qualify. An unknown output price
        // also disqualifies: the cold-ping reserve could not be bounded.
        if (model != "muse-ember-1.1" || inputTokens < MIN_CONTEXT_TOKENS) return null
        val prices = ModelsDev.metaCachePrices(model, inputTokens.toLong()) ?: return null
        val outputPrice = prices.output ?: return null
        // Ping input is the captured main input plus the final assistant
        // reply that request could not contain, bounded by the captured
        // max output. Price the bound, not the main input alone.
        val pingInputTokens = inputTokens.toLong() + maxOutputTokens.coerceAtLeast(0)
        val cached = pingInputTokens * (prices.read ?: prices.input) / 1_000_000.0
        val coldExtra = pingInputTokens * (prices.input - (prices.read ?: prices.input)) / 1_000_000.0
        if (cached <= 0.0 || cached > MAX_PING_COST_USD || coldExtra < cached * 10.0) return null
        val maxOutputCost = maxOutputTokens.coerceAtLeast(0) * outputPrice / 1_000_000.0
        val coldPing = pingInputTokens * prices.input / 1_000_000.0 + maxOutputCost
        return Economics(cached, coldExtra, coldExtra / cached, coldPing, maxOutputCost)
    }

    fun eligible(config: ProviderConfig, inputTokens: Int, maxOutputTokens: Int = 128): Boolean =
        PromptCachePolicy.isMeta(config.baseUrl) &&
            config.type in setOf(ProviderType.OPENAI_COMPAT, ProviderType.OPENAI_RESPONSES) &&
            economics(config.model, inputTokens, maxOutputTokens) != null

    fun intervalMinutes(value: Int): Int = value.takeIf { it in INTERVALS } ?: 10
    fun maxPings(value: Int): Int = value.takeIf { it in MAX_PINGS } ?: 24

    /**
     * Cached-spend budget for one idle period. Eviction and routing are
     * probabilistic, so never spend close to the full cold-miss saving:
     * cap cached pings at 75 percent of that saving and 5 cents.
     * At 850k Ember tokens this is about $0.043, roughly 25 cached pings.
     *
     * This budget alone does not bound total spend: one cold ping at 850k
     * tokens costs about $0.060 input alone, more than the whole budget,
     * and a strict reserve of the cold cost against this budget would
     * never let a ping run at any eligible size (the cold cost always
     * exceeds 75 percent of the cold-miss extra). The explicit one-miss
     * allowance in [hardCapUsd] is the total bound instead.
     */
    fun maxTotalCostUsd(economics: Economics): Double =
        minOf(MAX_TOTAL_COST_USD, economics.coldMissExtraUsd * 0.75)

    /**
     * Hard total cap for one idle period: the cached-spend budget plus an
     * explicit allowance for exactly one worst case cold ping (full input
     * price plus captured max output). The cap check reserves that cold
     * ping before every send, so one eviction cannot push total spend past
     * this cap, and a miss stops the idle period (see the hit-rate stop in
     * the manager), so the allowance can only be spent once.
     */
    fun hardCapUsd(economics: Economics): Double =
        maxTotalCostUsd(economics) + economics.coldPingCostUsd

    fun shouldContinue(
        pingsSent: Int,
        maxPings: Int,
        startedAt: Long,
        now: Long,
        spentUsd: Double,
        nextPingCostUsd: Double,
        maxTotalCostUsd: Double = MAX_TOTAL_COST_USD,
        worstCaseNextPingCostUsd: Double? = null,
        hardCapUsd: Double? = null,
    ): Boolean = pingsSent < maxPings(maxPings) &&
        now - startedAt < MAX_DURATION_MS &&
        spentUsd + nextPingCostUsd <= maxTotalCostUsd &&
        // Reserve the worst case cold ping against the hard cap. With
        // hardCapUsd from hardCapUsd(economics) this is implied by the
        // budget check above; it is stated explicitly so the bound on
        // total spend is checked, not assumed, and a tighter hard cap
        // passed by a caller binds on its own.
        (worstCaseNextPingCostUsd == null || hardCapUsd == null ||
            spentUsd + worstCaseNextPingCostUsd <= hardCapUsd)
}

internal fun cacheKeepaliveMessages(
    captured: List<ChatMessage>,
    persistedAfterCapture: List<ChatMessage>,
): List<ChatMessage> {
    val stable = captured.filterNot { it.ephemeral }
    val capturedIds = stable.map { it.id }.toSet()
    val finalTurn = persistedAfterCapture.filter { it.id !in capturedIds }
    return stable + finalTurn + ChatMessage(
        role = Role.USER,
        text = "Cache keepalive. Reply OK. Do not call tools.",
        ephemeral = true,
    )
}

/**
 * Ping options replay the captured main request generation params exactly
 * (thinking, reasoning summary, max output, temperature, custom reasoning,
 * forceThinkingOff): they are part of the captured request identity, and
 * substituting current settings or a thinking-off, small-output variant
 * would send a different request than the one that warmed the prefix. The
 * cost of that fidelity is bounded by the cap reserve, which prices the
 * captured max output at the output rate. Only the cache labels change:
 * diagnostics and usage record "keepalive", while the wire routing class
 * stays pinned to the captured main class so the Meta prompt_cache_key
 * matches the main turn exactly. Retention is requested explicitly; the
 * manager only schedules and pings while the user toggle is on. The debug
 * group and attempt are reset so the ping is its own debug-console request,
 * stamped with the recorded key slot it actually sends on.
 */
internal fun cacheKeepaliveOptions(
    captured: RequestOptions,
    keySlot: Int = captured.debugKeySlot,
    registryStrip: Int = 0,
): RequestOptions = captured.copy(
    cacheClass = "keepalive",
    cacheRoutingClass = captured.cacheRoutingClass ?: captured.cacheClass,
    // Never reset the strip level: if the main turn only succeeded after
    // stripping cache fields, or the downgrade registry has since
    // recorded a strip, the ping must send the same stripped field set.
    // Resending the rejected fields would 400 the ping, and this path
    // deliberately has no strip-retry that could bill a second call.
    cacheStrip = maxOf(captured.cacheStrip, registryStrip).coerceIn(0, 3),
    metaCacheRetention24h = true,
    debugGroup = null,
    debugAttempt = 1,
    debugKeySlot = keySlot,
)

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
    return candidate.systemHash == record.systemHash &&
        candidate.toolsHash == record.toolsHash &&
        candidate.messageHashes.size >= record.messageHashes.size &&
        candidate.messageHashes.subList(0, record.messageHashes.size) == record.messageHashes
}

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

/**
 * One-chat Meta cache keepalive. The exact request prefix lives in
 * SideContexts memory while the process survives. Persisted state
 * contains ids, counts, times, cost, and hash-only prefix identity,
 * never prompt text or credentials. If Android kills the process or the
 * app updates before the ping, the worker reconstructs the prefix from
 * the frozen-system and tool-schema disk snapshots plus DB history and
 * verifies it against the recorded hashes; any mismatch stops instead
 * of billing a cold call.
 */
class CacheKeepaliveManager(
    private val context: Context,
    private val container: AppContainer,
) {
    private val prefs = context.getSharedPreferences("cache_keepalive", Context.MODE_PRIVATE)
    private val mutableStatus = MutableStateFlow(loadStatus())
    val status: StateFlow<CacheKeepaliveStatus> = mutableStatus

    private fun loadStatus(): CacheKeepaliveStatus = CacheKeepaliveStatus(
        state = prefs.getString("state", "idle") ?: "idle",
        sessionId = prefs.getString("sessionId", null),
        model = prefs.getString("model", null),
        pingsSent = prefs.getInt("pingsSent", 0),
        lastPingAt = prefs.getLong("lastPingAt", 0L),
        lastInputTokens = prefs.getInt("lastInputTokens", 0),
        lastCachedTokens = prefs.getInt("lastCachedTokens", 0),
        lastCostUsd = prefs.getFloat("lastCostUsd", 0f).toDouble(),
        totalCostUsd = prefs.getFloat("totalCostUsd", 0f).toDouble(),
        nextPingAt = prefs.getLong("nextPingAt", 0L),
        detail = prefs.getString("detail", "") ?: "",
    )

    private fun save(status: CacheKeepaliveStatus) {
        mutableStatus.value = status
        prefs.edit()
            .putString("state", status.state)
            .putString("sessionId", status.sessionId)
            .putString("model", status.model)
            .putInt("pingsSent", status.pingsSent)
            .putLong("lastPingAt", status.lastPingAt)
            .putInt("lastInputTokens", status.lastInputTokens)
            .putInt("lastCachedTokens", status.lastCachedTokens)
            .putFloat("lastCostUsd", status.lastCostUsd.toFloat())
            .putFloat("totalCostUsd", status.totalCostUsd.toFloat())
            .putLong("nextPingAt", status.nextPingAt)
            .putString("detail", status.detail)
            .apply()
    }

    fun cancel(reason: String = "cancelled") {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        val old = mutableStatus.value
        if (old.state == "scheduled" || old.state == "pinging") {
            save(old.copy(state = "stopped", nextPingAt = 0L, detail = reason))
        }
    }

    suspend fun scheduleAfterMainTurn(sessionId: String, config: ProviderConfig, inputTokens: Int) {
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
        if (!settings.cacheKeepaliveEnabled || !settings.metaCacheRetention24h ||
            side == null || keyIdentity == null ||
            !CacheKeepalivePolicy.eligible(config, inputTokens, side.options.maxOutputTokens)
        ) {
            cancel("not eligible")
            return
        }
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
        prefs.edit()
            .putString("generation", generation)
            .putString("providerId", config.id)
            .putString("baseUrl", config.baseUrl)
            .putString("protocol", config.type.name)
            .putString("keyId", keyIdentity.keyId)
            .putInt("keySlot", keyIdentity.slot)
            .putString("keyHash", container.providers.apiKeys(config.id).keys
                .firstOrNull { it.id == keyIdentity.keyId }?.value?.let(::keepaliveKeyHash))
            .putInt("maxOutputTokens", side.options.maxOutputTokens)
            .putString("thinking", side.options.thinking.name)
            .putString("metaReasoningSummary", side.options.metaReasoningSummary.name)
            .putString("cacheClass", side.options.cacheClass)
            .putString("cacheRoutingClass", side.options.cacheRoutingClass ?: side.options.cacheClass)
            .putBoolean("hasTemperature", side.options.temperature != null)
            .putFloat("temperature", side.options.temperature?.toFloat() ?: 0f)
            .putBoolean("forceThinkingOff", side.options.forceThinkingOff)
            .putInt("cacheStrip", side.options.cacheStrip)
            .putBoolean("exactOptions", reconstructable)
            .putBoolean("chat", prefixRecord.chat)
            .putString("systemHash", prefixRecord.systemHash)
            .putString("systemSha256", FrozenSystemCache.sha256(side.systemPrompt))
            .putString("toolsHash", prefixRecord.toolsHash)
            .putString("messageHashes",
                if (reconstructable) prefixRecord.messageHashes.joinToString(",") else "")
            .putString("capturedUserIds",
                if (capturedUserIds.size <= 2_000) capturedUserIds.joinToString(",") else "")
            .putInt("contextLimit", settings.maxContextTokens)
            .putLong("capturedAt", side.capturedAt)
            .putLong("lastMainAt", now)
            .putLong("startedAt", now)
            .putInt("contextTokens", inputTokens)
            .apply()
        val status = CacheKeepaliveStatus(
            state = "scheduled",
            sessionId = sessionId,
            model = config.model,
            detail = "waiting for idle interval",
        )
        save(status)
        enqueue(generation, CacheKeepalivePolicy.intervalMinutes(settings.cacheKeepaliveIntervalMinutes))
    }

    private fun enqueue(generation: String, delayMinutes: Int) {
        val next = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(delayMinutes.toLong())
        save(mutableStatus.value.copy(state = "scheduled", nextPingAt = next))
        val request = OneTimeWorkRequestBuilder<CacheKeepaliveWorker>()
            .setInitialDelay(delayMinutes.toLong(), TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
            )
            .setInputData(workDataOf("generation" to generation))
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    suspend fun ping(generation: String) {
        val status = mutableStatus.value
        val sessionId = status.sessionId ?: return stop("no session")
        if (prefs.getString("generation", null) != generation) return
        val settings = container.settings.settings.first()
        if (!settings.cacheKeepaliveEnabled) return stop("disabled in settings")
        if (!settings.metaCacheRetention24h) return stop("24h retention is off")
        if (container.runManager.isRunning(sessionId)) return stop("chat became active")

        val providerId = prefs.getString("providerId", null)
        val current = container.providers.providers.first().firstOrNull { it.id == providerId }
            ?: return stop("provider was removed")
        if (status.model != current.model ||
            prefs.getString("baseUrl", null) != current.baseUrl ||
            prefs.getString("protocol", null) != current.type.name
        ) return stop("provider or model changed")
        val persisted = container.sessions.messages(sessionId)
        val capturedAt = prefs.getLong("capturedAt", prefs.getLong("lastMainAt", 0L))
        val afterCapture = persisted.filter { it.createdAt >= capturedAt }
        val capturedUserIds = prefs.getString("capturedUserIds", null)
            ?.split(",")?.filter { it.isNotBlank() }?.toSet().orEmpty()
        if (afterCapture.any { it.role == Role.USER && it.id !in capturedUserIds }) {
            return stop("new user turn arrived")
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
            ) return stop("provider or model changed")
            // The captured request in memory must still be the one recorded at
            // schedule time. A replaced side context (a newer main turn) would
            // replay different generation params than the reserve was priced on.
            if (prefs.getInt("maxOutputTokens", -1) != side.options.maxOutputTokens ||
                prefs.getString("thinking", null) != side.options.thinking.name ||
                prefs.getString("metaReasoningSummary", null) != side.options.metaReasoningSummary.name ||
                prefs.getString("cacheRoutingClass", null) !=
                    (side.options.cacheRoutingClass ?: side.options.cacheClass)
            ) return stop("captured generation params changed")
            systemPrompt = side.systemPrompt
            tools = side.tools
            capturedOptions = side.options
            starterApiKey = side.apiKey
            messages = cacheKeepaliveMessages(
                side.messages,
                afterCapture.filter { it.role == Role.ASSISTANT || it.role == Role.TOOL },
            )
        } else {
            val record = KeepalivePrefixRecord(
                systemHash = prefs.getString("systemHash", null)
                    ?: return stop("exact prefix unavailable after process restart"),
                toolsHash = prefs.getString("toolsHash", null)
                    ?: return stop("exact prefix unavailable after process restart"),
                messageHashes = prefs.getString("messageHashes", null)
                    ?.split(",")?.filter { it.isNotBlank() }
                    ?: return stop("exact prefix unavailable after process restart"),
                chat = prefs.getBoolean("chat", false),
            )
            if (!prefs.getBoolean("exactOptions", false)) {
                return stop("exact prefix unavailable after process restart")
            }
            val history = with(container.sessions) {
                container.sessions.historyFor(sessionId).second.withoutSubagentTurns()
            }
            val catalogs = container.providers.catalogs.first()
            val imageCapable = catalogs[current.id]
                ?.firstOrNull { it.id == current.model }?.imageInput
                ?: com.androidharness.app.llm.visionCapable(current.model)
            val candidate = container.engine.persistedPrefix(
                sessionId, record.chat, history,
                prefs.getInt("contextLimit", settings.maxContextTokens),
                imageCapable,
                systemHash = prefs.getString("systemSha256", null),
                config = current,
            ) ?: return stop("exact prefix unavailable after process restart")
            val identity = current.type.name + "|" + current.baseUrl + "|" + current.model
            if (!keepalivePrefixMatches(
                    record, candidate.systemPrompt, candidate.tools,
                    candidate.messages, identity)) {
                return stop("exact prefix unavailable after process restart")
            }
            systemPrompt = candidate.systemPrompt
            tools = candidate.tools
            capturedOptions = reconstructedKeepaliveOptions(
                sessionId = sessionId,
                maxOutputTokens = prefs.getInt("maxOutputTokens", 32_768),
                thinking = runCatching {
                    ThinkingLevel.valueOf(prefs.getString("thinking", null) ?: "OFF")
                }.getOrDefault(ThinkingLevel.OFF),
                metaReasoningSummary = runCatching {
                    com.androidharness.app.data.MetaReasoningSummary.valueOf(
                        prefs.getString("metaReasoningSummary", null) ?: "DETAILED")
                }.getOrDefault(com.androidharness.app.data.MetaReasoningSummary.DETAILED),
                cacheClass = prefs.getString("cacheClass", null) ?: "main",
                cacheRoutingClass = prefs.getString("cacheRoutingClass", null) ?: "main",
                temperature = if (prefs.getBoolean("hasTemperature", false)) {
                    prefs.getFloat("temperature", 0f).toDouble()
                } else null,
                forceThinkingOff = prefs.getBoolean("forceThinkingOff", false),
                cacheStrip = prefs.getInt("cacheStrip", 0),
                modelCatalogs = catalogs,
            )
            starterApiKey = ""
            messages = SideQuestion.closePendingCalls(candidate.messages) + ChatMessage(
                role = Role.USER,
                text = "Cache keepalive. Reply OK. Do not call tools.",
                ephemeral = true,
            )
        }
        if (!CacheKeepalivePolicy.eligible(current, prefs.getInt("contextTokens", 0), capturedOptions.maxOutputTokens)) {
            return stop("model or context no longer eligible")
        }

        val economics = CacheKeepalivePolicy.economics(
            current.model,
            prefs.getInt("contextTokens", 0),
            capturedOptions.maxOutputTokens,
        ) ?: return stop("unknown or uneconomical price")
        val startedAt = prefs.getLong("startedAt", System.currentTimeMillis())
        if (!CacheKeepalivePolicy.shouldContinue(
                status.pingsSent,
                settings.cacheKeepaliveMaxPings,
                startedAt,
                System.currentTimeMillis(),
                status.totalCostUsd,
                economics.cachedPingCostUsd,
                CacheKeepalivePolicy.maxTotalCostUsd(economics),
                worstCaseNextPingCostUsd = economics.coldPingCostUsd,
                hardCapUsd = CacheKeepalivePolicy.hardCapUsd(economics),
            )
        ) return stop("ping, duration, or cost cap reached")

        // Reuse the recorded key identity, never the first enabled key: a
        // different key may sit in a different cache scope than the main
        // turn warmed, and pinging on it would bill a cold call. A missing
        // record (scheduled by an older build) stops instead of guessing.
        val (apiKey, keySlot) = keepaliveKeyForReuse(
            container.providers.apiKeys(current.id),
            prefs.getString("keyId", null),
            starterApiKey,
            prefs.getString("keyHash", null),
        ) ?: return stop("recorded provider key unavailable or changed")
        // Exact model + api + baseUrl registry entry, maxed with the
        // captured strip in cacheKeepaliveOptions. An entry past its
        // TTL reads as 0 here; the ping still sends the captured strip
        // (no strip retry on this path, it could bill a second call),
        // and the next main turn re-probes the full field set.
        val registryStrip = PromptCachePolicy.downgradeLevel(
            current.model,
            if (current.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat",
            current.baseUrl,
        )
        val options = cacheKeepaliveOptions(capturedOptions, keySlot, registryStrip)

        val lastActivityAt = maxOf(status.lastPingAt, prefs.getLong("lastMainAt", startedAt))
        val idleGapMinutes = ((System.currentTimeMillis() - lastActivityAt).coerceAtLeast(0L) / 60_000L).toInt()
        save(status.copy(state = "pinging", nextPingAt = 0L, detail = "sending one exact-prefix ping"))
        // Record under the keepalive kind only: it diffs against the main
        // prefix without overwriting the main session snapshot, its
        // persisted copy, or the main last firstDiff.
        val pending = CachePrefixLogger.prepare(
            sessionId, systemPrompt, tools, messages,
            identity = current.type.name + "|" + current.baseUrl + "|" + current.model,
            kind = "keepalive",
            hashes = PromptCachePolicy.diagnosticHashes(current, options, systemPrompt),
        )
        val firstDiff = pending.label
        var usage: StreamEvent.Usage? = null
        var failure: String? = null
        try {
            // Direct wire provider only: no fallback model, no key rotation,
            // and no cache-field strip retry that could bill a second call.
            CachePrefixLogger.commit(pending)
            ProviderFactory.create(current.type).streamChat(
                current,
                apiKey,
                systemPrompt,
                messages,
                tools,
                options,
            ).collect { event ->
                when (event) {
                    is StreamEvent.Usage -> usage = event
                    is StreamEvent.Failure -> failure = event.message
                    else -> Unit.also { } // Text and tool calls are discarded, never executed or saved.
                }
            }
        } catch (e: Exception) {
            failure = e.message ?: e.javaClass.simpleName
        }
        val observed = usage
        if (failure != null || observed == null) {
            return stop("ping failed, not retried: ${failure ?: "no usage returned"}")
        }

        val prices = ModelsDev.metaCachePrices(current.model, observed.inputTokens.toLong())
        val cost = if (prices == null) 0.0 else {
            val fresh = (observed.inputTokens - observed.cachedInputTokens).coerceAtLeast(0)
            fresh * prices.input / 1_000_000.0 +
                observed.cachedInputTokens * (prices.read ?: prices.input) / 1_000_000.0 +
                observed.outputTokens * (prices.output ?: 0.0) / 1_000_000.0
        }
        val turnId = "keepalive:${UUID.randomUUID()}"
        val diagnostics = cacheDiagnosticsFor(current, options, observed.inputTokens, firstDiff)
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
        )
        val hit = if (observed.inputTokens > 0) {
            observed.cachedInputTokens * 100.0 / observed.inputTokens
        } else 0.0
        val updated = status.copy(
            state = "scheduled",
            pingsSent = status.pingsSent + 1,
            lastPingAt = System.currentTimeMillis(),
            lastInputTokens = observed.inputTokens,
            lastCachedTokens = observed.cachedInputTokens,
            lastCostUsd = cost,
            totalCostUsd = status.totalCostUsd + cost,
            detail = "ping ${status.pingsSent + 1} after ${idleGapMinutes}m idle, ${"%.1f".format(hit)}% cached",
        )
        save(updated)
        runCatching {
            android.util.Log.i(
                "HarnessCache",
                "keepalive model=${current.model} api=${diagnostics.protocol} class=keepalive " +
                    "ping=${updated.pingsSent} idleGapMin=$idleGapMinutes intervalMin=${settings.cacheKeepaliveIntervalMinutes} " +
                    "input=${observed.inputTokens} cached=${observed.cachedInputTokens} " +
                    "ratio=${"%.1f".format(hit)}% costUsd=${"%.6f".format(cost)} totalCostUsd=${"%.6f".format(updated.totalCostUsd)} " +
                    "hardCapUsd=${"%.6f".format(CacheKeepalivePolicy.hardCapUsd(economics))} keySlot=$keySlot",
            )
        }
        if (hit < 50.0) {
            // The ping itself repopulated the prefix. Stop this idle period
            // rather than paying repeatedly after proven eviction.
            save(updated.copy(state = "stopped", nextPingAt = 0L, detail = "cache had evicted, ping repopulated it"))
            return
        }
        if (!CacheKeepalivePolicy.shouldContinue(
                updated.pingsSent,
                settings.cacheKeepaliveMaxPings,
                startedAt,
                System.currentTimeMillis(),
                updated.totalCostUsd,
                economics.cachedPingCostUsd,
                CacheKeepalivePolicy.maxTotalCostUsd(economics),
                worstCaseNextPingCostUsd = economics.coldPingCostUsd,
                hardCapUsd = CacheKeepalivePolicy.hardCapUsd(economics),
            )
        ) {
            save(updated.copy(state = "stopped", nextPingAt = 0L, detail = "ping, duration, or cost cap reached"))
            return
        }
        enqueue(generation, CacheKeepalivePolicy.intervalMinutes(settings.cacheKeepaliveIntervalMinutes))
    }

    private fun stop(reason: String) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        save(mutableStatus.value.copy(state = "stopped", nextPingAt = 0L, detail = reason))
    }

    companion object {
        const val WORK_NAME = "meta-cache-keepalive"
    }
}

class CacheKeepaliveWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val generation = inputData.getString("generation") ?: return Result.success()
        val app = applicationContext as? HarnessApp ?: return Result.success()
        // One attempt only. WorkManager retry is never requested because a
        // failed network call may already have billed.
        runCatching { app.container.cacheKeepalive.ping(generation) }
        return Result.success()
    }
}
