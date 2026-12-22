package com.androidharness.app.agent

import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Heap pressure signal from the Application trim/low-memory callbacks.
 * Read at shrink time; expires so one trim does not evict forever.
 */
object ImageHeapPressure {
    @Volatile private var untilMs: Long = 0L

    fun signal(nowMs: Long = System.currentTimeMillis()) {
        untilMs = nowMs + SIGNAL_TTL_MS
    }

    fun active(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < untilMs

    const val SIGNAL_TTL_MS = 10 * 60 * 1000L
}

/**
 * Provider image limits, read from vendor docs Dec 22, 2026. These are
 * the only standing caps: below them images stay in the prefix
 * indefinitely, because a kept image re-bills mostly at the cached
 * rate (about 1,024 estimate tokens) while one eviction batch
 * re-bills the whole suffix behind it uncached (about 188k tokens
 * for one scheduled batch on device).
 *
 * Worst case at 1M context, 200 screenshots of 300k base64 chars:
 * 60M chars retained (about 60MB Latin-1 heap) and about 205k
 * estimate tokens. Every wire below caps count or bytes far under
 * that, so the batch fires on the provider cap, once, oldest first,
 * and compaction folds the chat long before 200 images accumulate
 * on wires with room for them.
 */
internal object ImagePressurePolicy {
    /** Soft heap bound at turn boundaries: 32M base64 chars, about 32MB. */
    const val SOFT_MAX_IMAGE_CHARS = 32_000_000L

    /** Under a live heap signal, relieve to half the soft bound, even mid-turn. */
    const val HEAP_MAX_IMAGE_CHARS = 16_000_000L

    fun forRun(
        config: ProviderConfig,
        contextTokens: Int,
        heapPressure: Boolean = ImageHeapPressure.active(),
        relieveImages: Int = 0,
    ): ContextHygiene.ImagePressure {
        val host = config.baseUrl.trim().toHttpUrlOrNull()?.host.orEmpty()
        // Meta vision docs: practical ceiling about 50 images per
        // request, bounded by payload and context. Anthropic: 100 per
        // request on 200k-context models, 600 otherwise, 32MB request
        // size on standard endpoints. OpenAI: 1,500 images, 512MB
        // payload; Azure OpenAI: 10 images per chat call. Gemini
        // inline data: 20MB total request, thousands of files.
        // Unknown gateways get the conservative Anthropic-shaped cap
        // rather than assuming OpenAI-sized room.
        val (maxImages, maxChars) = when {
            PromptCachePolicy.isMeta(config.baseUrl) ||
                PromptCachePolicy.isMetaMessages(config.baseUrl) ->
                50 to 24_000_000L
            host == "api.anthropic.com" ->
                (if (contextTokens in 1..200_000) 100 else 600) to 24_000_000L
            host == "api.openai.com" -> 1_500 to 64_000_000L
            host.endsWith(".openai.azure.com") || host.contains("azure") ->
                10 to 16_000_000L
            config.type == ProviderType.GEMINI -> 3_000 to 16_000_000L
            config.type == ProviderType.ANTHROPIC -> 100 to 24_000_000L
            else -> 100 to 24_000_000L
        }
        return ContextHygiene.ImagePressure(
            hardMaxImages = maxImages,
            hardMaxImageChars = if (heapPressure) {
                minOf(maxChars, HEAP_MAX_IMAGE_CHARS)
            } else maxChars,
            softMaxImageChars = SOFT_MAX_IMAGE_CHARS,
            relieveImages = relieveImages,
        )
    }
}
