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
    fun supportsKey(baseUrl: String): Boolean = when (baseUrl.toHttpUrlOrNull()?.host) {
        "api.openai.com", "openrouter.ai", "api.meta.ai" -> true
        else -> false
    }

    fun isMeta(baseUrl: String): Boolean =
        baseUrl.toHttpUrlOrNull()?.host == "api.meta.ai"

    // Meta documents prompt_cache_retention ("24h") on /v1/responses only, so
    // callers must attach it on the Responses wire alone, never chat/completions.
    fun supportsRetention(baseUrl: String): Boolean = isMeta(baseUrl)

    // Meta asks for a key identifying the shared prefix/app/use case, not a
    // per-user or per-request value. This is a single-user build, so every
    // Meta request (all chats, turns, compaction and auxiliary calls) routes
    // with one constant app+model key to maximize prefix-cache hits.
    fun metaKey(model: String): String =
        ("androidharness2:" + model.replace(Regex("[^A-Za-z0-9._:-]"), "-")).take(64)

    // Meta deprecates the legacy "user" routing field in favor of
    // prompt_cache_key, so it is only sent to OpenAI/OpenRouter.
    fun supportsLegacyUserField(baseUrl: String): Boolean = when (baseUrl.toHttpUrlOrNull()?.host) {
        "api.openai.com", "openrouter.ai" -> true
        else -> false
    }
}
