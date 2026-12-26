package com.androidharness.app.agent

import com.androidharness.app.llm.CacheStateStore
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.isContentPolicyRejection
import java.security.MessageDigest

/**
 * Safe retry/fallback classification for a keepalive ping rejected
 * with HTTP 400.
 *
 * Why retrying is safe here, and where the bounds are:
 * - An HTTP 400 is a request-validation rejection: the provider
 *   refused the request before processing it, so the failed attempt
 *   produced no usage and no charge. Retrying a corrected shape
 *   therefore cannot double-bill the ping; the only attempt that can
 *   bill is the first one the provider accepts, which is the one
 *   ping the caps already reserved for. This holds only while no
 *   usage arrived: a failure after usage is never retried, because
 *   that attempt may already have billed.
 * - At most [MAX_KEEPALIVE_PING_FALLBACKS] fallback attempts follow
 *   the first try (duplicate-item dedupe counts against the same
 *   budget), and the caller re-checks the per-chat and global spend
 *   caps before every fallback, so a fallback can never spend past
 *   the ceilings the first attempt was admitted under.
 * - Only non-prefix parameters change: cache-field strip level
 *   (retention, prompt_cache_key / safety_identifier / metadata,
 *   reasoning summary), temperature, thinking level, and the ping
 *   output cap. System prompt, tools, history, model, routing class,
 *   and key are never touched, so the frozen prefix bytes the ping
 *   exists to warm stay identical on every attempt. A 400 naming a
 *   prefix component (tools, input, messages, system, model) is
 *   never retried by rewriting it.
 * - Auth, quota/rate-limit, model-not-found, content-policy, and
 *   context-overflow rejections are never retried immediately:
 *   dropping a field cannot fix them, and hammering them risks the
 *   key. The ping stops and the existing transient-stop re-arm is
 *   the backoff.
 *
 * A fallback shape that succeeds is remembered (persisted per
 * model + api + baseUrl, same TTL as the cache-field downgrade
 * registry, plus the strip level on the per-chat record) so the
 * next ping sends the working shape first instead of re-buying the
 * 400. Strip levels also go through
 * [PromptCachePolicy.recordDowngrade], the registry the ping and
 * main turns already read.
 */
internal const val MAX_KEEPALIVE_PING_FALLBACKS = 2

/** Largest corrected ping output cap a reasoning/max-output fallback may set. */
internal const val MAX_KEEPALIVE_PING_CORRECTED_OUTPUT_TOKENS = 256

internal sealed interface KeepalivePingRetryDecision {
    /** Retry once with [options]; [label] is a bounded token for detail/telemetry. */
    data class Retry(val options: RequestOptions, val label: String) :
        KeepalivePingRetryDecision

    /** Do not retry; [reason] is a bounded token naming the class. */
    data class NoRetry(val reason: String) : KeepalivePingRetryDecision
}

private fun noRetry(reason: String) = KeepalivePingRetryDecision.NoRetry(reason)

/**
 * Classify one failed ping attempt. [fallbacksUsed] counts fallback
 * attempts already spent on this ping (dedupe included);
 * [usageReceived] vetoes any retry. [maxStrip] is the deepest strip
 * level that changes this wire (3 Meta, 2 OpenAI/OpenRouter/
 * Anthropic-metadata, 0 elsewhere): a strip retry past it would
 * resend identical bytes, so it is not offered.
 */
internal fun classifyKeepalivePingFailure(
    failure: StreamEvent.Failure?,
    current: RequestOptions,
    fallbacksUsed: Int,
    usageReceived: Boolean,
    maxStrip: Int = 3,
): KeepalivePingRetryDecision {
    if (usageReceived) return noRetry("usageAlreadyBilled")
    if (failure == null) return noRetry("noFailureDetail")
    if (fallbacksUsed >= MAX_KEEPALIVE_PING_FALLBACKS) return noRetry("fallbackBoundReached")
    val message = failure.message
    val text = message.lowercase()
    val errorCode = failure.errorCode.orEmpty().lowercase()
        .replace('-', '_').replace(' ', '_')
    val haystack = "$errorCode $text"
    val rawParam = Regex(""""param"\s*:\s*"([^"]+)"|\bparam\s*=\s*([a-z0-9_.\[\]]+)""")
        .find(text)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
        .orEmpty()
    val param = rawParam.removePrefix("body.").removePrefix("request.")
        .let { value -> when {
            value.startsWith("prompt_cache_options.") -> "prompt_cache_options"
            value.startsWith("metadata.") -> "metadata"
            else -> value
        } }

    // Classes a field drop cannot fix. Checked before any field
    // mapping so, e.g., a quota message that mentions retention
    // never strips cache routing.
    if (isContentPolicyRejection(failure) ||
        "content_policy" in haystack || "content policy" in text ||
        "content filter" in text
    ) return noRetry("contentPolicy")
    if (failure.code == 401 || failure.code == 403 ||
        "invalid_api_key" in haystack || "authentication" in haystack ||
        "unauthorized" in haystack || "permission_denied" in haystack ||
        "user_blocked" in haystack ||
        ("api key" in text && ("invalid" in text || "incorrect" in text))
    ) return noRetry("auth")
    if (failure.code == 402 || failure.code == 429 ||
        "insufficient_quota" in haystack || "quota" in haystack ||
        "rate_limit" in haystack || "rate limit" in text ||
        "too many requests" in text || "billing" in haystack ||
        "insufficient credits" in text || "insufficient balance" in text
    ) return noRetry("quotaOrRateLimit")
    if (failure.code == 404 || failure.code == 410 ||
        "model_not_found" in haystack || "unknown model" in text ||
        Regex("""model[^.]{0,60}(not found|does not exist|no such model)""")
            .containsMatchIn(text)
    ) return noRetry("modelNotFound")
    if (ContextOverflow.isOverflow(message)) return noRetry("contextOverflow")
    // Duplicate-item has its own dedupe retry in the caller and
    // counts against the same fallback budget; never strip for it.
    if (com.androidharness.app.llm.ResponsesInputDedupe.isDuplicateItemError(message)) {
        return noRetry("duplicateItemHandledSeparately")
    }
    // Only a 400 is a pre-processing validation rejection. Anything
    // else (5xx, transport, streamed error) may have processed, so
    // it stops and backs off via transient re-arm instead.
    if (failure.code != 400) return noRetry("notHttp400")

    // A named prefix component is never rewritten to make the ping
    // pass: that would warm a different prefix than the main turn.
    if (param in setOf(
            "tools", "tool_choice", "input", "messages", "system",
            "instructions", "model", "prompt",
        )
    ) return noRetry("prefixParamRejected")

    fun stripRetry(target: Int, label: String): KeepalivePingRetryDecision {
        val level = target.coerceAtMost(maxStrip)
        if (level <= current.cacheStrip) return noRetry("fieldAlreadyDropped")
        return KeepalivePingRetryDecision.Retry(
            current.copy(cacheStrip = level), label)
    }

    val named = param.ifBlank { text }
    return when {
        // Reasoning/max-output conflicts first: their messages often
        // mention reasoning and summary together, and the fix is a
        // corrected generation shape, not a summary strip.
        param in setOf("max_output_tokens", "max_completion_tokens", "max_tokens") ||
            (("max_output_tokens" in text || "max_completion_tokens" in text ||
                "max_tokens" in text) &&
                ("at least" in text || "minimum" in text || "too small" in text ||
                    "reasoning" in text)) -> {
            if (("too large" in text || "exceeds the maximum" in text ||
                    "maximum allowed" in text) && "at least" !in text
            ) {
                // The ping already asks for the minimum; there is
                // no smaller corrected cap to retry with.
                noRetry("maxOutputTooLargeAlreadyMinimal")
            } else {
                val parsedMinimum = listOf(
                    Regex("""at least\s+(\d+)"""),
                    Regex("""minimum(?:\s+of)?\s+(\d+)"""),
                    Regex(""">=\s*(\d+)"""),
                ).firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1)?.toIntOrNull() }
                val corrected = when {
                    parsedMinimum != null -> parsedMinimum
                    current.maxOutputTokens < 16 -> 16
                    else -> (current.maxOutputTokens * 4)
                        .coerceAtMost(MAX_KEEPALIVE_PING_CORRECTED_OUTPUT_TOKENS)
                }
                when {
                    corrected > MAX_KEEPALIVE_PING_CORRECTED_OUTPUT_TOKENS ->
                        noRetry("correctedOutputExceedsSpendBound")
                    corrected <= current.maxOutputTokens ->
                        noRetry("maxOutputAlreadyCorrected")
                    else -> KeepalivePingRetryDecision.Retry(
                        current.copy(maxOutputTokens = corrected),
                        "raiseMaxOutputTo$corrected")
                }
            }
        }
        // Thinking-off dial rejected: the model will not accept
        // effort none / thinking disabled. Step to the cheapest
        // thinking level and give reasoning room inside a bounded
        // output cap; prefix bytes do not change.
        param in setOf(
            "reasoning.effort", "reasoning_effort", "thinking",
            "chat_template_kwargs", "enable_thinking", "reasoning",
        ) && "summary" !in named ||
            (("reasoning_effort" in text || "effort" in text ||
                "thinking" in text) &&
                ("not supported" in text || "unsupported" in text ||
                    "does not support" in text || "invalid" in text) &&
                "summary" !in text) -> {
            val nextThinking = when (current.thinking) {
                ThinkingLevel.OFF -> ThinkingLevel.MINIMAL
                ThinkingLevel.MINIMAL -> ThinkingLevel.LOW
                else -> null
            } ?: return noRetry("thinkingAlreadyRaised")
            KeepalivePingRetryDecision.Retry(
                current.copy(
                    thinking = nextThinking,
                    forceThinkingOff = false,
                    maxOutputTokens = maxOf(current.maxOutputTokens, 16),
                ),
                "thinking${nextThinking.name.lowercase()}")
        }
        param.isNotBlank() && param !in setOf(
            "prompt_cache_retention", "prompt_cache_options", "prompt_cache_key",
            "safety_identifier", "session_id", "user", "metadata", "user_id",
            "reasoning.summary", "temperature") -> noRetry("unknownParam")
        "prompt_cache_retention" in named || "prompt_cache_options" in named ->
            stripRetry(1, "dropRetention")
        "prompt_cache_key" in named || "safety_identifier" in named ||
            "session_id" in named || param == "user" ->
            stripRetry(2, "dropCacheKeyAndSafety")
        "metadata" in named || "user_id" in named ->
            // Strip 2 is the no-safety-identity level on every wire:
            // safety_identifier on Meta/OpenAI, metadata.user_id on
            // the Anthropic wire (gated on cacheStrip there).
            stripRetry(2, "dropSafetyMetadata")
        ("summary" in named && ("reasoning" in named || param.contains("summary"))) ->
            stripRetry(3, "dropReasoningSummary")
        param == "temperature" || "temperature" in text &&
            ("not supported" in text || "unsupported" in text ||
                "unknown" in text || "unrecognized" in text) ->
            if (current.temperature == null) noRetry("fieldAlreadyDropped")
            else KeepalivePingRetryDecision.Retry(
                current.copy(temperature = null), "dropTemperature")
        // A named parameter we do not knowingly send as a droppable
        // non-prefix field: guessing a drop could rewrite the
        // prefix, so stop instead.
        param.isNotBlank() -> noRetry("unknownParam")
        // Generic unnamed 400 (Meta's "invalid parameters" shape):
        // one progressive strip step, exactly like the main-turn
        // cache-field fallback. The rejected attempt billed
        // nothing, and a succeeding retry is the reserved ping.
        current.cacheStrip < maxStrip ->
            stripRetry(current.cacheStrip + 1, "genericStrip${current.cacheStrip + 1}")
        else -> noRetry("generic400NoStripLeft")
    }
}

/** Deepest strip level that changes the wire for this provider. */
internal fun keepalivePingMaxStrip(
    type: com.androidharness.app.llm.ProviderType,
    baseUrl: String,
): Int = when {
    PromptCachePolicy.supportsMetaCacheFields(type, baseUrl) -> 3
    PromptCachePolicy.isOpenAi(baseUrl) ||
        PromptCachePolicy.isOpenRouter(baseUrl) ||
        type == com.androidharness.app.llm.ProviderType.ANTHROPIC &&
            PromptCachePolicy.sendsSafetyUserId(baseUrl) -> 2
    else -> 0
}

/**
 * The ping shape a successful fallback proved, remembered so the
 * next ping sends it first. Non-prefix fields only, by construction.
 */
internal data class KeepalivePingShape(
    val cacheStrip: Int = 0,
    val maxOutputTokens: Int = 0,
    val thinking: ThinkingLevel = ThinkingLevel.OFF,
    val temperatureOff: Boolean = false,
) {
    fun isEmpty(): Boolean =
        cacheStrip <= 0 && maxOutputTokens <= 0 &&
            thinking == ThinkingLevel.OFF && !temperatureOff

    /** Apply over freshly built ping options; never loosens a deeper shape. */
    fun applyTo(options: RequestOptions): RequestOptions = options.copy(
        cacheStrip = maxOf(options.cacheStrip, cacheStrip).coerceIn(0, 3),
        maxOutputTokens = if (maxOutputTokens > 0) {
            maxOf(options.maxOutputTokens, maxOutputTokens)
        } else options.maxOutputTokens,
        thinking = if (thinking != ThinkingLevel.OFF &&
            options.thinking == ThinkingLevel.OFF
        ) thinking else options.thinking,
        forceThinkingOff = if (thinking != ThinkingLevel.OFF) false
        else options.forceThinkingOff,
        temperature = if (temperatureOff) null else options.temperature,
    )

    fun mergedWith(other: KeepalivePingShape): KeepalivePingShape = KeepalivePingShape(
        cacheStrip = maxOf(cacheStrip, other.cacheStrip),
        maxOutputTokens = maxOf(maxOutputTokens, other.maxOutputTokens),
        thinking = if (other.thinking.ordinal > thinking.ordinal) {
            other.thinking
        } else thinking,
        temperatureOff = temperatureOff || other.temperatureOff,
    )

    internal fun encode(): String =
        "$cacheStrip|$maxOutputTokens|${thinking.name}|${if (temperatureOff) 1 else 0}"

    companion object {
        /**
         * Shape a successful fallback proved: only what changed
         * between the first attempt and the accepted one, so a
         * field that was simply absent (no temperature captured)
         * is never latched as a proven drop.
         */
        fun fromFallback(
            initial: RequestOptions, accepted: RequestOptions,
        ): KeepalivePingShape = KeepalivePingShape(
            cacheStrip = accepted.cacheStrip.coerceIn(0, 3)
                .takeIf { it > initial.cacheStrip } ?: 0,
            maxOutputTokens = accepted.maxOutputTokens
                .takeIf { it > initial.maxOutputTokens } ?: 0,
            thinking = if (accepted.thinking != initial.thinking) {
                accepted.thinking
            } else ThinkingLevel.OFF,
            temperatureOff = initial.temperature != null &&
                accepted.temperature == null,
        )

        internal fun decode(value: String): KeepalivePingShape? {
            val parts = value.split('|')
            if (parts.size != 4) return null
            return KeepalivePingShape(
                cacheStrip = (parts[0].toIntOrNull() ?: return null).coerceIn(0, 3),
                maxOutputTokens = (parts[1].toIntOrNull() ?: return null)
                    .coerceIn(0, MAX_KEEPALIVE_PING_CORRECTED_OUTPUT_TOKENS),
                thinking = runCatching { ThinkingLevel.valueOf(parts[2]) }
                    .getOrNull() ?: return null,
                temperatureOff = parts[3] == "1",
            )
        }
    }
}

private fun keepalivePingShapeKey(model: String, api: String, baseUrl: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(
        (baseUrl.trim().trimEnd('/') + "\u0000" + api + "\u0000" + model)
            .toByteArray(Charsets.UTF_8))
    return "keepaliveShape2|" + digest.joinToString("") { "%02x".format(it) }
}

/**
 * Persisted working ping shape for model + api + baseUrl, or null.
 * Same TTL as the downgrade registry: after it, the next ping
 * re-probes the plain shape once and re-learns only if the field is
 * still rejected (the 400 itself bills nothing).
 */
internal fun rememberedKeepalivePingShape(
    model: String, api: String, baseUrl: String,
    nowMs: Long = System.currentTimeMillis(),
): KeepalivePingShape? {
    val value = CacheStateStore.getFresh(
        keepalivePingShapeKey(model, api, baseUrl),
        PromptCachePolicy.DOWNGRADE_TTL_MS, nowMs) ?: return null
    return KeepalivePingShape.decode(value)?.takeUnless { it.isEmpty() }
}

/**
 * Remember a fallback shape that just succeeded. Merged with any
 * live shape so a shallower later success never erases a deeper
 * proven drop. Strip levels additionally record into the shared
 * downgrade registry the main turn reads.
 */
internal fun rememberKeepalivePingShape(
    model: String, api: String, baseUrl: String,
    shape: KeepalivePingShape,
    nowMs: Long = System.currentTimeMillis(),
) {
    if (shape.isEmpty()) return
    val merged = rememberedKeepalivePingShape(model, api, baseUrl, nowMs)
        ?.mergedWith(shape) ?: shape
    CacheStateStore.put(
        keepalivePingShapeKey(model, api, baseUrl), merged.encode(), nowMs)
    if (merged.cacheStrip > 0 && api in setOf("chat", "responses")) {
        PromptCachePolicy.recordDowngrade(model, api, baseUrl, merged.cacheStrip)
    }
}

/** Test-only: clear every remembered ping shape. */
internal fun clearKeepalivePingShapesForTest() =
    CacheStateStore.removePrefix("keepaliveShape2|")
        .also { CacheStateStore.removePrefix("keepaliveShape|") }
