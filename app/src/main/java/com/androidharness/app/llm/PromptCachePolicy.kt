package com.androidharness.app.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
     * Whether the Anthropic wire may carry metadata.user_id (the hashed
     * per-install safety identifier). Only the exact Meta Messages origin
     * and the exact Anthropic origin (https, api.anthropic.com, default
     * port, root or /v1 base, no userinfo/query/fragment) document that
     * field as an abuse-detection identity. An arbitrary Anthropic-wire
     * gateway gets no stable per-install identifier it never asked for:
     * it would let every such gateway correlate this install across
     * chats, and strict gateways may reject the unknown field.
     */
    fun sendsSafetyUserId(baseUrl: String): Boolean {
        if (isMetaMessages(baseUrl)) return true
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == "https" &&
            url.host == "api.anthropic.com" &&
            url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null &&
            url.encodedPath.trimEnd('/') in setOf("", "/v1")
    }

    /**
     * prompt_cache_key / prompt_cache_retention exist only on Meta Chat
     * Completions and Responses. The Messages wire must never receive them
     * (unknown top-level fields return HTTP 400), and the strip-and-retry
     * fallback must never wrap it: on that wire cacheStrip only drops
     * metadata.user_id at level 2 (the keepalive ping's bounded 400
     * fallback), it never strips a cache field there.
     */
    fun supportsMetaCacheFields(type: ProviderType, baseUrl: String): Boolean =
        (type == ProviderType.OPENAI_COMPAT || type == ProviderType.OPENAI_RESPONSES) &&
            isMeta(baseUrl)

    // Meta documents prompt_cache_retention ("24h") on both /v1/responses
    // and /v1/chat/completions (protocol page and schema enum). It is a
    // server-side retention hint, not a guarantee.
    fun supportsRetention(baseUrl: String): Boolean = isMeta(baseUrl)

    /**
     * OpenAI extended retention, exact api.openai.com HTTPS host only,
     * Chat Completions and Responses wires only, and only for the models
     * the OpenAI prompt-caching guide lists for extended retention
     * (checked 2026-12-21, developers.openai.com/api/docs/guides/prompt-caching):
     * gpt-5.5, gpt-5.5-pro, gpt-5.4, gpt-5.2, gpt-5.1-codex-max, gpt-5.1,
     * gpt-5.1-codex, gpt-5.1-codex-mini, gpt-5.1-chat-latest, gpt-5,
     * gpt-5-codex, gpt-4.1. A dated snapshot of a listed model counts as
     * that model; unlisted variants (gpt-5-mini, gpt-4.1-mini, gpt-4o)
     * and every other gateway, OpenRouter included, get no field, so a
     * strict gateway never sees an undocumented parameter.
     *
     * GPT-5.6 and later families deprecate prompt_cache_retention in
     * favor of prompt_cache_options.ttl, a minimum lifetime whose only
     * supported value is the 30m default. They never receive the legacy
     * field; see [openAiCacheOptionsTtl].
     */
    private val OPENAI_EXTENDED_RETENTION_MODELS = setOf(
        "gpt-5.5", "gpt-5.5-pro", "gpt-5.4", "gpt-5.2", "gpt-5.1-codex-max",
        "gpt-5.1", "gpt-5.1-codex", "gpt-5.1-codex-mini", "gpt-5.1-chat-latest",
        "gpt-5", "gpt-5-codex", "gpt-4.1",
    )

    private fun bareModel(model: String): String =
        model.trim().lowercase().substringAfterLast('/')

    /** GPT-5.6 family or any later GPT major/minor, by parsed version, never by prefix guess. */
    fun isGpt56OrLater(model: String): Boolean {
        val match = Regex("""^gpt-(\d+)(?:\.(\d+))?(?:-|$)""").find(bareModel(model)) ?: return false
        val major = match.groupValues[1].toInt()
        val minor = match.groupValues[2].toIntOrNull() ?: 0
        return major > 5 || (major == 5 && minor >= 6)
    }

    fun supportsOpenAiRetention(type: ProviderType, baseUrl: String, model: String): Boolean {
        if (type != ProviderType.OPENAI_COMPAT && type != ProviderType.OPENAI_RESPONSES) return false
        if (!isOpenAi(baseUrl) || isGpt56OrLater(model)) return false
        val bare = bareModel(model)
        if (bare in OPENAI_EXTENDED_RETENTION_MODELS) return true
        // Dated snapshot of a listed model, e.g. gpt-5.4-2026-03-05.
        val snapshot = Regex("""^(.+)-(\d{4}-\d{2}-\d{2})$""").find(bare) ?: return false
        return snapshot.groupValues[1] in OPENAI_EXTENDED_RETENTION_MODELS
    }

    /**
     * prompt_cache_options.ttl for GPT-5.6 and later on the exact OpenAI
     * host: "30m", the only supported value and also the default, sent
     * explicitly so the minimum lifetime is pinned rather than inherited.
     * Null for every earlier model and every other endpoint.
     */
    fun openAiCacheOptionsTtl(type: ProviderType, baseUrl: String, model: String): String? =
        if ((type == ProviderType.OPENAI_COMPAT || type == ProviderType.OPENAI_RESPONSES) &&
            isOpenAi(baseUrl) && isGpt56OrLater(model)) "30m" else null

    /** True when this request would carry a strippable OpenAI cache-lifetime field. */
    fun sendsOpenAiCacheLifetime(type: ProviderType, baseUrl: String, model: String, options: RequestOptions): Boolean =
        options.cacheStrip < 1 && wantsRetention(options) &&
            (supportsOpenAiRetention(type, baseUrl, model) ||
                openAiCacheOptionsTtl(type, baseUrl, model) != null)

    // Meta asks for a key identifying the shared prefix/app/use case, not a
    // per-user or per-request value, and warns over-partitioned keys lower
    // the hit rate. The key is scoped to model + wire + function class +
    // a hash of the system HEAD only (see routingHeadHash): hashing the
    // full frozen system made every rebuild -- a skill catalog, memory,
    // or repo-map change in the system tail -- mint a new routing key and
    // scatter the request away from the backend holding the unchanged
    // head, exactly when the shared prefix was longest. Unlike prefixes
    // (main, live, title) still separate by class and head. Tool names are
    // excluded so deferred loading or tool filtering cannot re-route the
    // key. No session id, timestamp, memory text, or user text ever enters
    // the key. This is a design inference from Meta's guidance, not a
    // documented recipe.
    fun metaKey(model: String, api: String, cacheClass: String, routingHash: String): String {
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
        return "ah2:$frag-$modelHash:$api:$cls:${routingHash.take(12)}".take(64)
    }

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Full-system hash, retained for diagnostics/identity only. It must
     * NOT route: any tail change (catalog, memory, repo map) would mint
     * a new key and lose the backend holding the unchanged head.
     */
    fun prefixHash(systemPrompt: String): String = CacheDiagnostics.prefixHash(systemPrompt)

    /** Chars of system head that scope routing; see [routingHeadHash]. */
    const val ROUTING_HEAD_CHARS: Int = 4_096

    /**
     * Routing hash of the system head only: identity and core rules,
     * which are stable across rebuilds, chats in one workspace, and
     * settings toggles. Everything a rebuild actually changes (skill
     * catalog, AGENTS.md, memory, repo map) sits past the head in
     * SystemPrompts, so a tail rebuild keeps the same prompt_cache_key
     * and lands on the backend that can still hit the shared head --
     * prefix matching runs from token 0, so the head is the part worth
     * routing for. A head change (different workspace path, chat vs
     * code identity, live/title system) still re-routes, correctly:
     * that prefix diverges near token 0 and shares almost nothing.
     * Tool names are excluded as before. Hash only; no system text
     * leaves the device in the key.
     */
    fun routingHeadHash(systemPrompt: String): String =
        sha256Hex("ah2-meta-routing-head-v1\u0000" + systemPrompt.take(ROUTING_HEAD_CHARS))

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
        enabled && cacheClass.trim().lowercase() !in setOf("title", "improve", "aside", "automation", "vision", "hook", "probe") // subagent keeps 24h: parallel bursts reuse the shared head

    /** Classes that are normally one-off calls with no warm prefix to preserve. */
    val ONE_OFF_CLASSES = setOf("title", "improve", "aside", "automation", "vision", "hook", "probe")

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
     * no session id. Derived from the system-head routing hash, model, and
     * routing class, so repeated calls with the same prefix land on the
     * same backend instead of minting a fresh UUID per request, which
     * guaranteed a cold route every time. No session, user, or message
     * text enters the value; the per-install safety hash scopes it to
     * this install so unrelated installs do not share one sticky slot.
     */
    fun derivedSessionIdentity(systemPrompt: String, model: String, routingClass: String): String {
        val cls = routingClass.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").take(16).ifBlank { "main" }
        val digest = sha256Hex(
            "ah2-session-v1\u0000$safetyIdentifier\u0000$model\u0000$cls\u0000${routingHeadHash(systemPrompt)}",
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
     * Strip level this request will actually send with: the caller's
     * [RequestOptions.cacheStrip] maxed with the persisted downgrade
     * registry, on every endpoint family that carries strippable cache
     * fields. Meta (Chat Completions and Responses only) strips to 3;
     * the exact OpenAI host strips to 2 and its registry entry counts
     * exactly like Meta's, so a remembered OpenAI rejection is visible
     * in diagnostics instead of only in the fallback wrapper. OpenRouter
     * carries the session key, session id, and legacy user field, so a
     * caller strip at level 2 still removes them, but no registry entry
     * is ever recorded there and level 1 removes nothing it sends, so
     * it normalizes to 0 instead of inventing a strip change.
     * Every other endpoint, and the Meta Messages wire, sends no
     * strippable cache fields, so the effective level is 0 however the
     * caller set cacheStrip: reporting a strip there would invent a
     * routing change on a wire that never carried the fields.
     */
    fun effectiveCacheStrip(config: ProviderConfig, options: RequestOptions,
        allowReprobe: Boolean = false): Int {
        val api = if (config.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat"
        return when {
            supportsMetaCacheFields(config.type, config.baseUrl) -> maxOf(
                options.cacheStrip, downgradeLevelForClass(config.model, api, config.baseUrl, routingClass(options), allowReprobe),
            ).coerceIn(0, 3)
            (config.type == ProviderType.OPENAI_COMPAT ||
                config.type == ProviderType.OPENAI_RESPONSES) && isOpenAi(config.baseUrl) -> maxOf(
                options.cacheStrip, downgradeLevelForClass(config.model, api, config.baseUrl, routingClass(options), allowReprobe),
            ).coerceIn(0, 2)
            (config.type == ProviderType.OPENAI_COMPAT ||
                config.type == ProviderType.OPENAI_RESPONSES) && isOpenRouter(config.baseUrl) ->
                if (options.cacheStrip >= 2) 2 else 0
            else -> 0
        }
    }

    /**
     * Hash-only request identity for cache diagnostics: generation and
     * routing parameters, the effective cache routing key, and the
     * effective strip level, each as a truncated SHA-256. Nothing raw
     * is returned, so the hashes are safe to snapshot, persist, and diff.
     *
     * The key hash is of the key actually sent. Meta gets the
     * prefix-class [metaKey] exactly as the providers build it; the
     * session id in [RequestOptions.cacheKey] never enters it, in raw
     * or hashed form, so changing sessions cannot move a Meta key hash
     * and the hash cannot be matched back to a session. OpenAI and
     * OpenRouter get [effectiveSessionKey] (the supplied session
     * identity, a cold one-off suffix, or the stable derived identity),
     * hashed before it leaves this function. At strip level 2 or above,
     * and on endpoints that send no key at all, the hash is of a fixed
     * absent sentinel, so a key appearing or disappearing diffs as a
     * key change instead of comparing against an unknown.
     *
     * The params hash covers the parameters as resolved for the wire,
     * before strip removal (the strip hash reports that separately):
     * resolved thinking (style, level, effort, budget, toggle field,
     * custom level and mapping), temperature, the resolved output
     * limit, the reasoning summary this wire would request, the routing
     * class, and the retention this endpoint and model would request.
     * Two requested thinking levels that resolve to the same wire dial
     * hash identically; a summary or retention setting the endpoint
     * never sends does not move the hash.
     */
    /** Structured error param normalized; null absent/ambiguous. */
    internal fun namedErrorParam(message: String): String? {
        val values = Regex(
            """["']?param(?:eter)?["']?\s*[:=]\s*["']([a-z0-9_.\[\]]+)["']""")
            .findAll(message.lowercase()).map { it.groupValues[1] }.toSet()
        if (values.size != 1) return null
        var value = values.single().trim()
        value = value.removePrefix("body.").removePrefix("request.")
        value = when {
            value.startsWith("prompt_cache_options.") -> "prompt_cache_options"
            value.startsWith("metadata.") -> "metadata"
            else -> value
        }
        return value
    }

    /** Cache fields actually sent on this wire at current strip. */
    internal fun sentCacheStripFields(
        config: ProviderConfig, options: RequestOptions,
    ): Map<String, Int> {
        val strip = options.cacheStrip
        val fields = mutableMapOf<String, Int>()
        when {
            supportsMetaCacheFields(config.type, config.baseUrl) -> {
                if (strip < 1 && wantsRetention(options)) {
                    fields["prompt_cache_retention"] = 1
                }
                if (strip < 2) {
                    fields["prompt_cache_key"] = 2
                    fields["safety_identifier"] = 2
                }
                if (strip < 3 && config.type == ProviderType.OPENAI_RESPONSES) {
                    fields["reasoning.summary"] = 3
                }
            }
            (config.type == ProviderType.OPENAI_COMPAT ||
                config.type == ProviderType.OPENAI_RESPONSES) &&
                isOpenAi(config.baseUrl) -> {
                if (strip < 1 && sendsOpenAiCacheLifetime(
                        config.type, config.baseUrl, config.model, options)) {
                    fields[if (isGpt56OrLater(config.model)) {
                        "prompt_cache_options"
                    } else "prompt_cache_retention"] = 1
                }
                if (strip < 2) {
                    fields["prompt_cache_key"] = 2
                    fields["user"] = 2
                }
            }
            (config.type == ProviderType.OPENAI_COMPAT ||
                config.type == ProviderType.OPENAI_RESPONSES) &&
                isOpenRouter(config.baseUrl) -> {
                if (strip < 2) {
                    fields["prompt_cache_key"] = 2
                    fields["user"] = 2
                    if (config.type == ProviderType.OPENAI_COMPAT) {
                        fields["session_id"] = 2
                    }
                }
            }
            config.type == ProviderType.ANTHROPIC &&
                sendsSafetyUserId(config.baseUrl) && strip < 2 -> {
                fields["metadata"] = 2
                fields["user_id"] = 2
            }
        }
        return fields
    }

    /** Param-anchored named strip evidence; bare mentions are not evidence. */
    internal fun namedCacheStripLevel(
        message: String, config: ProviderConfig, options: RequestOptions,
    ): Int {
        val sent = sentCacheStripFields(config, options)
        if (sent.isEmpty()) return 0
        namedErrorParam(message)?.let { return sent[it] ?: 0 }
        val lower = message.lowercase()
        return sent.entries.filter { (field, _) ->
            val f = Regex.escape(field)
            Regex("""(unknown|unsupported|unrecognized|invalid|unexpected) """ +
                """(parameter|field|argument)s?[:\s'"`]*$f\b""").containsMatchIn(lower) ||
                Regex("""$f['"`]?\s+(is\s+)?(not supported|unsupported|unknown|""" +
                    """unrecognized|invalid)\b""").containsMatchIn(lower) ||
                Regex("""$f(?:\.[a-z0-9_]+)?\s*:\s*extra inputs are not permitted""")
                    .containsMatchIn(lower)
        }.maxOfOrNull { it.value } ?: 0
    }

    /** True when the effective wire request actually carries a cache-lifetime field. */
    fun retentionSent(config: ProviderConfig, options: RequestOptions,
        allowReprobe: Boolean = false): Boolean =
        effectiveCacheStrip(config, options, allowReprobe) < 1 && wantsRetention(options) &&
            (supportsMetaCacheFields(config.type, config.baseUrl) ||
                sendsOpenAiCacheLifetime(config.type, config.baseUrl, config.model, options.copy(cacheStrip = 0)))

    /**
     * Hash-only provider header identity; header names/values never
     * persist. Covers the built-in headers each wire adds beside the
     * custom set (anthropic-version, OpenRouter referer/title,
     * opencode client/project/user-agent), so an app update changing
     * one diffs instead of reading headers=same. Authorization is the
     * keyIdentity component, and the per-request x-opencode-request
     * UUID is deliberately excluded: it is fresh by design.
     */
    fun headersHash(config: ProviderConfig): String =
        headersHashFull(config).take(16)

    /** Full 64-hex [headersHash]; exact gating compares this. */
    fun headersHashFull(config: ProviderConfig): String {
        val builtIn = buildList {
            if (config.type == ProviderType.ANTHROPIC) add("anthropic-version=2023-06-01")
            if (isOpenRouter(config.baseUrl)) {
                add("http-referer=https://github.com/Sanuu7/AndroidHarness")
                add("x-title=Android Harness")
            }
            if (HarnessProvider.isOpenCode(config.baseUrl)) {
                add("x-opencode-client=harness")
                add("x-opencode-project=default")
                add("user-agent=" + HarnessProvider.USER_AGENT)
            }
        }
        return diagnosticHashFull(
            "headers",
            (builtIn + config.headers.filter { it.enabled }.sortedBy { it.name.lowercase() }
                .map { it.name.lowercase() + "=" + sha256Hex(it.value) })
                .joinToString("\u0000"),
        )
    }

    /**
     * Header order as sent. [headersHash] sorts by name, so a reorder of
     * the same enabled headers read headers=same while the wire bytes
     * changed; this hash keeps list order. Separate field, not a change
     * to headersHash, so the first request after this ships reads
     * headersOrder=unknown against a legacy snapshot instead of a false
     * headers change.
     */
    fun headersOrderHash(config: ProviderConfig): String =
        headersOrderHashFull(config).take(16)

    /** Full 64-hex [headersOrderHash]; exact gating compares this. */
    fun headersOrderHashFull(config: ProviderConfig): String = diagnosticHashFull(
        "headersOrder",
        config.headers.filter { it.enabled }
            .joinToString("\u0000") { it.name.lowercase() },
    )

    /**
     * Hash of the safety identifier actually sent, or of the absent
     * sentinel where this wire sends none. The identifier is wire-visible
     * on Meta (safety_identifier, strip < 2) and on the exact Meta
     * Messages / Anthropic origins (metadata.user_id), but no identity
     * hash covered it: a credential-store migration or keystore reset
     * that reminted the install secret changed the wire while identity
     * read all-same. Hash only; the identifier itself never persists.
     */
    fun safetyHash(config: ProviderConfig, options: RequestOptions,
        allowReprobe: Boolean = false): String =
        safetyHashFull(config, options, allowReprobe).take(16)

    /** Full 64-hex [safetyHash]; exact gating compares this. */
    fun safetyHashFull(config: ProviderConfig, options: RequestOptions,
        allowReprobe: Boolean = false): String {
        val sent = when {
            supportsMetaCacheFields(config.type, config.baseUrl) ->
                effectiveCacheStrip(config, options, allowReprobe) < 2
            config.type == ProviderType.ANTHROPIC ->
                sendsSafetyUserId(config.baseUrl) && options.cacheStrip < 2
            else -> false
        }
        return diagnosticHashFull(
            "safety", if (sent) safetyIdentifier else "ah2-safety-absent-v1",
        )
    }

    /**
     * Hash of metadata.user_id actually sent on the Anthropic wire,
     * or of the absent sentinel where that wire/origin sends none.
     * The value is the same per-install safety identifier
     * [safetyHash] covers on the OpenAI wires; this names the field
     * that carries it here so identity reads metadataUserId=
     * same/changed/notSent instead of leaving the Anthropic-wire
     * identity unnamed. Hash only; the identifier never persists.
     */
    fun metadataUserIdHash(config: ProviderConfig, options: RequestOptions): String =
        metadataUserIdHashFull(config, options).take(16)

    /** Full 64-hex [metadataUserIdHash]; exact gating compares this. */
    fun metadataUserIdHashFull(config: ProviderConfig, options: RequestOptions): String {
        val sent = config.type == ProviderType.ANTHROPIC &&
            sendsSafetyUserId(config.baseUrl) && options.cacheStrip < 2
        return diagnosticHashFull(
            "metadataUserId",
            if (sent) safetyIdentifier else "ah2-metadata-user-id-absent-v1",
        )
    }

    /**
     * Hash of the field-ORDER template of the wire this request will
     * actually serialize on: the canonical top-level order (head list,
     * then alphabetical tail — see [CanonicalRequestOrder]) and the
     * nested wrapper templates in provider construction order, signed
     * by [CanonicalRequestOrder.orderSignature] over
     * [fieldOrderTemplate].
     *
     * This signs ordering only, never request shape. The template is
     * the superset of fields the wire's builder can emit, so a field
     * appearing or disappearing (temperature, a strip level dropping
     * the cache key, retention, a thinking dial, stream_options on a
     * local host, cache_control breakpoints, metadata), a blank
     * system prompt, and the tool set (count, names, schema
     * properties) do not move it: those changes already diff under
     * their own identity components (params, strip, routingKey,
     * safety, metadataUserId, system, tools, model, endpoint, wire),
     * and signing them here too made fieldOrder=changed fire on
     * ordinary adoption/compaction tool-set changes while the
     * serialized field order was byte-identical. It moves only when
     * the ordering template itself moves: a different effective wire
     * (including the GPT-6 Chat-to-Responses reroute, where tool
     * presence really does change the serialized body), a canonical
     * head/tail reorder, a nested wrapper reorder, or the tool-schema
     * deep-sort rule changing.
     *
     * The 24-hex length is the format version: pre-alignment hashes
     * were 16 hex and signed whole shape, so a persisted snapshot
     * from an older build reads fieldOrder=unknown against this
     * format instead of a false changed on the first request after
     * the update (see CachePrefixLogger.identityDetail).
     *
     * A custom CEL reasoning mapping can add fields this template
     * does not model; the params hash covers the mapping text, and
     * merge() sorts patch keys, so a mapping edit still diffs.
     * Opaque provider-state replay items (Responses reasoning,
     * Anthropic native blocks, Gemini native parts, Compat reasoning
     * continuation) keep server key order by design and are not
     * modeled; history identity covers their bytes.
     */
    @Suppress("UNUSED_PARAMETER")
    fun fieldOrderHash(
        config: ProviderConfig,
        options: RequestOptions,
        systemPrompt: String,
        tools: List<ToolSchema> = emptyList(),
    ): String = fieldOrderHashFull(config, options, systemPrompt, tools)
        .take(FIELD_ORDER_HASH_HEX_CHARS)

    /** Full 64-hex [fieldOrderHash]; exact gating compares this. */
    fun fieldOrderHashFull(
        config: ProviderConfig,
        options: RequestOptions,
        systemPrompt: String,
        tools: List<ToolSchema> = emptyList(),
    ): String {
        val wire = effectiveWireType(config, tools.isNotEmpty())
        return diagnosticHashFull(
            "fieldOrder2", wire.name,
            CanonicalRequestOrder.orderSignature(fieldOrderTemplate(wire)),
        )
    }

    /** Hex length of [fieldOrderHash]; distinct from the legacy 16. */
    const val FIELD_ORDER_HASH_HEX_CHARS: Int = 24

    /**
     * Wire the request actually serializes on, which is not always
     * [ProviderConfig.type]: the harness pool routes by model, and
     * GPT-6 with tools on the exact OpenAI host reroutes Chat
     * Completions to Responses inside the provider. Resolved through
     * the same functions the providers use, so the diagnostic cannot
     * drift from the transport again.
     */
    private fun effectiveWireType(config: ProviderConfig, hasTools: Boolean): ProviderType {
        val routed = com.androidharness.app.agent.ThinkingSpecs.routedConfig(config)
        return OpenAiCompatProvider.requestConfig(routed, hasTools).type
    }

    /**
     * Ordering template for one wire: every top-level field its
     * builder can emit, in builder construction order, with nested
     * wrappers carrying every subfield the builder can emit in
     * construction order, then run through the same
     * [CanonicalRequestOrder.apply] the providers apply. Mutually
     * exclusive spellings (max_tokens / max_completion_tokens,
     * prompt_cache_retention / prompt_cache_options, adaptive
     * display / budget_tokens, plain and ChatGPT-namespace tool
     * wrappers) all appear: the template is an ordering superset,
     * and any real body is a subsequence of it at every level.
     * Tool schemas are a deliberately unsorted two-key placeholder
     * so the canonical deep-sort is part of the signature: if schema
     * keys ever stop serializing deep-sorted, this hash moves.
     * Internal for tests that pin the template against real bodies.
     */
    internal fun fieldOrderTemplate(wire: ProviderType): JsonObject {
        val dummy = JsonPrimitive(0)
        fun obj(vararg pairs: Pair<String, JsonElement>) =
            JsonObject(linkedMapOf(*pairs))
        fun arr(vararg items: JsonElement) = JsonArray(items.toList())
        // Unsorted on purpose; CanonicalRequestOrder deep-sorts schema
        // objects, so the signature records alpha before zeta.
        fun schema() = obj("zeta" to dummy, "alpha" to dummy)
        fun cacheControl() = obj("type" to dummy, "ttl" to dummy)
        val fields = linkedMapOf<String, JsonElement>()
        fun put(name: String, value: JsonElement = dummy) {
            fields[name] = value
        }
        when (wire) {
            ProviderType.OPENAI_RESPONSES -> {
                // OpenAiResponsesProvider construction order, plus the
                // ChatGPT variant (no max_output_tokens/user, include
                // always, namespace tool wrapper, namespace last on
                // function_call items) as extra template shapes.
                put("model"); put("stream"); put("store")
                put("max_output_tokens"); put("temperature")
                put("instructions")
                put("prompt_cache_key"); put("prompt_cache_retention")
                put("prompt_cache_options", obj("ttl" to dummy))
                put("safety_identifier"); put("user")
                put("reasoning", obj("effort" to dummy, "summary" to dummy))
                put("include", arr(dummy))
                put("input", arr(
                    obj("role" to dummy, "content" to arr(
                        obj("type" to dummy, "text" to dummy),
                        obj("type" to dummy, "image_url" to dummy),
                    )),
                    obj(
                        "type" to dummy, "call_id" to dummy,
                        "name" to dummy, "arguments" to dummy,
                        "namespace" to dummy,
                    ),
                    obj(
                        "type" to dummy, "call_id" to dummy,
                        "output" to dummy,
                    ),
                ))
                val functionTool = obj(
                    "type" to dummy, "name" to dummy,
                    "description" to dummy,
                    "parameters" to schema(),
                    "strict" to dummy,
                )
                put("tools", arr(
                    functionTool,
                    obj(
                        "type" to dummy, "name" to dummy,
                        "description" to dummy,
                        "tools" to arr(functionTool),
                    ),
                ))
            }
            ProviderType.OPENAI_COMPAT -> {
                // OpenAiCompatProvider construction order: both token
                // spellings, router reasoning object, toggle thinking
                // object plus reasoning_effort, local template kwargs,
                // cache routing fields, stream_options (absent on
                // local hosts), OpenRouter-Claude cache_control on
                // the system part, rolling-breakpoint part, and the
                // anchored tool.
                put("model"); put("stream"); put("temperature")
                put("max_completion_tokens"); put("max_tokens")
                put("reasoning", obj(
                    "effort" to dummy, "enabled" to dummy,
                    "max_tokens" to dummy,
                ))
                put("thinking", obj(
                    "type" to dummy, "clear_thinking" to dummy,
                    "keep" to dummy,
                ))
                put("reasoning_effort")
                put("chat_template_kwargs", obj("enable_thinking" to dummy))
                put("prompt_cache_key"); put("session_id"); put("user")
                put("prompt_cache_retention")
                put("prompt_cache_options", obj("ttl" to dummy))
                put("safety_identifier")
                put("stream_options", obj("include_usage" to dummy))
                put("messages", arr(
                    obj("role" to dummy, "content" to dummy),
                    obj("role" to dummy, "content" to arr(
                        obj(
                            "type" to dummy, "text" to dummy,
                            "cache_control" to cacheControl(),
                        ),
                        obj(
                            "type" to dummy,
                            "image_url" to obj("url" to dummy),
                        ),
                    )),
                    obj(
                        "role" to dummy, "content" to dummy,
                        "reasoning_details" to dummy,
                        "reasoning_content" to dummy,
                        "tool_calls" to arr(obj(
                            "id" to dummy, "type" to dummy,
                            "function" to obj(
                                "name" to dummy, "arguments" to dummy),
                        )),
                    ),
                    obj(
                        "role" to dummy, "tool_call_id" to dummy,
                        "content" to dummy,
                    ),
                ))
                put("tools", arr(obj(
                    "type" to dummy,
                    "function" to obj(
                        "name" to dummy, "description" to dummy,
                        "parameters" to schema(),
                    ),
                    "cache_control" to cacheControl(),
                )))
            }
            ProviderType.ANTHROPIC -> {
                // AnthropicProvider construction order: adaptive
                // thinking (type, display) and budget thinking
                // (type, budget_tokens) as one superset object,
                // output_config, system/tool/message cache_control
                // breakpoints (presence is size/class dependent and
                // must not move this hash), metadata last.
                put("model"); put("max_tokens"); put("stream")
                put("temperature")
                put("thinking", obj(
                    "type" to dummy, "display" to dummy,
                    "budget_tokens" to dummy,
                ))
                put("output_config", obj("effort" to dummy))
                put("system", arr(obj(
                    "type" to dummy, "text" to dummy,
                    "cache_control" to cacheControl(),
                )))
                put("messages", arr(obj(
                    "role" to dummy,
                    "content" to arr(
                        obj(
                            "type" to dummy, "text" to dummy,
                            "cache_control" to cacheControl(),
                        ),
                        obj(
                            "type" to dummy,
                            "source" to obj(
                                "type" to dummy, "media_type" to dummy,
                                "data" to dummy),
                        ),
                        obj(
                            "type" to dummy, "id" to dummy,
                            "name" to dummy, "input" to dummy,
                        ),
                        obj(
                            "type" to dummy, "tool_use_id" to dummy,
                            "content" to dummy, "is_error" to dummy,
                        ),
                    ),
                )))
                put("tools", arr(obj(
                    "name" to dummy, "description" to dummy,
                    "input_schema" to schema(),
                    "cache_control" to cacheControl(),
                )))
                put("metadata", obj("user_id" to dummy))
            }
            ProviderType.GEMINI -> {
                // GeminiProvider construction order. thinkingConfig
                // carries only the subfield its style resolves
                // (thinkingLevel or thinkingBudget) plus
                // includeThoughts; the superset keeps both in
                // construction order.
                put("systemInstruction", obj(
                    "parts" to arr(obj("text" to dummy)),
                ))
                put("contents", arr(obj(
                    "role" to dummy,
                    "parts" to arr(
                        obj("text" to dummy),
                        obj("inlineData" to obj(
                            "mimeType" to dummy, "data" to dummy)),
                        obj("functionCall" to obj(
                            "name" to dummy, "args" to dummy)),
                        obj("functionResponse" to obj(
                            "id" to dummy, "name" to dummy,
                            "response" to obj("output" to dummy))),
                    ),
                )))
                put("tools", arr(obj(
                    "functionDeclarations" to arr(obj(
                        "name" to dummy, "description" to dummy,
                        "parametersJsonSchema" to schema(),
                    )),
                )))
                put("generationConfig", obj(
                    "maxOutputTokens" to dummy,
                    "temperature" to dummy,
                    "thinkingConfig" to obj(
                        "thinkingLevel" to dummy,
                        "thinkingBudget" to dummy,
                        "includeThoughts" to dummy,
                    ),
                ))
            }
        }
        return CanonicalRequestOrder.apply(JsonObject(fields))
    }


    fun diagnosticHashes(
        config: ProviderConfig,
        options: RequestOptions,
        systemPrompt: String,
        tools: List<ToolSchema> = emptyList(),
        allowReprobe: Boolean = false,
    ): CacheDiagnostics.RequestHashes {
        val strip = effectiveCacheStrip(config, options, allowReprobe)
        val meta = supportsMetaCacheFields(config.type, config.baseUrl)
        val openAi = (config.type == ProviderType.OPENAI_COMPAT ||
            config.type == ProviderType.OPENAI_RESPONSES) && isOpenAi(config.baseUrl)
        val sessionKeyEndpoint = (config.type == ProviderType.OPENAI_COMPAT ||
            config.type == ProviderType.OPENAI_RESPONSES) &&
            (isOpenAi(config.baseUrl) || isOpenRouter(config.baseUrl))
        val api = if (config.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat"
        val effectiveKey = when {
            // The opencode session header is the routing identity on
            // that wire; without this a session change there read
            // routingKey=same. Blank falls back to the stable derived
            // identity withSession actually sends.
            HarnessProvider.isOpenCode(config.baseUrl) ->
                options.cacheKey?.takeIf { it.isNotBlank() }
                    ?: derivedSessionIdentity("opencode-session", "", "main")
            strip >= 2 -> null
            meta -> metaKey(
                config.model, api, options.cacheRoutingClass ?: options.cacheClass,
                routingHeadHash(systemPrompt),
            )
            sessionKeyEndpoint -> effectiveSessionKey(options, systemPrompt, config.model)
            else -> null
        }
        val keyHashFull = diagnosticHashFull(
            "key", effectiveKey ?: "ah2-cache-key-absent-v1",
        )
        val stripped = when {
            meta || openAi -> strippedFields(
                strip, meta = meta, gpt56OrLater = isGpt56OrLater(config.model),
            )
            sessionKeyEndpoint && strip >= 2 ->
                listOf("prompt_cache_key", "session_id", "user")
            else -> emptyList()
        }
        val stripHashFull = diagnosticHashFull(
            "strip", strip.toString(), stripped.joinToString(","),
        )
        val thinking = options.resolveThinking(config)
        // Summary this wire would request before any strip: Responses
        // only, never at effort none, Meta detail on Meta and auto
        // elsewhere. A Chat Completions summary setting is inert.
        val summary = if (config.type == ProviderType.OPENAI_RESPONSES &&
            thinking.effort != "none" && (thinking.effort != null || meta)) {
            if (meta) options.metaReasoningSummary.wireValue else "auto"
        } else {
            ""
        }
        // Retention this endpoint and model would request before any
        // strip, keyed on the routing class like the providers.
        val retentionKind = when {
            meta -> "meta24h"
            openAi && supportsOpenAiRetention(config.type, config.baseUrl, config.model) ->
                "openai24h"
            openAi -> openAiCacheOptionsTtl(config.type, config.baseUrl, config.model)
                ?.let { "openaiTtl$it" } ?: "none"
            else -> "none"
        }
        // An endpoint with no retention field reads "none" whether the
        // toggle is on or off; the toggle only diffs where it sends.
        val retention = if (retentionKind == "none" || wantsRetention(options)) {
            retentionKind
        } else {
            "off"
        }
        val paramsHashFull = diagnosticHashFull(
            "params",
            thinking.spec.style.name,
            thinking.level.name,
            thinking.effort.orEmpty(),
            thinking.budget?.toString().orEmpty(),
            thinking.spec.toggleField.orEmpty(),
            thinking.customLevel.orEmpty(),
            // The mapping text itself can carry user-authored CEL; only
            // its hash enters, so a mapping edit diffs without leaking.
            thinking.requestMapping?.let { sha256Hex(it) }.orEmpty(),
            thinking.customConfig?.let {
                sha256Hex(it.levels.joinToString(",") + "\u0000" + it.mapping)
            }.orEmpty(),
            options.forceThinkingOff.toString(),
            // Exact bits: -0.0 and 0.0 serialize to different wire
            // bytes, so they must not hash alike; absent temperature
            // is distinct from any sent value.
            options.temperature?.toRawBits()?.toString().orEmpty(),
            thinking.maxOutputTokens.toString(),
            summary,
            routingClass(options),
            retention,
        )
        // Safety identity this wire actually sends: Meta compat and
        // Responses carry safety_identifier below strip 2; the
        // Anthropic wire carries metadata.user_id only to the exact
        // Meta Messages / Anthropic origins. Everywhere else the
        // absent sentinel, so appearing or disappearing diffs.
        val safetySent = (meta && strip < 2) ||
            (config.type == ProviderType.ANTHROPIC &&
                sendsSafetyUserId(config.baseUrl) && options.cacheStrip < 2)
        val safetyHashFull = diagnosticHashFull(
            "safety",
            if (safetySent) safetyIdentifier else "ah2-safety-absent-v1",
        )
        val fieldOrderHashFull =
            fieldOrderHashFull(config, options, systemPrompt, tools)
        val metadataUserIdHashFull = metadataUserIdHashFull(config, options)
        // Normalized params for exact gating: temperature, routing
        // class, and retention only. Thinking, output cap, summary,
        // and force-thinking-off are deliberate generation deltas on
        // a warm compaction summary (thinking-off, fitted output),
        // so they are excluded here and covered by the exact params
        // hash above; a temperature, routing, or retention change
        // still breaks exact.
        val paramsNormalizedHashFull = diagnosticHashFull(
            "paramsNormalized",
            options.temperature?.toRawBits()?.toString().orEmpty(),
            routingClass(options),
            retention,
        )
        return CacheDiagnostics.RequestHashes(
            paramsHash = paramsHashFull.take(16), keyHash = keyHashFull.take(16),
            stripHash = stripHashFull.take(16),
            safetyHash = safetyHashFull.take(16),
            fieldOrderHash = fieldOrderHashFull.take(FIELD_ORDER_HASH_HEX_CHARS),
            metadataUserIdHash = metadataUserIdHashFull.take(16),
            paramsHashFull = paramsHashFull, keyHashFull = keyHashFull,
            stripHashFull = stripHashFull, safetyHashFull = safetyHashFull,
            fieldOrderHashFull = fieldOrderHashFull,
            metadataUserIdHashFull = metadataUserIdHashFull,
            paramsNormalizedHash = paramsNormalizedHashFull.take(16),
            paramsNormalizedHashFull = paramsNormalizedHashFull,
        )
    }

    /** Length-prefixed domain-separated diagnostic hash, 16 hex chars unless [hexChars] says otherwise. */
    private fun diagnosticHash(domain: String, vararg fields: String, hexChars: Int = 16): String =
        diagnosticHashFull(domain, *fields).take(hexChars)

    /** Full 64-hex form of [diagnosticHash]; truncated values are its prefixes. */
    private fun diagnosticHashFull(domain: String, vararg fields: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update("ah2-diagnostic-$domain-v1".toByteArray(Charsets.UTF_8))
        for (field in fields) {
            digest.update(0)
            digest.update(field.length.toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(field.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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

    // Persisted downgrade registry, keyed per model + api + baseUrl: if an
    // endpoint 400s on a request carrying cache fields, strip them
    // progressively instead of failing every turn. Level 1 drops the
    // cache-lifetime field (prompt_cache_retention, or
    // prompt_cache_options on GPT-5.6 and later), level 2 also drops the
    // key and the safety identifier or legacy user field, level 3 also
    // drops the reasoning summary (Meta only). Entries persist in
    // [CacheStateStore] across process death and expire after
    // [DOWNGRADE_TTL_MS] so one transient or misattributed 400 cannot
    // strip sticky routing forever; expiry deletes the entry, so the
    // next request re-probes the full field set once and re-records
    // only if the field is still rejected. A strip inherited from the
    // registry is never refreshed by a successful stripped request, so
    // the TTL always runs from the rejection evidence.
    const val DOWNGRADE_TTL_MS: Long = 6 * 60 * 60 * 1000L

    private fun downgradeKey(model: String, api: String, baseUrl: String): String =
        "downgrade|" + sha256Hex(
            canonicalEndpoint(baseUrl) + "\u0000" + api + "\u0000" + model,
        )

    // Value: level|atMs|api|base64(baseUrl)|base64(model). The metadata
    // lets the legacy two-argument lookup find an entry recorded under
    // an exact baseUrl; the store key itself is a hash.
    private fun encodeDowngrade(model: String, api: String, baseUrl: String, level: Int, atMs: Long): String {
        fun b64(value: String) = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
        return "$level|$atMs|$api|${b64(canonicalEndpoint(baseUrl))}|${b64(model)}"
    }

    private data class DowngradeEntry(
        val storeKey: String, val model: String, val api: String,
        val baseUrl: String, val level: Int, val atMs: Long,
    )

    private fun decodeDowngrade(storeKey: String, value: String): DowngradeEntry? {
        val parts = value.split('|')
        if (parts.size != 5) return null
        fun unb64(text: String) = runCatching {
            String(java.util.Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
        }.getOrNull()
        val level = parts[0].toIntOrNull() ?: return null
        val atMs = parts[1].toLongOrNull() ?: return null
        val baseUrl = unb64(parts[3]) ?: return null
        val model = unb64(parts[4]) ?: return null
        return DowngradeEntry(storeKey, model, parts[2], baseUrl, level.coerceIn(0, 3), atMs)
    }

    private fun downgradeEntries(): List<DowngradeEntry> =
        CacheStateStore.snapshot().entries
            .filter { it.key.startsWith("downgrade|") }
            .mapNotNull { decodeDowngrade(it.key, it.value) }

    /** Exact model + api + baseUrl lookup; an expired entry is deleted and reads as 0 (re-probe). */
    fun downgradeLevel(model: String, api: String, baseUrl: String): Int =
        downgradeLevel(model, api, baseUrl, System.currentTimeMillis())

    /** Reprobe after TTL only on main-class requests; aux keeps strip. */
    fun downgradeLevelForClass(model: String, api: String, baseUrl: String, routingClass: String,
        allowReprobe: Boolean = true): Int =
        downgradeLevel(model, api, baseUrl, System.currentTimeMillis(),
            allowReprobe = allowReprobe &&
                routingClass.trim().lowercase() in setOf("main", "code", "chat"))

    internal fun downgradeLevel(model: String, api: String, baseUrl: String, nowMs: Long,
        allowReprobe: Boolean = true): Int {
        val key = downgradeKey(model, api, baseUrl)
        val entry = CacheStateStore.get(key)?.let { decodeDowngrade(key, it) } ?: return 0
        if (nowMs - entry.atMs >= DOWNGRADE_TTL_MS) {
            if (!allowReprobe) return entry.level
            CacheStateStore.remove(key)
            return 0
        }
        return entry.level
    }

    /**
     * Legacy lookup without a baseUrl (diagnostics): the highest live
     * level recorded for this model + api on any endpoint. Expired
     * entries are deleted, never reported.
     */
    fun downgradeLevel(model: String, api: String): Int =
        downgradeLevel(model, api, System.currentTimeMillis())

    internal fun downgradeLevel(model: String, api: String, nowMs: Long): Int {
        var best = 0
        downgradeEntries().filter { it.model == model && it.api == api }.forEach { entry ->
            if (nowMs - entry.atMs >= DOWNGRADE_TTL_MS) CacheStateStore.remove(entry.storeKey)
            else best = maxOf(best, entry.level)
        }
        return best
    }

    fun recordDowngrade(model: String, api: String, baseUrl: String, level: Int) {
        recordDowngrade(model, api, baseUrl, level, System.currentTimeMillis())
    }

    internal fun recordDowngrade(model: String, api: String, baseUrl: String, level: Int, nowMs: Long) {
        if (level <= 0) return
        val key = downgradeKey(model, api, baseUrl)
        val existing = CacheStateStore.get(key)?.let { decodeDowngrade(key, it) }
            ?.takeIf { nowMs - it.atMs < DOWNGRADE_TTL_MS }
        // Keep the deeper strip; its timestamp only moves when the new
        // evidence is at least as deep, so a shallower later record
        // cannot extend a deeper strip past its own TTL.
        val mergedLevel = maxOf(existing?.level ?: 0, level.coerceIn(0, 3))
        val mergedAt = if (level >= (existing?.level ?: 0)) maxOf(existing?.atMs ?: nowMs, nowMs)
            else existing!!.atMs
        CacheStateStore.put(
            key, encodeDowngrade(model, api, baseUrl, mergedLevel, mergedAt), nowMs,
        )
        runCatching {
            android.util.Log.w("HarnessCache", "cache downgrade model=$model api=$api level=$mergedLevel")
        }
    }

    /** Legacy record without a baseUrl; stored under the empty endpoint. */
    fun recordDowngrade(model: String, api: String, level: Int) {
        recordDowngrade(model, api, "", level, System.currentTimeMillis())
    }

    internal fun recordDowngrade(model: String, api: String, level: Int, nowMs: Long) {
        recordDowngrade(model, api, "", level, nowMs)
    }

    /** Test-only: clear every downgrade entry. */
    internal fun clearDowngradesForTest() = CacheStateStore.removePrefix("downgrade|")

    /** One live recorded cache-field downgrade, for Troubleshooting. */
    data class DowngradeStatus(
        val model: String,
        val api: String,
        val baseUrl: String,
        val level: Int,
        val expiresAtMs: Long,
    )

    /**
     * Live downgrades (strip level above 0, TTL not yet run out).
     * A strip above 0 means cache routing key and/or retention are
     * being withheld after a provider rejection, which cold-routes
     * requests that would otherwise hit; surfacing it beats silently
     * paying uncached rates until the 6h re-probe.
     */
    fun activeDowngrades(nowMs: Long = System.currentTimeMillis()): List<DowngradeStatus> =
        downgradeEntries()
            .filter { it.level > 0 && nowMs - it.atMs < DOWNGRADE_TTL_MS }
            .map {
                DowngradeStatus(it.model, it.api, it.baseUrl, it.level,
                    it.atMs + DOWNGRADE_TTL_MS)
            }
            .sortedWith(compareByDescending<DowngradeStatus> { it.level }
                .thenBy { it.model })

    /**
     * Forget every recorded downgrade now instead of at TTL expiry:
     * the next main request re-probes the full cache field set, and
     * a still-rejecting endpoint simply re-records the strip.
     */
    fun resetDowngrades() = CacheStateStore.removePrefix("downgrade|")

    // Meta deprecates the legacy "user" routing field in favor of
    // prompt_cache_key, so it is only sent to OpenAI/OpenRouter.
    fun supportsLegacyUserField(baseUrl: String): Boolean =
        isOpenAi(baseUrl) || isOpenRouter(baseUrl)

    /** Field names absent at each strip level, for diagnostics and errors. */
    fun strippedFields(level: Int): List<String> = strippedFields(level, meta = true, gpt56OrLater = false)

    fun strippedFields(level: Int, meta: Boolean, gpt56OrLater: Boolean): List<String> {
        if (level <= 0) return emptyList()
        val lifetime = if (gpt56OrLater) "prompt_cache_options" else "prompt_cache_retention"
        val fields = mutableListOf(lifetime)
        if (level >= 2) {
            fields += "prompt_cache_key"
            fields += if (meta) "safety_identifier" else "user"
        }
        if (level >= 3 && meta) fields += "reasoning summary"
        return fields
    }
}

/**
 * Whether a 400 rejected the prompt itself under a content policy, as
 * opposed to rejecting an optional request field. Meta reports this as
 * error code `content_policy_violation` with `param: "prompt"`; other
 * providers use content-filter spellings. The generic
 * `invalid_request_error` type alone is NOT enough: Meta also uses it
 * for the field rejections the strip loop exists for, so detection
 * requires a policy/filter code or wording, or the prompt parameter
 * being named as the invalid one.
 */
internal fun isContentPolicyRejection(failure: StreamEvent.Failure): Boolean {
    if (failure.code != 400) return false
    val errorCode = failure.errorCode.orEmpty().lowercase()
        .replace('-', '_').replace(' ', '_')
    if (errorCode in setOf(
            "content_policy_violation", "content_filter", "content_filtered",
            "content_filter_error", "policy_violation", "safety_filter",
            "invalid_prompt", "prompt_invalid",
        ) || "content_policy" in errorCode || "content_filter" in errorCode
    ) return true
    val message = failure.message.lowercase()
    if ("content_policy_violation" in message ||
        "content policy" in message ||
        "content management policy" in message ||
        "content filter" in message ||
        "content_filter" in message ||
        "filtered due to the prompt" in message ||
        ("prompt triggering" in message && "policy" in message)
    ) return true
    // `"param": "prompt"` (or param=prompt) names the prompt, not a
    // cache field, as the invalid parameter.
    return Regex(""""param"\s*:\s*"prompt"|\bparam\s*=\s*prompt\b""")
        .containsMatchIn(message)
}

/**
 * Plain-language replacement for a content-policy 400. The raw provider
 * JSON tells the user nothing actionable; this names what happened, the
 * likely trigger (recent tool output or earlier history, not
 * necessarily the latest message), and the recovery options. The HTTP
 * status stays on [StreamEvent.Failure.code] and the provider error
 * code is preserved both in the text and on the failure itself.
 */
internal fun contentPolicyFailure(failure: StreamEvent.Failure): StreamEvent.Failure {
    val codeDetail = failure.errorCode?.takeIf { it.isNotBlank() }
        ?.let { "; code: ${it.take(80)}" }.orEmpty()
    return failure.copy(
        message = "The provider filtered this prompt under its content policy " +
            "(HTTP 400$codeDetail), so removing cache fields cannot fix it. " +
            "The trigger is often " +
            "recent tool output or earlier history rather than your latest " +
            "message. " + PolicyBlock.recoveryText(),
        retryable = false,
    )
}

/**
 * Progressive pre-output 400 fallback for cache fields, on the two
 * endpoint families that document them: exact Meta origin (Chat
 * Completions and Responses; never the Messages wire) and the exact
 * OpenAI host (same wires). Strict gateways never enter this wrapper,
 * so they never receive the fields and never see a strip retry.
 *
 * Meta also returns a generic HTTP 400 invalid_request_error that names no
 * field ("The request contains invalid parameters"), so a named-field check
 * alone leaves the turn paused. On Meta, any pre-output 400 strips the
 * optional fields one level at a time, each level tried once: level 1
 * drops prompt_cache_retention, level 2 also drops prompt_cache_key and
 * safety_identifier, level 3 also drops the reasoning summary.
 *
 * OpenAI is narrower: a generic 400 there is far more likely to be
 * history or limits than a documented cache field, so the only generic
 * step is level 1, and only when the failed attempt actually carried a
 * cache-lifetime field (prompt_cache_retention pre-5.6,
 * prompt_cache_options on 5.6 and later). Level 2 (prompt_cache_key and
 * the legacy user field) is reached only when the error names one of
 * them. There is no level 3 on OpenAI: the reasoning summary is a
 * standard field there, not a cache hint.
 *
 * A 400 that names a field jumps straight to the level that removes it.
 * Content-policy / invalid-prompt 400s are the exception: the provider
 * rejected the prompt itself, so stripping cache fields cannot help and
 * is never retried; the failure is rewritten in plain language instead.
 * The loop is bounded by the strip levels and never retries after any
 * response output (text, thinking, tool calls, usage, or done), so a
 * retry cannot duplicate visible output or tool execution.
 *
 * A downgrade is remembered per model + api + baseUrl in
 * [PromptCachePolicy] with its TTL when the error named the field, or
 * when a stripped retry then succeeds, which is the evidence the field
 * caused the rejection. A generic 400 that survives every strip is not
 * remembered: its cause is elsewhere and stripping cache routing for
 * hours would not fix it. After the TTL the entry is gone and the next
 * request re-probes the full field set. The surfaced error names the
 * fields that were stripped and tried.
 */
internal class CacheFieldFallbackProvider(private val delegate: LlmProvider) : LlmProvider {
    override fun streamChat(
        config: ProviderConfig,
        apiKey: String,
        systemPrompt: String,
        messages: List<com.androidharness.app.core.ChatMessage>,
        tools: List<ToolSchema>,
        options: RequestOptions,
    ): kotlinx.coroutines.flow.Flow<StreamEvent> = kotlinx.coroutines.flow.flow {
        val meta = PromptCachePolicy.supportsMetaCacheFields(config.type, config.baseUrl)
        val openAi = (config.type == ProviderType.OPENAI_COMPAT ||
            config.type == ProviderType.OPENAI_RESPONSES) &&
            PromptCachePolicy.isOpenAi(config.baseUrl)
        if (!meta && !openAi) {
            delegate.streamChat(config, apiKey, systemPrompt, messages, tools, options)
                .collect { emit(it) }
            return@flow
        }
        val api = if (config.type == ProviderType.OPENAI_RESPONSES) "responses" else "chat"
        val maxStrip = if (meta) 3 else 2
        val initialStrip = maxOf(
            options.cacheStrip,
            PromptCachePolicy.downgradeLevelForClass(config.model, api, config.baseUrl,
                PromptCachePolicy.routingClass(options),
                allowReprobe = options.cacheClass.trim().lowercase() in
                    setOf("main", "code", "chat")),
        ).coerceIn(0, maxStrip)
        // Whether the first attempt carries a strippable lifetime field;
        // the OpenAI generic-400 step exists only in that case.
        val sentLifetime = openAi && PromptCachePolicy.sendsOpenAiCacheLifetime(
            config.type, config.baseUrl, config.model,
            options.copy(cacheStrip = initialStrip),
        )
        var strip = initialStrip
        // Highest strip level an error actually named. Generic 400s may
        // push the retry loop past it, but only the named level is
        // evidence worth persisting: a level-1 named error followed by
        // unrelated generic 400s must not latch a level-3 downgrade.
        var namedEvidenceLevel = 0
        while (true) {
            var output = false
            var failure: StreamEvent.Failure? = null
            try {
                delegate.streamChat(config, apiKey, systemPrompt, messages, tools,
                    options.copy(cacheStrip = strip)).collect { event ->
                    // A failure can arrive wrapped in a Batch; unwrap it so
                    // the strip decision sees it instead of treating the
                    // attempt as a success.
                    val flat = event.flattened()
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
                if (strip > initialStrip) {
                    PromptCachePolicy.recordDowngrade(config.model, api, config.baseUrl, strip)
                }
                return@flow
            }
            val namedLevel = PromptCachePolicy.namedCacheStripLevel(
                rejected.message, config, options.copy(cacheStrip = strip))
            if (namedLevel > namedEvidenceLevel) namedEvidenceLevel = namedLevel
            val contentPolicy = isContentPolicyRejection(rejected)
            val nextStrip = when {
                contentPolicy || output || rejected.code != 400 -> null
                namedLevel > strip -> namedLevel.coerceAtMost(maxStrip)
                meta && strip < maxStrip -> strip + 1
                openAi && sentLifetime && strip < 1 -> 1
                else -> null
            }
            if (nextStrip == null) {
                val evidenced = namedEvidenceLevel.coerceAtMost(maxStrip)
                if (evidenced > initialStrip) {
                    PromptCachePolicy.recordDowngrade(config.model, api, config.baseUrl, evidenced)
                }
                val stripped = PromptCachePolicy.strippedFields(
                    strip, meta = meta,
                    gpt56OrLater = PromptCachePolicy.isGpt56OrLater(config.model),
                )
                emit(if (PolicyBlock.isUserBlocked(rejected)) PolicyBlock.userBlockedFailure(rejected)
                else if (contentPolicy) contentPolicyFailure(rejected)
                else if (rejected.code == 400 && stripped.isNotEmpty()) rejected.copy(
                    message = rejected.message.trimEnd() +
                        (if (strip > initialStrip) " Retried without " else " Tried without ") +
                        stripped.joinToString(", ") +
                        "; the request still failed with HTTP 400.",
                ) else rejected)
                return@flow
            }
            strip = nextStrip
            val evidenced = namedEvidenceLevel.coerceAtMost(maxStrip)
            if (evidenced > initialStrip) {
                PromptCachePolicy.recordDowngrade(config.model, api, config.baseUrl, evidenced)
            }
        }
    }
}

/** Historical name; the wrapper now also covers the exact OpenAI host. */
internal typealias MetaCacheFallbackProvider = CacheFieldFallbackProvider
