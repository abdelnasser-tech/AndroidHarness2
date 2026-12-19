package com.androidharness.app.llm

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Exact Meta Model API origin. Cache fields, retention, and the key-rotation
 * guard apply only here: https, host api.meta.ai, default port, /v1 path.
 * Lookalike hosts, userinfo tricks, plain http, nonstandard ports, and
 * custom paths are custom endpoints and get none of the Meta treatment.
 */
internal object MetaCacheOrigin {
    fun isMeta(baseUrl: String): Boolean {
        val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == "https" &&
            url.host == "api.meta.ai" &&
            url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.encodedPath.trimEnd('/') == "/v1"
    }

    /**
     * Rotating API keys round-robin defeats prompt-cache locality: cached
     * prefixes are scoped to the account/team behind a key, so alternating
     * keys keeps landing on cold cache and paying uncached rates on the
     * full context. With more than one enabled key on Meta, rotation is
     * off by default; failover to the next key after a rejection still works.
     */
    fun rotationSuppressed(baseUrl: String, enabledKeyCount: Int): Boolean =
        enabledKeyCount > 1 && isMeta(baseUrl)
}
