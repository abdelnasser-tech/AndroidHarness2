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
 * Provider image caps. Count caps follow vendor docs checked
 * Dec 22, 2026 where a count is documented; the base64-char caps
 * are AH2 heap/cache policy, not vendor limits, and sit far under
 * documented payload ceilings. These are the only standing caps:
 * below them images stay in the prefix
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
    /** Soft heap bound, fold-only: 32M base64 chars, about 32MB. */
    const val SOFT_MAX_IMAGE_CHARS = 32_000_000L

    /** Under a live heap signal, fold-only ceiling is half the soft bound. */
    const val HEAP_MAX_IMAGE_CHARS = 16_000_000L

    fun forRun(
        config: ProviderConfig,
        contextTokens: Int,
        heapPressure: Boolean = ImageHeapPressure.active(),
        relieveImages: Int = 0,
        restartReplay: Boolean = false,
        policyEvictionAllowed: Boolean = false,
        compactionFoldAvailable: Boolean = false,
    ): ContextHygiene.ImagePressure {
        val host = config.baseUrl.trim().toHttpUrlOrNull()?.host.orEmpty()
        // Documented count caps (vendor docs, Dec 22, 2026): Meta
        // hard cap 50 images per request (over 50 returns 400). Anthropic: 100 per request on
        // 200k-context models, 600 on larger-context models, 128MB
        // request size on the first-party endpoint; unknown context
        // (0) defaults to 100, since the model may be a 200k one.
        // OpenAI: 1,500 images, 512MB payload. Azure OpenAI: 50
        // images per request documented for GPT-4o/GPT-4.1; other
        // Azure models are not distinguished here. Gemini: 3,000
        // combined images/documents on standard text models, not a
        // universal cap (image-generation models allow far fewer);
        // the char policy cap binds long before the count for
        // screenshot-sized images. Unknown gateways get the
        // conservative Anthropic-shaped cap rather than assuming
        // OpenAI-sized room.
        // The char caps paired below are AH2 heap/cache policy, not
        // vendor wire limits.
        // Hard byte ceilings are request-size safety bounds under
        // documented payload limits where known, and deliberately far
        // above AH2 policy caps. Policy caps never rewrite a warm
        // prefix by themselves; they batch only on a compaction fold.
        val (maxImages, hardBytes, policyBytes) = when {
            PromptCachePolicy.isMeta(config.baseUrl) ||
                PromptCachePolicy.isMetaMessages(config.baseUrl) ->
                Triple(50, 96_000_000L, 24_000_000L)
            host == "api.anthropic.com" ->
                Triple(if (contextTokens > 200_000) 600 else 100,
                    96_000_000L, 24_000_000L)
            host == "api.openai.com" ->
                Triple(1_500, 256_000_000L, 64_000_000L)
            host.endsWith(".openai.azure.com") || host.contains("azure") ->
                Triple(50, 64_000_000L, 16_000_000L)
            config.type == ProviderType.GEMINI ->
                Triple(3_000, 64_000_000L, 16_000_000L)
            config.type == ProviderType.ANTHROPIC ->
                Triple(100, 64_000_000L, 24_000_000L)
            else -> Triple(100, 64_000_000L, 24_000_000L)
        }
        return ContextHygiene.ImagePressure(
            hardMaxImages = maxImages,
            hardMaxImageChars = hardBytes,
            policyMaxImageChars = policyBytes,
            softMaxImageChars = SOFT_MAX_IMAGE_CHARS,
            relieveImages = relieveImages,
            heapMaxImageChars = if (heapPressure) {
                minOf(policyBytes, HEAP_MAX_IMAGE_CHARS)
            } else Long.MAX_VALUE,
            restartReplay = restartReplay,
            policyEvictionAllowed = policyEvictionAllowed,
            compactionFoldAvailable = compactionFoldAvailable,
        )
    }
}
