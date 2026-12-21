package com.androidharness.app.llm

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Cache routing hints are endpoint-specific, not an OpenAI-compatible
 * capability. Meta never receives the session id: it gets a prefix-class
 * prompt_cache_key plus a per-install safety_identifier. Only the exact
 * OpenAI and OpenRouter HTTPS hosts receive the session-derived key, and
 * only the exact opencode.ai HTTPS host receives the session header
 * (see HarnessProvider.isOpenCode).
 */
internal object PromptCachePolicy {
    /**
     * Exact parsed HTTPS host: scheme https, host equal to [host], and no
     * userinfo. A lookalike suffix, a host name in the path or userinfo,
     * or plain http never qualifies. Port is not
     * pinned here because TLS still authenticates the named host; the Meta
     * origin check in [MetaCacheOrigin] is stricter and pins port and path.
     */
    fun isExactHttpsHost(baseUrl: String, host: String): Boolean {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == "https" && url.host == host &&
            url.username.isEmpty() && url.password.isEmpty()
    }

    fun isOpenAi(baseUrl: String): Boolean = isExactHttpsHost(baseUrl, "api.openai.com")
    fun isOpenRouter(baseUrl: String): Boolean = isExactHttpsHost(baseUrl, "openrouter.ai")
    // OpenAI documents prompt_cache_key; OpenRouter accepts it for sticky routing:
    // https://developers.openai.com/api/docs/guides/prompt-caching
    // https://openrouter.ai/docs/guides/best-practices/prompt-caching
    // Meta Model API accepts prompt_cache_key on both /v1/responses and
    // /v1/chat/completions for sticky routing to a backend holding the prefix:
    // https://dev.meta.ai/docs/prompt-caching
    // Other gateways may cache prompts automatically but reject these request fields (#42).
    fun supportsKey(baseUrl: String): Boolean =
        isOpenAi(baseUrl) || isOpenRouter(baseUrl) || isMeta(baseUrl)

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
    // a hash of the full frozen system prompt. Tool names are excluded so
    // deferred loading or tool filtering cannot re-route the key. No session id,
    // timestamp, memory text, or user text ever enters the key. This is a
    // design inference from Meta's guidance, not a documented recipe.
    fun metaKey(model: String, api: String, cacheClass: String, prefixHash: String): String {
        // The readable fragment alone collides: sanitization maps distinct
        // punctuation to "-" and truncation drops the tail, so models that
        // differ only there would share a routing class whenever the prefix
        // hash also matches. A short hash of the full, unsanitized model id
        // separates them. Fragment 16 + hash 8 + class 10 keeps the worst
        // case (api "responses") at 63 chars, inside the 64 bound without
        // truncating the prefix hash.
        val frag = model.replace(Regex("[^A-Za-z0-9._-]"), "-").take(16)
        val modelHash = sha256Hex(model).take(8)
        val cls = cacheClass.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").take(10).ifBlank { "main" }
        return "ah2:$frag-$modelHash:$api:$cls:${prefixHash.take(12)}".take(64)
    }

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Routing hash of the full frozen system prompt only. Tool names are
     * excluded: deferred loading, loop-guard and vision filtering change the
     * tool list mid-turn and must not re-route the Meta key. The diagnostic
     * snapshot hash in CacheDiagnostics still hashes tools in wire order.
     */
    fun prefixHash(systemPrompt: String): String = CacheDiagnostics.prefixHash(systemPrompt)

    /**
     * Stable per-install safety identifier, separate from the cache key.
     * AppContainer generates a random secret once, persists it in the
     * Keystore-encrypted prefs (KeyStoreManager.safetyInstallSecret), and
     * installs it here before any provider runs. Only the hash is ever
     * sent: 32 hex chars, inside Meta's 64-char bound, derived from no
     * device id, email, account, or API key, and stable across sessions,
     * turns, and restarts of the same install. A reinstall or a keystore
     * reset mints a new secret and therefore a new identifier, which is
     * the correct semantics for an install id.
     *
     * The fixed fallback covers only the window before install (unit
     * tests constructing providers directly, or a keystore failure at
     * startup); production requests go through AppContainer first.
     */
    @Volatile private var installedSafetyIdentifier: String? = null

    val safetyIdentifier: String
        get() = installedSafetyIdentifier ?: FALLBACK_SAFETY_IDENTIFIER

    /** Hash of [secret]; the raw secret itself is never sent or logged. */
    fun safetyIdentifierFor(secret: String): String =
        sha256Hex("androidharness2-safety-v1\u0000$secret").take(32)

    fun installSafetySecret(secret: String?) {
        if (secret.isNullOrBlank()) return
        installedSafetyIdentifier = safetyIdentifierFor(secret)
    }

    /** Test-only: restore the pre-install fallback between cases. */
    internal fun clearSafetySecretForTest() {
        installedSafetyIdentifier = null
    }

    /** A fresh 256-bit install secret, hex. Persisted encrypted, never sent. */
    fun newSafetyInstallSecret(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun isValidSafetyInstallSecret(secret: String?): Boolean =
        secret != null && secret.length == 64 && secret.all { it in '0'..'9' || it in 'a'..'f' }

    // Per-process ephemeral fallback, never a constant shared by every
    // install: if the keystore install path failed, requests still carry
    // an identifier unique to this process instead of one global value.
    private val FALLBACK_SAFETY_IDENTIFIER: String by lazy {
        safetyIdentifierFor(newSafetyInstallSecret())
    }

    /**
     * Small one-off auxiliary classes do not request 24h retention, and
     * neither does any request when the user turned retention off for
     * sensitive chats. The cache key is unaffected either way.
     */
    fun wantsRetention(cacheClass: String, enabled: Boolean = true): Boolean =
        enabled && cacheClass.trim().lowercase() !in setOf("title", "improve", "aside", "automation") // subagent keeps 24h: parallel bursts reuse the shared head

    /** Classes that are normally one-off calls with no warm prefix to preserve. */
    val ONE_OFF_CLASSES = setOf("title", "improve", "aside", "automation", "vision")

    /** Wire routing class: warm aside/goal-judge pin this to the captured main class. */
    fun routingClass(options: RequestOptions): String =
        (options.cacheRoutingClass ?: options.cacheClass).trim().lowercase().ifBlank { "main" }

    /**
     * Retention keys on the routing class, not the request class. A warm
     * aside or goal check records cacheClass "aside" for diagnostics but
     * replays the main prefix under routing class "main"; keying on
     * "aside" dropped the 24h retention the main turn requested for the
     * exact prefix being read. A cold aside routes as "aside" and still
     * gets no retention.
     */
    fun wantsRetention(options: RequestOptions): Boolean =
        wantsRetention(routingClass(options), options.metaCacheRetention24h)

    /**
     * True only for a cold one-off call. A warm aside (cacheClass aside,
     * routing main) is not one-off: its breakpoints and retention are
     * what read the prefix the main turn warmed.
     */
    fun isColdOneOff(options: RequestOptions): Boolean =
        routingClass(options) in ONE_OFF_CLASSES &&
            options.cacheClass.trim().lowercase() == routingClass(options)

    /**
     * Stable session identity for sticky routing when the caller supplied
     * no session id. Derived from the frozen system hash, model, and
     * routing class, so repeated calls with the same prefix land on the
     * same backend instead of minting a fresh UUID per request, which
     * guaranteed a cold route every time. No session, user, or message
     * text enters the value; the per-install safety hash scopes it to
     * this install so unrelated installs do not share one sticky slot.
     */
    fun derivedSessionIdentity(systemPrompt: String, model: String, routingClass: String): String {
        val cls = routingClass.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").take(16).ifBlank { "main" }
        val digest = sha256Hex(
            "ah2-session-v1\u0000$safetyIdentifier\u0000$model\u0000$cls\u0000${prefixHash(systemPrompt)}",
        ).take(32)
        return "ah2:$cls:$digest"
    }

    /**
     * The session identity actually sent for sticky routing
     * (prompt_cache_key, OpenRouter session_id, OpenCode session header).
     *
     * A supplied session id is used as-is for main-class traffic, and a
     * warm aside or goal check (routing pinned to main) keeps it exactly,
     * so it routes to the backend holding the main prefix. A cold
     * one-off that borrowed the chat session id (cold aside, cold goal
     * check) gets a distinct routing-class suffix instead of colliding
     * with the main routing slot while sending a different prefix. With
     * no session id, the stable derived identity above is used. The
     * result is bounded to 64 chars, the tightest documented limit.
     */
    fun effectiveSessionKey(options: RequestOptions, systemPrompt: String, model: String): String {
        val routing = routingClass(options)
        val supplied = options.cacheKey?.takeIf { it.isNotBlank() }
            ?: return derivedSessionIdentity(systemPrompt, model, routing)
        return if (isColdOneOff(options)) {
            val suffix = ":$routing"
            supplied.take(64 - suffix.length) + suffix
        } else {
            supplied.take(64)
        }
    }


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

    // In-memory downgrade registry: if Meta ever 400s on a request carrying
    // cache fields, strip them progressively instead of failing every turn.
    // Level 1 drops retention, level 2 also drops the key and the safety
    // identifier, level 3 also drops the reasoning summary. Entries expire after
    // [DOWNGRADE_TTL_MS] so one transient or misattributed 400 cannot
    // strip sticky routing for the whole process lifetime; expiry
    // re-probes once and re-records if the field is still rejected.
    // Not persisted across process death; providers have no storage here.
    const val DOWNGRADE_TTL_MS: Long = 6 * 60 * 60 * 1000L
    private val downgrades = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    fun downgradeLevel(model: String, api: String): Int =
        downgradeLevel(model, api, System.currentTimeMillis())
    internal fun downgradeLevel(model: String, api: String, nowMs: Long): Int {
        val (level, atMs) = downgrades["$api:$model"] ?: return 0
        if (nowMs - atMs >= DOWNGRADE_TTL_MS) {
            downgrades.remove("$api:$model")
            return 0
        }
        return level
    }
    fun recordDowngrade(model: String, api: String, level: Int) {
        recordDowngrade(model, api, level, System.currentTimeMillis())
    }
    internal fun recordDowngrade(model: String, api: String, level: Int, nowMs: Long) {
        downgrades.merge("$api:$model", level to nowMs) { a, b ->
            maxOf(a.first, b.first) to maxOf(a.second, b.second)
        }
        runCatching {
            android.util.Log.w("HarnessCache", "meta cache downgrade model=$model api=$api level=$level")
        }
    }

    // Meta deprecates the legacy "user" routing field in favor of
    // prompt_cache_key, so it is only sent to OpenAI/OpenRouter.
    fun supportsLegacyUserField(baseUrl: String): Boolean =
        isOpenAi(baseUrl) || isOpenRouter(baseUrl)

    /** Field names absent at each strip level, for diagnostics and errors. */
    fun strippedFields(level: Int): List<String> = when {
        level >= 3 -> listOf("prompt_cache_retention", "prompt_cache_key",
            "safety_identifier", "reasoning summary")
        level == 2 -> listOf("prompt_cache_retention", "prompt_cache_key", "safety_identifier")
        level == 1 -> listOf("prompt_cache_retention")
        else -> emptyList()
    }
}

/**
 * Progressive pre-output 400 fallback for Meta cache fields, exact Meta
 * origin only (Chat Completions and Responses; never the Messages wire).
 *
 * Meta also returns a generic HTTP 400 invalid_request_error that names no
 * field ("The request contains invalid parameters"), so a named-field check
 * alone leaves the turn paused. On any pre-output 400 the optional fields
 * are stripped one level at a time, each level tried once: level 1 drops
 * prompt_cache_retention, level 2 also drops prompt_cache_key and
 * safety_identifier, level 3 also drops the reasoning summary. A 400 that
 * names a field jumps straight to the level that removes it. The loop is
 * bounded by the three levels and never retries after any response output
 * (text, thinking, tool calls, usage, or done), so a retry cannot duplicate
 * visible output or tool execution.
 *
 * A downgrade is remembered in [PromptCachePolicy] with its TTL when the
 * error named the field, or when a stripped retry then succeeds, which is
 * the evidence the field caused the rejection. A generic 400 that survives
 * every strip is not remembered: its cause is elsewhere (history, images,
 * limits) and stripping cache routing for hours would not fix it. The
 * surfaced error names the fields that were stripped and tried.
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
        if (!PromptCachePolicy.supportsMetaCacheFields(config.type, config.baseUrl)) {
            delegate.streamChat(config, apiKey, systemPrompt, messages, tools, options)
                .collect { emit(it) }
            return@flow
        }
        val api = if (config.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat"
        val initialStrip = maxOf(options.cacheStrip, PromptCachePolicy.downgradeLevel(config.model, api))
            .coerceIn(0, 3)
        var strip = initialStrip
        var namedFieldEvidence = false
        while (true) {
            var output = false
            var failure: StreamEvent.Failure? = null
            try {
                delegate.streamChat(config, apiKey, systemPrompt, messages, tools,
                    options.copy(cacheStrip = strip)).collect { event ->
                    // A failure can arrive wrapped in a Batch; unwrap it so
                    // the strip decision sees it instead of treating the
                    // attempt as a success.
                    fun flatten(value: StreamEvent): List<StreamEvent> =
                        if (value is StreamEvent.Batch) value.events.flatMap(::flatten) else listOf(value)
                    val flat = flatten(event)
                    val wrappedFailure = flat.filterIsInstance<StreamEvent.Failure>().firstOrNull()
                    if (wrappedFailure != null) {
                        failure = wrappedFailure
                        flat.filterNot { it is StreamEvent.Failure }.forEach { other ->
                            if (other.hasResponseOutput()) output = true
                            emit(other)
                        }
                    } else {
                        if (event.hasResponseOutput()) output = true
                        emit(event)
                    }
                }
            } catch (e: ApiException) {
                failure = StreamEvent.Failure(e.message.orEmpty(), e.code, e.errorCode,
                    retryAfterSeconds = e.retryAfterSeconds)
            }
            val rejected = failure
            if (rejected == null) {
                // A stripped retry that succeeds proves the strip was needed;
                // remember it so later turns skip the failing level. A strip
                // inherited from the registry is not refreshed here, so its
                // TTL still expires and re-probes the full field set.
                if (strip > initialStrip) PromptCachePolicy.recordDowngrade(config.model, api, strip)
                return@flow
            }
            val message = rejected.message.lowercase()
            val namedLevel = when {
                "prompt_cache_key" in message || "safety_identifier" in message -> 2
                "reasoning" in message && "summary" in message -> 3
                "prompt_cache_retention" in message -> 1
                else -> 0
            }
            if (namedLevel > 0) namedFieldEvidence = true
            val nextStrip = when {
                output || rejected.code != 400 -> null
                namedLevel > strip -> namedLevel
                strip < 3 -> strip + 1
                else -> null
            }
            if (nextStrip == null) {
                if (namedFieldEvidence && strip > initialStrip) {
                    PromptCachePolicy.recordDowngrade(config.model, api, strip)
                }
                val stripped = PromptCachePolicy.strippedFields(strip)
                emit(if (rejected.code == 400 && stripped.isNotEmpty()) rejected.copy(
                    message = rejected.message.trimEnd() +
                        (if (strip > initialStrip) " Retried without " else " Tried without ") +
                        stripped.joinToString(", ") +
                        "; the request still failed with HTTP 400.",
                ) else rejected)
                return@flow
            }
            strip = nextStrip
            if (namedFieldEvidence) PromptCachePolicy.recordDowngrade(config.model, api, strip)
        }
    }
}
