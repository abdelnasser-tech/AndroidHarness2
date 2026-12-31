package com.androidharness.app.llm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.doubleOrNull

/**
 * The models.dev community catalog (https://models.dev, the same feed
 * OpenCode consumes, refreshed daily by its maintainers). Unlike every
 * provider API, which reports only *whether* reasoning exists, this
 * catalog enumerates each model's actual thinking vocabulary: effort values
 * ("low"/"high"/"xhigh"/"max"…), budget-token ranges, or a plain on/off
 * toggle. We fetch it daily, cache it on disk, and let it override the
 * shipped [com.androidharness.app.agent.ThinkingSpecs] family table; when the
 * cache is absent or the model is unknown, the shipped table wins, so the app
 * degrades to today's behavior offline.
 */
object ModelsDev {

    private const val API_URL = "https://models.dev/api.json"
    private const val CACHE_FILE = "models-dev.json"
    /** Refresh daily so model-specific reasoning vocabularies do not linger for a week. */
    private const val STALE_MS = 24L * 60 * 60 * 1000

    /**
     * List price in USD per 1,000,000 tokens for a model. Cache rates are
     * nullable: a catalog entry that omits cache_read/cache_write has not
     * published them, and inventing 0.25x/1.0x of input (the old defaults)
     * priced cached tokens at a rate nobody quoted. Null means unknown,
     * matching the explicit-rate [CachePrices] path.
     */
    @Serializable
    data class ModelCost(
        val input: Double, // $/1M prompt tokens
        val output: Double, // $/1M completion tokens
        val cacheRead: Double? = null, // $/1M cache read tokens, null = unpublished
        val cacheWrite: Double? = null, // $/1M cache write tokens, null = unpublished
    )

    /** Explicit catalog rates only, USD per million tokens. */
    data class CachePrices(val input: Double, val read: Double?, val write: Double?, val output: Double? = null)

    /** Per-model thinking capability as the catalog reports it. */
    data class Entry(
        /** Tri-state like ModelEntry.reasoning; false definitively means "cannot think". */
        val reasoning: Boolean?,
        /** Exact effort vocabulary, e.g. ["low","high","max"]; null when not enumerated. */
        val effortValues: List<String>?,
        /** Takes an explicit thinking budget (Anthropic budget_tokens, Gemini thinkingBudget). */
        val budgetTokens: Boolean,
        /** Upper bound for the budget, when the catalog knows one. */
        val budgetMax: Int?,
        /** Thinking can be toggled on/off but has no strength dial. */
        val toggle: Boolean,
        /** Context window tokens ("limit.context"), for display in pickers. */
        val contextTokens: Long? = null,
        /** Live model pricing from the models.dev catalog ($ per 1M tokens). */
        val cost: ModelCost? = null,
        val cachePrices: CachePrices? = null,
        val tools: Boolean? = null,
        val imageInput: Boolean? = null,
        val outputTokens: Int? = null,
        val audioInput: Boolean? = null,
        val fileInput: Boolean? = null,
        val outputModalities: List<String>? = null,
        val budgetMin: Int? = null,
    )

    /** One provider listed on models.dev: display name, endpoint, protocol hint. */
    data class ProviderInfo(
        val id: String,
        val name: String,
        val api: String?,
        val npm: String?,
        val modelCount: Int,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var entries: Map<String, Map<String, Entry>> = emptyMap()
    @Volatile private var providerInfos: List<ProviderInfo> = emptyList()
    @Volatile private var loaded = false

    // Bumped by refresh/replaceForTesting so a slow async cache load
    // can never overwrite a fresher catalog that landed meanwhile.
    @Volatile private var loadGeneration = 0L
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Hot-swap observable: every [loadAsync]/[refresh]/[replaceForTesting] pushes
     * the fresh directory here so Compose screens recompute without reopening.
     */
    private val _providersFlow = MutableStateFlow<List<ProviderInfo>>(emptyList())
    val providersFlow: StateFlow<List<ProviderInfo>> = _providersFlow.asStateFlow()
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /**
     * Subset of [ProviderInfo] the app can actually speak to: known protocol
     * plus not shadowed by a curated brand. Shared so the update toast in the
     * provider manager and the add-provider directory count the same rows.
     */
    fun speakableProviders(all: List<ProviderInfo> = providers()): List<ProviderInfo> {
        val curatedHosts = setOf(
            "openrouter.ai", "api.anthropic.com", "generativelanguage.googleapis.com",
            "api.openai.com", "api.meta.ai", "api.groq.com", "api.deepseek.com", "api.together.xyz",
            "api.mistral.ai", "127.0.0.1",
        )
        val curatedIds = setOf(
            "openrouter", "anthropic", "google", "openai", "groq",
            "deepseek", "togetherai", "mistral",
        )
        return all.filter { info ->
            protocolFor(info.npm) != null &&
                info.id !in curatedIds &&
                // Exact parsed host, never a substring: a curated host name
                // in a path or as a lookalike suffix is a different provider.
                (info.api == null ||
                    runCatching { java.net.URI(info.api.trim()).host?.lowercase() }
                        .getOrNull() !in curatedHosts)
        }
    }

    private fun publish(infos: List<ProviderInfo>) {
        providerInfos = infos
        _providersFlow.value = infos
        _revision.update { it + 1 }
    }

    /** models.dev provider key for an endpoint, or null when unmapped. */
    fun providerKeyFor(baseUrl: String?): String? {
        val endpoint = runCatching { java.net.URI((baseUrl ?: return null).trim()) }.getOrNull() ?: return null
        // Known public endpoints are HTTPS origins. Plain http to the same
        // host name is not that provider and must not borrow its pricing,
        // reasoning defaults, or cache behavior.
        if (endpoint.scheme?.lowercase() != "https") return null
        if (!endpoint.userInfo.isNullOrEmpty()) return null
        val host = endpoint.host?.lowercase() ?: return null
        val path = endpoint.path.orEmpty().trimEnd('/')
        val known = when (host) {
            "openrouter.ai" -> "openrouter"
            "api.kilo.ai", "ai-gateway.kilo.ai" -> "kilo"
            "api.openai.com" -> "openai"
            "api.anthropic.com" -> "anthropic"
            "generativelanguage.googleapis.com" -> "google"
            "api.deepseek.com" -> "deepseek"
            "api.groq.com" -> "groq"
            "api.mistral.ai" -> "mistral"
            "api.moonshot.ai" -> "moonshotai"
            "api.moonshot.cn" -> "moonshotai-cn"
            "api.kimi.com" -> "kimi-code-plan-cn"
            "api.kimi.ai" -> "kimi-code-plan-global"
            "open.bigmodel.cn" -> if (path.contains("/coding/")) "zhipuai-coding-plan" else "zhipuai"
            "api.z.ai" -> if (path.contains("/coding/")) "zai-coding-plan" else "zai"
            "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com" -> "alibaba"
            "api.together.xyz", "api.together.ai" -> "togetherai"
            "api.x.ai" -> "xai"
            "opencode.ai" -> if (path.startsWith("/zen/go") || path.startsWith("/inference/go")) "opencode-go"
                else if (path.startsWith("/zen") || path.startsWith("/inference")) "opencode" else null
            else -> null
        }
        // One host may expose several protocols/products. The most specific endpoint wins.
        return providerInfos.mapNotNull { info ->
            val api = runCatching { java.net.URI(info.api ?: "") }.getOrNull() ?: return@mapNotNull null
            val apiPath = api.path.orEmpty().trimEnd('/')
            if (api.host?.lowercase() == host && api.port == endpoint.port && api.scheme == endpoint.scheme &&
                (path == apiPath || path.startsWith("$apiPath/"))) info.id to apiPath.length else null
        }.maxByOrNull { it.second }?.first ?: known
    }

    /**
     * Stable attribution for one usage row: the configured provider's
     * id plus its models.dev catalog key. Either field may be null
     * (unknown); null is never filled by guessing.
     */
    data class ProviderAttribution(val providerId: String?, val providerKey: String?) {
        val isUnknown: Boolean get() = providerId == null && providerKey == null
    }

    /**
     * Attribution for a legacy row that stored only the provider
     * *display name*. Rows persisted cfg.name, never the endpoint, so
     * feeding the name to [providerKeyFor] (which parses it as a URL)
     * always returned null and aggregate pricing silently borrowed
     * the first charged catalog listing instead of the serving
     * provider's. Resolve only an exact name match among configured
     * providers: one match attributes id and key; several matches
     * attribute the key only when they all agree on it (the serving
     * instance is still ambiguous); a renamed or deleted provider
     * stays unknown.
     */
    fun attributionForDisplayName(name: String, providers: List<ProviderConfig>): ProviderAttribution {
        if (name.isBlank()) return ProviderAttribution(null, null)
        val matches = providers.filter { it.name == name }
        val single = matches.singleOrNull()
        if (single != null) {
            return ProviderAttribution(
                sanitizedProviderId(single.id), catalogKeyFor(single),
            )
        }
        if (matches.isEmpty()) return ProviderAttribution(null, null)
        val keys = matches.map { catalogKeyFor(it) }.distinct()
        return ProviderAttribution(null, keys.singleOrNull())
    }

    /** Catalog key for a legacy display-name row; see [attributionForDisplayName]. */
    fun providerKeyForDisplayName(name: String, providers: List<ProviderConfig>): String? =
        attributionForDisplayName(name, providers).providerKey

    /**
     * Attribution a reader should use for a stored row, across the
     * v33 transition: stored stable fields win as-is (a later rename
     * or deletion of the provider cannot rewrite history); legacy
     * rows with neither field fall back to the display-name rules
     * above. A row with only one stored field keeps it and does not
     * borrow the other from a possibly different same-named provider.
     */
    fun resolveAttribution(
        storedProviderId: String?,
        storedProviderKey: String?,
        providerName: String,
        providers: List<ProviderConfig>,
    ): ProviderAttribution {
        val id = sanitizedProviderId(storedProviderId)
        val key = if (isChatGptPlanId(id)) null else sanitizedProviderKey(storedProviderKey)
        if (id != null || key != null) return ProviderAttribution(id, key)
        return attributionForDisplayName(providerName, providers)
    }

    /**
     * ChatGPT-plan configs point at api.openai.com, so endpoint
     * parsing would attribute subscription usage to the OpenAI API
     * catalog and price it at API rates the user never paid. Plan
     * rows keep their stable id and a null catalog key (unknown
     * price), matching the writers' exactCachePrices suppression.
     * The prefix mirrors ChatGptProtocol.PROVIDER_PREFIX; ModelsDev
     * stays free of a chatgpt-package dependency.
     */
    fun isChatGptPlanId(providerId: String?): Boolean =
        providerId?.startsWith("chatgpt:") == true

    /**
     * Plan-usage row test for pricing readers: stored id (v33) is
     * authoritative; the legacy display-name prefix covers rows
     * written before stable attribution existed.
     */
    fun isPlanUsage(providerId: String?, providerName: String): Boolean =
        isChatGptPlanId(providerId) ||
            (providerId == null && providerName.startsWith("ChatGPT · "))

    private fun catalogKeyFor(config: ProviderConfig): String? =
        if (isChatGptPlanId(config.id)) null else providerKeyFor(config.baseUrl)

    /**
     * Sanitized attribution pair for a new write (recordUsage, backup
     * import): junk becomes unknown, and a plan id never carries an
     * API catalog key.
     */
    fun attributionForWrite(providerId: String?, providerKey: String?): ProviderAttribution {
        val id = sanitizedProviderId(providerId)
        return ProviderAttribution(
            id, if (isChatGptPlanId(id)) null else sanitizedProviderKey(providerKey),
        )
    }

    /**
     * Bounded provider id for persistence: trimmed, non-blank, no
     * control characters, length-capped. Anything else is unknown
     * (null), never truncated into a different identity.
     */
    fun sanitizedProviderId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > 256) return null
        if (value.any { it.isISOControl() }) return null
        return value
    }

    /**
     * Bounded catalog key for persistence: models.dev keys are short
     * slugs. Anything else (a display name, a URL, junk
     * from a hand-edited backup) is unknown, never reinterpreted.
     */
    fun sanitizedProviderKey(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > 128) return null
        if (!value.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }) return null
        return value
    }

    /**
     * The app's protocol for a catalog provider's SDK hint. Only protocols the
     * app actually speaks are returned; the rest (bedrock/azure/vertex-style
     * auth) stay off the add-provider list.
     */
    fun protocolFor(npm: String?): ProviderType? = when (npm) {
        "@ai-sdk/anthropic" -> ProviderType.ANTHROPIC
        "@ai-sdk/google" -> ProviderType.GEMINI
        "@ai-sdk/openai", "@ai-sdk/openai-compatible", "@ai-sdk/deepseek",
        "@ai-sdk/groq", "@ai-sdk/mistral", "@ai-sdk/togetherai", "@ai-sdk/xai",
        "@ai-sdk/cerebras", "@ai-sdk/deepinfra", "@ai-sdk/perplexity",
        "@openrouter/ai-sdk-provider" -> ProviderType.OPENAI_COMPAT
        else -> null
    }

    /** All providers the catalog lists, alphabetical by display name. */
    fun providers(): List<ProviderInfo> = providerInfos

    /** Model entries for a catalog provider section (for offline browsing). */
    fun modelsFor(providerKey: String?): Map<String, Entry> =
        entries[providerKey].orEmpty()

    /**
     * Idempotent load of the cached catalog, off the caller's thread.
     * Cold start used to readText+parse the whole catalog on the main
     * thread inside Application.onCreate. The shipped ThinkingSpecs
     * table covers the gap; [revision]/[providersFlow] publish when
     * the catalog lands so open screens recompute.
     *
     * CacheStateStore is still installed synchronously here, before
     * any provider request can race it: that store is a small TSV
     * (512 entries max), and keeping its install synchronous keeps
     * downgrade and sticky-key routing identical to before.
     */
    fun loadAsync(context: Context) {
        CacheStateStore.install(context)
        val generation = synchronized(this) {
            if (loaded) return
            loaded = true
            loadGeneration
        }
        val file = File(context.filesDir, CACHE_FILE)
        loadScope.launch { loadCached(file, generation) }
    }

    /** Parse and publish the cached catalog file. Runs on IO. */
    internal suspend fun loadCached(file: File, generation: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext false
            val start = SystemClock.elapsedRealtime()
            val parsed = runCatching { parse(file.readText()) }.getOrNull()
                ?: return@withContext false
            synchronized(this@ModelsDev) {
                if (generation != loadGeneration) return@withContext false
                entries = parsed.entries
                publish(parsed.providers)
            }
            Log.i(
                "AH2Startup",
                "models-dev catalog load took " +
                    "${SystemClock.elapsedRealtime() - start}ms (${file.length()} bytes)",
            )
            true
        }

    /**
     * Downloads the catalog when the cache is stale (or [force]), stores it on
     * disk, and hot-swaps the in-memory maps. Returns an error message on
     * failure, the old cache (or the shipped table) keeps serving.
     */
    suspend fun refresh(context: Context, force: Boolean = false): String? =
        withContext(Dispatchers.IO) {
            CacheStateStore.install(context)
            val file = File(context.filesDir, CACHE_FILE)
            if (!force && file.exists() &&
                System.currentTimeMillis() - file.lastModified() < STALE_MS
            ) return@withContext null
            try {
                ProviderNetwork.client(client, null).newCall(Request.Builder().url(API_URL).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext "HTTP ${resp.code}"
                    val body = resp.body?.string() ?: return@withContext "Empty response"
                    val parsed = parse(body)
                    // Disk first, atomically: temp file plus rename, so
                    // process death after publish cannot leave a stale
                    // catalog on disk, and a torn write never replaces
                    // the good cache (4.1-170). No lock held during IO.
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.writeText(body)
                    // Atomic move where the filesystem allows it; the
                    // plain rename/replace fallback keeps the old
                    // behavior on filesystems without atomic move
                    // instead of a torn non-atomic overwrite (4.1-171).
                    val moved = runCatching {
                        java.nio.file.Files.move(
                            tmp.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    }.isSuccess || tmp.renameTo(file)
                    if (!moved) {
                        file.writeText(body)
                        tmp.delete()
                    }
                    // Same lock loadCached() publishes under: the
                    // generation bump, entries swap, and publish are
                    // one atomic step, so a concurrent cached load
                    // can never interleave and republish stale data
                    // over the fresh catalog (4.1-169).
                    synchronized(this@ModelsDev) {
                        loadGeneration++
                        entries = parsed.entries
                        publish(parsed.providers)
                    }
                    null
                }
            } catch (e: Exception) {
                e.message ?: "models.dev refresh failed"
            }
        }

    /** Catalog entry for [modelId] under [providerKey], matching exact ids first. */
    fun entry(providerKey: String?, modelId: String?): Entry? {
        if (providerKey == null || modelId.isNullOrBlank()) return null
        val models = entries[providerKey] ?: return null
        models[modelId]?.let { return it }
        // Catalog ids and user-configured ids differ in vendor prefixing both
        // ways ("anthropic/claude-sonnet-4-5" vs "claude-sonnet-4-5"), fall
        // back to suffix matching, first hit wins.
        val suffix = modelId.substringAfterLast('/')
        models[suffix]?.let { return it }
        return models.entries.firstOrNull { (key, _) ->
            key.substringAfterLast('/') == suffix || key.endsWith("/$modelId")
        }?.value
    }

    /** Finds live cost information for a model across catalog providers. */
    /** Exact provider endpoint and model only. Never borrow another provider's price. */
    fun exactCachePrices(baseUrl: String, model: String): CachePrices? {
        val endpoint = runCatching { java.net.URI(baseUrl) }.getOrNull() ?: return null
        val host = endpoint.host?.lowercase() ?: return null
        val path = endpoint.path.orEmpty().trimEnd('/')
        val matches = providerInfos.mapNotNull { info ->
            val api = runCatching { java.net.URI(info.api ?: "") }.getOrNull() ?: return@mapNotNull null
            val apiPath = api.path.orEmpty().trimEnd('/')
            if (api.host?.lowercase() != host || api.scheme != endpoint.scheme || api.port != endpoint.port ||
                !(path == apiPath || path.startsWith("$apiPath/"))) return@mapNotNull null
            info to apiPath.length
        }
        // A host may serve separately priced endpoints. Do not fall back across them.
        val specificity = matches.maxOfOrNull { it.second } ?: return null
        return matches.filter { it.second == specificity }
            .mapNotNull { entries[it.first.id]?.get(model)?.cachePrices }.distinct().singleOrNull()
    }

    /**
     * Meta Model API list prices, dev.meta.ai pricing checked Dec 19, 2026.
     * Exact model ids only; unknown models get no estimate rather than a
     * guessed one. No cache-write price is listed by Meta, so write stays
     * null (unknown). Ember 1.0 bills the long-context tier in full above
     * 200k input tokens.
     */
    /**
     * Per-request input size above which a long-context tier bills in
     * full (Ember 1.0). Aggregates must split rows at this boundary
     * (see the usage SQL) instead of pricing a blended total.
     */
    const val LONG_CONTEXT_TIER_TOKENS = 200_000L

    fun metaCachePrices(model: String, inputTokens: Long): CachePrices? = when (model.lowercase()) {
        "muse-spark-1.3", "muse-spark-1.2", "muse-spark-1.1" -> CachePrices(1.25, 0.15, null, output = 4.25)
        "muse-ember-1.1" -> CachePrices(0.07, 0.002, null, output = 0.35)
        "muse-ember-1.0" -> if (inputTokens > LONG_CONTEXT_TIER_TOKENS) CachePrices(0.30, 0.012, null, output = 1.50)
            else CachePrices(0.10, 0.004, null, output = 0.50)
        "muse-wonder-1.0" -> CachePrices(4.00, 0.20, null, output = 20.00)
        else -> null
    }

    /**
     * Explicit free-variant ids: OpenRouter/Token Harbor style ":free",
     * Kilo style "/free", and "-free"/"_free" suffixes. A model that merely
     * contains the letters (for example "freedom-model") is not free.
     */
    fun isExplicitFreeModel(modelId: String?): Boolean {
        val id = modelId?.trim()?.lowercase() ?: return false
        return id == "free" || id.endsWith(":free") || id.endsWith("/free") ||
            id.endsWith("-free") || id.endsWith("_free")
    }

    fun findCost(providerKey: String?, modelId: String?): ModelCost? {
        if (modelId.isNullOrBlank()) return null
        if (isExplicitFreeModel(modelId)) {
            // A ":free" variant is a different offer from its paid sibling.
            // Never borrow the paid listing through suffix/substring matching
            // (that priced 29.8M free Token Harbor tokens at $1.55 and 127.8k
            // free GLM tokens at $0.13 on device, Dec 19, 2026). Only an
            // exact entry under the exact provider may override the zero.
            return entry(providerKey, modelId)?.cost ?: ModelCost(0.0, 0.0, 0.0, 0.0)
        }
        // Resellers list the same model id at every price from free promo to
        // list rate, and catalog order is alphabetical, not canonical: kenari
        // lists glm-5-3-flash at $0/$0 ahead of every paid entry, which held
        // a whole session's estimate at $0.00 (on-device QA, 2026-09-06). The
        // first match that actually charges wins; a model free everywhere
        // keeps its $0 via the first zero-cost match.
        var freeMatch: ModelCost? = null
        fun charged(cost: ModelCost?): ModelCost? {
            if (cost == null) return null
            if (cost.input > 0 || cost.output > 0) return cost
            if (freeMatch == null) freeMatch = cost
            return null
        }

        // 1. Direct match under providerKey
        if (providerKey != null) {
            charged(entry(providerKey, modelId)?.cost)?.let { return it }
        }
        // 2. Exact match across all providers
        for ((_, models) in entries) {
            charged(models[modelId]?.cost)?.let { return it }
        }
        // 3. Suffix match (e.g. "claude-3-5-sonnet" vs "anthropic/claude-3-5-sonnet")
        val suffix = modelId.substringAfterLast('/')
        for ((_, models) in entries) {
            charged(models[suffix]?.cost)?.let { return it }
            val hit = models.entries.firstOrNull { (k, v) ->
                (k.substringAfterLast('/') == suffix || k.endsWith("/$modelId")) && v.cost != null
            }?.value?.cost
            charged(hit)?.let { return it }
        }
        // 4. Substring / normalized match
        val norm = modelId.lowercase().replace("-", "").replace(".", "").replace("/", "").replace(":", "")
        for ((_, models) in entries) {
            val hit = models.entries.firstOrNull { (k, v) ->
                val kNorm = k.lowercase().replace("-", "").replace(".", "").replace("/", "").replace(":", "")
                (kNorm.contains(norm) || norm.contains(kNorm)) && v.cost != null
            }?.value?.cost
            charged(hit)?.let { return it }
        }
        return freeMatch
    }

    /** Parse output: per-provider model maps plus the searchable provider directory. */
    internal data class Parsed(
        val entries: Map<String, Map<String, Entry>>,
        val providers: List<ProviderInfo>,
    )

    /** Pure parser (unit-testable without disk or network). */
    internal fun parse(body: String): Parsed {
        val root = json.parseToJsonElement(body).jsonObject
        val entriesMap = LinkedHashMap<String, Map<String, Entry>>()
        val providersList = ArrayList<ProviderInfo>()
        for ((providerId, providerEl) in root) {
            val providerObj = providerEl.jsonObject
            val modelsEl = providerObj["models"] ?: continue
            val models = LinkedHashMap<String, Entry>()
            for ((modelId, modelEl) in modelsEl.jsonObject) {
                val obj = modelEl.jsonObject
                val reasoning = obj["reasoning"]?.jsonPrimitive?.booleanOrNull
                var effort: List<String>? = null
                var budget = false
                var budgetMax: Int? = null
                var budgetMin: Int? = null
                var toggle = false
                obj["reasoning_options"]?.jsonArray?.forEach { optEl ->
                    val opt = optEl.jsonObject
                    when (opt["type"]?.jsonPrimitive?.contentOrNull) {
                        "effort" -> effort = opt["values"]?.jsonArray
                            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        "budget_tokens" -> {
                            budget = true
                            budgetMax = opt["max"]?.jsonPrimitive?.intOrNull
                            budgetMin = opt["min"]?.jsonPrimitive?.intOrNull
                        }
                        "toggle" -> toggle = true
                    }
                }
                val ctx = obj["limit"]?.jsonObject?.get("context")?.jsonPrimitive?.longOrNull
                val costObj = obj["cost"]?.jsonObject
                fun explicitRate(key: String) = costObj?.get(key)?.jsonPrimitive?.doubleOrNull
                    ?.takeIf { it.isFinite() && it >= 0 }
                val cost = if (costObj != null) {
                    val input = costObj["input"]?.jsonPrimitive?.doubleOrNull
                    val output = costObj["output"]?.jsonPrimitive?.doubleOrNull
                    if (input != null && output != null) {
                        // Explicit cache rates only; absent/invalid stays
                        // null (unknown), never a fraction of input.
                        ModelCost(input, output, explicitRate("cache_read"), explicitRate("cache_write"))
                    } else null
                } else null

                val cachePrices = explicitRate("input")?.let {
                    CachePrices(it, explicitRate("cache_read"), explicitRate("cache_write"), explicitRate("output"))
                }
                val tools = (obj["tool_call"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                val modalities = obj["modalities"] as? JsonObject
                val images = ModelCatalog.inputImages(modalities?.get("input"))
                val audio = ModelCatalog.modalityPresent(modalities?.get("input"), "audio")
                val files = ModelCatalog.modalityPresent(modalities?.get("input"), "file")
                val outputModalities = (modalities?.get("output") as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
                    ?.takeIf { it.isNotEmpty() }
                val output = obj["limit"]?.jsonObject?.get("output")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                models[modelId] = Entry(reasoning, effort, budget, budgetMax, toggle, ctx, cost, cachePrices, tools, images, output, audio, files, outputModalities, budgetMin)
            }
            entriesMap[providerId] = models
            providersList += ProviderInfo(
                id = providerId,
                name = providerObj["name"]?.jsonPrimitive?.contentOrNull ?: providerId,
                api = providerObj["api"]?.jsonPrimitive?.contentOrNull,
                npm = providerObj["npm"]?.jsonPrimitive?.contentOrNull,
                modelCount = models.size,
            )
        }
        return Parsed(entriesMap, providersList.sortedBy { it.name.lowercase() })
    }

    /** Test hook: swap the in-memory catalog without touching disk. */
    internal fun replaceForTesting(
        map: Map<String, Map<String, Entry>>,
        providers: List<ProviderInfo> = emptyList(),
    ) {
        synchronized(this) { loadGeneration++ }
        entries = map
        publish(providers)
        loaded = true
    }
}
