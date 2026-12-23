package com.androidharness.app.llm

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Exact Meta Model API origin. Cache fields, retention, and the key-rotation
 * guard apply only here: https, host api.meta.ai, default port, /v1 path.
 * Lookalike hosts, userinfo tricks, plain http, nonstandard ports, and
 * custom paths are custom endpoints and get none of the Meta treatment.
 *
 * Equivalent spellings of the exact origin (uppercase scheme/host, an
 * explicit :443, a trailing slash, surrounding whitespace) are normalized
 * to [CANONICAL] instead of silently losing cache fields. Near misses that
 * look like Meta but are not the exact origin produce a visible warning,
 * because silently paying uncached rates is a money bug, not a style issue.
 */
internal object MetaCacheOrigin {
    const val CANONICAL = "https://api.meta.ai/v1"

    fun isMeta(baseUrl: String): Boolean = normalize(baseUrl) != null

    /**
     * Exact Meta origin for the Anthropic-compatible Messages wire. Meta
     * documents the SDK base URL as https://api.meta.ai (the SDK appends
     * /v1/messages), while the OpenAI wires use https://api.meta.ai/v1.
     * Accept both spellings here so a saved canonical /v1 base cannot turn
     * into /v1/v1/messages, and so rotation protection and model warnings
     * also apply to the documented root base. This does NOT make
     * prompt_cache_key or prompt_cache_retention valid on Messages: that
     * wire uses cache_control breakpoints only, and unknown top-level
     * fields are rejected with HTTP 400.
     */
    fun isMetaMessages(baseUrl: String): Boolean {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == "https" &&
            url.host == "api.meta.ai" &&
            url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null &&
            url.encodedPath.trimEnd('/') in setOf("", "/v1")
    }

    /** Canonical Messages endpoint for either accepted Meta base spelling. */
    fun messagesUrl(baseUrl: String): String? =
        if (isMetaMessages(baseUrl)) "https://api.meta.ai/v1/messages" else null

    /** Canonical Anthropic-shape model list endpoint for Meta Messages. */
    fun messagesModelsUrl(baseUrl: String): String? =
        if (isMetaMessages(baseUrl)) "https://api.meta.ai/v1/models" else null

    /**
     * Canonical form when [baseUrl] is the exact Meta origin in any
     * equivalent spelling, else null. Query, fragment, and userinfo are
     * rejected: they are never part of a base URL and can smuggle a
     * different destination past a casual read.
     */
    fun normalize(baseUrl: String): String? {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return null
        val exact = url.scheme == "https" &&
            url.host == "api.meta.ai" &&
            url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null &&
            url.encodedPath.trimEnd('/') == "/v1"
        return if (exact) CANONICAL else null
    }

    /** True when the spelling differs from canonical but means the same origin. */
    fun needsNormalization(baseUrl: String): Boolean =
        normalize(baseUrl) != null && baseUrl.trim() != CANONICAL

    /**
     * Warning for a base URL that looks like Meta but is not the exact
     * origin, so cache fields will not be sent. Null for the exact origin
     * (any equivalent spelling) and for unrelated custom endpoints, which
     * are a legitimate choice and need no nagging.
     */
    fun originWarning(baseUrl: String): String? {
        if (isMeta(baseUrl)) return null
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return null
        val looksMeta = url.host == "api.meta.ai" || url.host.endsWith(".meta.ai") ||
            url.host.startsWith("api.meta.ai.") || url.username.contains("meta.ai")
        if (!looksMeta) return null
        return "This looks like the Meta endpoint but is not exactly $CANONICAL, " +
            "so prompt-cache fields will not be sent and requests may bill at " +
            "uncached rates. Use $CANONICAL for Meta cache routing."
    }

    /**
     * One row of the Meta model-warning table. [exactIds] match the whole
     * normalized model ID; [idContains] matches a substring. A rule with
     * [expiresAtMs] self-removes after that instant, so a dated warning
     * cannot nag forever once it is stale history; null never expires
     * (a standing pricing trap). The table is in-code on purpose: no
     * remote fetch, so warnings work offline and can never move the
     * cache prefix or a request.
     */
    internal data class ModelWarningRule(
        val exactIds: Set<String> = emptySet(),
        val idContains: String? = null,
        val message: String,
        val expiresAtMs: Long? = null,
    ) {
        fun matches(normalizedId: String, nowMs: Long): Boolean =
            (expiresAtMs == null || nowMs < expiresAtMs) &&
                (normalizedId in exactIds ||
                    (idContains != null && normalizedId.contains(idContains)))
    }

    // Contributor IDs were removed 2026-12-16; the warning matters most
    // right after removal and self-removes 2027-03-16 (90 days later),
    // when no catalog or saved config should still carry one.
    internal val MODEL_WARNING_RULES = listOf(
        ModelWarningRule(
            exactIds = setOf("muse-ember-1.0"),
            message = "muse-ember-1.0 bills long-context rates on the full request " +
                "above 200k input tokens. muse-ember-1.1 has no " +
                "long-context premium and is cheaper at large context.",
        ),
        ModelWarningRule(
            idContains = "contributor",
            message = "Contributor model IDs were removed from the Meta Model API " +
                "on Dec 16, 2026 and requests to them fail. Use the " +
                "standard model ID or muse-ember-1.1.",
            expiresAtMs = 1_805_155_200_000L, // 2027-03-16T00:00:00Z
        ),
    )

    /**
     * Warning for manually entered Meta model IDs with known money traps.
     * Only applies on the exact Meta origin; the same string on another
     * provider is that provider's business.
     */
    fun modelWarning(baseUrl: String, model: String): String? =
        modelWarning(baseUrl, model, System.currentTimeMillis())

    internal fun modelWarning(baseUrl: String, model: String, nowMs: Long): String? {
        if (!isMeta(baseUrl) && !isMetaMessages(baseUrl)) return null
        val id = model.trim().lowercase()
        return MODEL_WARNING_RULES.firstOrNull { it.matches(id, nowMs) }?.message
    }

    /**
     * Rotating API keys round-robin defeats prompt-cache locality: cached
     * prefixes are scoped to the account/team behind a key, so alternating
     * keys keeps landing on cold cache and paying uncached rates on the
     * full context. With more than one enabled key on Meta, rotation is
     * off by default; failover to the next key after a rejection still works.
     */
    fun rotationSuppressed(baseUrl: String, enabledKeyCount: Int): Boolean =
        enabledKeyCount > 1 && (isMeta(baseUrl) || isMetaMessages(baseUrl))
}
