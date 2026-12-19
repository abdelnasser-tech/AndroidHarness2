package com.androidharness.app.llm

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Optional session routing hints are endpoint-specific, not an OpenAI-compatible capability. */
internal object PromptCachePolicy {
    // OpenAI documents prompt_cache_key; OpenRouter accepts it for sticky routing:
    // https://developers.openai.com/api/docs/guides/prompt-caching
    // https://openrouter.ai/docs/guides/best-practices/prompt-caching
    // Meta Model API accepts prompt_cache_key on both /v1/responses and
    // /v1/chat/completions for sticky routing to a backend holding the prefix:
    // https://dev.meta.ai/docs/prompt-caching
    // Other gateways may cache prompts automatically but reject these request fields (#42).
    fun supportsKey(baseUrl: String): Boolean =
        baseUrl.toHttpUrlOrNull()?.host in setOf("api.openai.com", "openrouter.ai") || isMeta(baseUrl)

    /**
     * Exact Meta origin only: https, host api.meta.ai, default port, and the
     * /v1 base path. A lookalike host, plain http, a custom port, or a
     * different path must never receive Meta cache fields.
     */
    fun isMeta(baseUrl: String): Boolean = MetaCacheOrigin.isMeta(baseUrl)

    /** Exact Meta origin on the Anthropic Messages wire (root or /v1 base). */
    fun isMetaMessages(baseUrl: String): Boolean = MetaCacheOrigin.isMetaMessages(baseUrl)

    /**
     * prompt_cache_key / prompt_cache_retention exist only on Meta Chat
     * Completions and Responses. The Messages wire must never receive them
     * (unknown top-level fields return HTTP 400), and the strip-and-retry
     * fallback must never wrap it: AnthropicProvider ignores cacheStrip,
     * so a retry would resend the identical body and risk duplicate billing.
     */
    fun supportsMetaCacheFields(type: ProviderType, baseUrl: String): Boolean =
        (type == ProviderType.OPENAI_COMPAT || type == ProviderType.OPENAI_RESPONSES) &&
            isMeta(baseUrl)

    // Meta documents prompt_cache_retention ("24h") on both /v1/responses
    // and /v1/chat/completions (protocol page and schema enum). It is a
    // server-side retention hint, not a guarantee.
    fun supportsRetention(baseUrl: String): Boolean = isMeta(baseUrl)

    // Meta asks for a key identifying the shared prefix/app/use case, not a
    // per-user or per-request value. One constant key for all traffic would
    // also mix unlike prefixes (main chat, compaction, live, title) onto one
    // routing class, so the key is scoped to model + wire + function class +
    // a hash of the stable prefix head and tool names. No session id,
    // timestamp, memory text, or user text ever enters the key. This is a
    // design inference from Meta's guidance, not a documented recipe.
    fun metaKey(model: String, api: String, cacheClass: String, prefixHash: String): String {
        val frag = model.replace(Regex("[^A-Za-z0-9._-]"), "-").take(24)
        val cls = cacheClass.replace(Regex("[^a-z0-9_-]"), "-").take(16).ifBlank { "main" }
        return "ah2:$frag:$api:$cls:${prefixHash.take(12)}".take(64)
    }

    /** Hash of the stable prefix head plus sorted tool names, hex, 12 chars used. */
    fun prefixHash(systemPrompt: String, toolNames: List<String>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(systemPrompt.take(16_384).toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(toolNames.sorted().joinToString(",").toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Stable safety identifier, separate from the cache key. This is a
     * single-user build with no install-id plumbing into providers, so the
     * value is a fixed hash identifying this app install class, never a
     * session, user, or key-derived value.
     */
    val safetyIdentifier: String by lazy {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("androidharness2-safety-v1".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * Small one-off auxiliary classes do not request 24h retention, and
     * neither does any request when the user turned retention off for
     * sensitive chats. The cache key is unaffected either way.
     */
    fun wantsRetention(cacheClass: String, enabled: Boolean = true): Boolean =
        enabled && cacheClass !in setOf("title", "improve", "aside", "automation") // subagent keeps 24h: parallel bursts reuse the shared head


    /**
     * Burst correlation for hot-key evidence. Counts requests per Meta
     * cache key in a rolling 60s window so usage logs can show whether
     * parallel subagent bursts correlate with hit-rate collapse. Meta
     * publishes no per-key overflow limit, so this only measures; no
     * deterministic sharding until logs prove overflow.
     */
    private val burstWindows = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<Long>>()
    fun recordBurst(key: String, nowMs: Long = System.currentTimeMillis()): Int {
        val deque = burstWindows.computeIfAbsent(key) { ArrayDeque() }
        synchronized(deque) {
            // Expire the rolling window and drop far-future stamps left by a
            // clock rollback, which would otherwise block expiry forever.
            while (deque.isNotEmpty() && (nowMs - deque.first() > 60_000 || deque.first() - nowMs > 60_000)) deque.removeFirst()
            deque.addLast(nowMs)
            return deque.size
        }
    }

    // In-memory downgrade registry: if Meta ever 400s naming a cache field,
    // strip it for the rest of the process instead of failing every turn.
    // Level 1 drops retention, level 2 also drops the key. Not persisted
    // across process death; providers have no storage access here.
    private val downgrades = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun downgradeLevel(model: String, api: String): Int = downgrades["$api:$model"] ?: 0
    fun recordDowngrade(model: String, api: String, level: Int) {
        downgrades.merge("$api:$model", level) { a, b -> maxOf(a, b) }
        runCatching {
            android.util.Log.w("HarnessCache", "meta cache downgrade model=$model api=$api level=$level")
        }
    }

    // Meta deprecates the legacy "user" routing field in favor of
    // prompt_cache_key, so it is only sent to OpenAI/OpenRouter.
    fun supportsLegacyUserField(baseUrl: String): Boolean = when (baseUrl.toHttpUrlOrNull()?.host) {
        "api.openai.com", "openrouter.ai" -> true
        else -> false
    }
}

/**
 * One-time 400 fallback for Meta cache fields. If Meta rejects a request
 * naming prompt_cache_retention (then prompt_cache_key), strip that field
 * and retry once, before any output. The downgrade is remembered in
 * [PromptCachePolicy] for the rest of the process.
 */
internal class MetaCacheFallbackProvider(private val delegate: LlmProvider) : LlmProvider {
    override fun streamChat(
        config: com.androidharness.app.llm.ProviderConfig,
        apiKey: String,
        systemPrompt: String,
        messages: List<com.androidharness.app.core.ChatMessage>,
        tools: List<ToolSchema>,
        options: RequestOptions,
    ): kotlinx.coroutines.flow.Flow<StreamEvent> = kotlinx.coroutines.flow.flow {
        val api = if (config.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat"
        var strip = maxOf(options.cacheStrip, PromptCachePolicy.downgradeLevel(config.model, api))
        while (true) {
            var output = false
            var failure: StreamEvent.Failure? = null
            try {
                delegate.streamChat(config, apiKey, systemPrompt, messages, tools,
                    options.copy(cacheStrip = strip)).collect { event ->
                    if (event is StreamEvent.Failure) failure = event
                    else {
                        if (event !is StreamEvent.ThinkingConfigured && event !is StreamEvent.Usage) output = true
                        emit(event)
                    }
                }
            } catch (e: ApiException) {
                failure = StreamEvent.Failure(e.message.orEmpty(), e.code, e.errorCode)
            }
            val rejected = failure ?: return@flow
            val message = rejected.message.lowercase()
            val nextStrip = when {
                output || rejected.code != 400 -> null
                strip < 1 && "prompt_cache_retention" in message -> 1
                strip < 2 && "prompt_cache_key" in message -> 2
                else -> null
            }
            if (nextStrip == null) {
                emit(rejected)
                return@flow
            }
            strip = nextStrip
            PromptCachePolicy.recordDowngrade(config.model, api, strip)
        }
    }
}
