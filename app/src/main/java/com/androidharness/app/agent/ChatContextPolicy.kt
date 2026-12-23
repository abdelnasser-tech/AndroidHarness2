package com.androidharness.app.agent

/** Chat's ceiling is independent of the Code context setting. */
internal object ChatContextPolicy {
    const val LIMIT = 250_000

    fun limit(configured: Int, modelLimit: Long?, local: Boolean): Int {
        val available = if (local) configured.coerceAtLeast(1) else LIMIT
        return minOf(LIMIT.toLong(), available.toLong(), modelLimit?.takeIf { it > 0 } ?: LIMIT.toLong()).toInt()
    }

    /** Code keeps its configured context unless the server reports a smaller one. */
    fun cap(configured: Int, serverLimit: Long?): Int =
        serverLimit?.takeIf { it > 0 }?.let { minOf(configured.toLong(), it).toInt() } ?: configured

    /**
     * Smallest catalog value trusted as a context window. Some model lists
     * fill the field from max_tokens, which is often the reply limit, and a
     * 4K or 8K reply cap read as the whole window would compact every turn.
     */
    const val MIN_CATALOG_CONTEXT = 16_384L

    /**
     * The window a Code run budgets against: the configured setting, lowered
     * by what the server, the model list or an earlier rejection says the
     * model really accepts.
     */
    fun codeLimit(configured: Int, serverLimit: Long?, catalogLimit: Long?, learnedLimit: Int?): Int =
        cap(configured, listOfNotNull(
            serverLimit?.takeIf { it > 0 },
            catalogLimit?.takeIf { it >= MIN_CATALOG_CONTEXT },
            learnedLimit?.takeIf { it > 0 }?.toLong(),
        ).minOrNull())

    /**
     * The window summary chunk and output sizing budgets against: the
     * configured setting lowered by the summary model's own catalog,
     * ModelsDev, server-reported and learned limits. Never the chat ceiling:
     * a summary model with a larger window may use it.
     */
    fun summaryLimit(configured: Int, catalogLimit: Long?, modelsDevLimit: Long?,
        serverLimit: Long?, learnedLimit: Int?): Int =
        codeLimit(configured, serverLimit,
            listOfNotNull(catalogLimit, modelsDevLimit).minOrNull(), learnedLimit)

    /** The window a run budgets against, from the request's setting, the model list and any learned window. */
    fun runLimit(chat: Boolean, configured: Int, catalogLimit: Long?, learnedLimit: Int?, local: Boolean): Int =
        if (chat) minOf(configured, limit(configured, modelLimit(catalogLimit, learnedLimit), local))
        else codeLimit(configured, null, catalogLimit, learnedLimit)

    /** The model limit Chat should use: the catalog's, or a smaller one learned from a rejection. */
    fun modelLimit(catalogLimit: Long?, learnedLimit: Int?): Long? =
        listOfNotNull(catalogLimit?.takeIf { it > 0 }, learnedLimit?.takeIf { it > 0 }?.toLong()).minOrNull()

    /** Reserve room for the reply and estimation error before the context is full. */
    fun compactAt(limit: Int, output: Int): Int {
        val reserve = maxOf(limit / 20, output.coerceAtLeast(0)).coerceAtMost(limit / 2)
        return limit - reserve
    }
}

/**
 * Token estimation anchored to the provider's own last count. A chars/4
 * guess drifts badly on code, JSON tool arguments, CJK text and replayed
 * reasoning state, and a drifted estimate either compacts far too early
 * (paying a summary plus a cold prefix for nothing) or far too late.
 * Instead the last actual input_tokens anchors the estimate and only the
 * change in serialized size since that request is estimated, at a
 * chars-per-token ratio learned per provider and model from real usage.
 */
internal object ContextEstimator {
    const val DEFAULT_CHARS_PER_TOKEN = 4.0
    const val MIN_CHARS_PER_TOKEN = 0.8
    const val MAX_CHARS_PER_TOKEN = 10.0

    /** The last request the provider counted: its input tokens and the
     * serialized chars that produced them, for one provider and model. */
    data class Anchor(val key: String, val inputTokens: Int, val chars: Long, val imageTokens: Int = 0)

    fun sanitized(charsPerToken: Double?): Double =
        charsPerToken?.takeIf { it.isFinite() }?.coerceIn(MIN_CHARS_PER_TOKEN, MAX_CHARS_PER_TOKEN)
            ?: DEFAULT_CHARS_PER_TOKEN

    /**
     * Estimated input tokens for [chars] serialized chars plus a bounded
     * per-image allowance. With a matching [anchor], the provider's count
     * is the base and only the size delta since that request is estimated.
     * The result never drops below half the plain ratio estimate, so a
     * stale anchor from a since-shrunk history cannot hide a large prompt.
     */
    fun estimate(chars: Long, imageTokens: Int, charsPerToken: Double?, anchor: Anchor?, key: String): Int {
        val ratio = sanitized(charsPerToken)
        val plain = (chars.coerceAtLeast(0) / ratio).toLong() + imageTokens.coerceAtLeast(0)
        val anchored = anchor?.takeIf { it.key == key && it.inputTokens > 0 }?.let {
            it.inputTokens + ((chars - it.chars) / ratio).toLong() +
                (imageTokens - it.imageTokens).coerceAtLeast(-it.imageTokens)
        }
        val total = if (anchored == null) plain else maxOf(anchored, plain / 2)
        return total.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * One learning step from a counted request. The observed ratio blends
     * into the prior so one unusual prompt (a base64 dump, a table of
     * numbers) cannot swing the estimate; image allowance tokens are not
     * chars and come out of the denominator first.
     */
    fun learn(prior: Double?, chars: Long, inputTokens: Int, imageTokens: Int = 0): Double {
        val counted = inputTokens - imageTokens.coerceAtLeast(0)
        if (chars < 4_000 || counted < 1_000) return sanitized(prior)
        val observed = (chars.toDouble() / counted).coerceIn(MIN_CHARS_PER_TOKEN, MAX_CHARS_PER_TOKEN)
        val base = sanitized(prior)
        // A first observation counts for more than later ones.
        val weight = if (prior == null) 0.6 else 0.25
        return (base * (1 - weight) + observed * weight)
            .coerceIn(MIN_CHARS_PER_TOKEN, MAX_CHARS_PER_TOKEN)
    }

    /** Storage form for learned ratios, mirroring learned context limits:
     * one "providerId|model=ratio" entry per model. */
    fun encode(ratios: Map<String, Double>): Set<String> =
        ratios.entries.filter { it.key.isNotBlank() && it.value.isFinite() }
            .map { "${it.key}=${sanitized(it.value)}" }.toSet()

    fun decode(entries: Set<String>?): Map<String, Double> =
        entries.orEmpty().mapNotNull { entry ->
            val at = entry.lastIndexOf('=')
            if (at <= 0) null else entry.substring(at + 1).toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0 }
                ?.let { entry.substring(0, at) to sanitized(it) }
        }.toMap()

    /**
     * Chars-per-token ratio implied by an anchored estimate: the
     * serialized chars behind it over the tokens they were charged,
     * with the fixed meta allowance and per-image tokens removed
     * (neither is chars). Callers sizing a retained tail outside the
     * run loop (manual /compact) use this instead of a hardcoded
     * 4.0, which undercounted code-heavy tails by the ratio error
     * and retained well past the token budget. Falls back to the
     * default when the estimate carries no usable basis.
     */
    fun ratioFromEstimate(
        serializedChars: Long,
        totalTokens: Int,
        metaTokens: Int,
        imageTokens: Int,
    ): Double {
        val charged = totalTokens - metaTokens.coerceAtLeast(0) -
            imageTokens.coerceAtLeast(0)
        if (serializedChars <= 0 || charged <= 0) return DEFAULT_CHARS_PER_TOKEN
        return sanitized(serializedChars.toDouble() / charged)
    }

    /**
     * Images actually riding in the request. An evicted image keeps
     * its ref (stamped with the evicted length) but no bytes, so it
     * must not keep costing the per-image allowance, or eviction
     * could never relieve the estimate. Unresolved DB history has
     * refs without stamps and counts them; resolved history counts
     * the larger of present bytes and unstamped refs.
     */
    fun presentImages(message: com.androidharness.app.core.ChatMessage): Int =
        maxOf(message.imageData.size,
            message.images.count { it.evictedBase64Chars == null })

    /**
     * Wire framing per message (role/content wrappers, tool-result
     * id and name fields) in chars. Invisible per message, but a
     * retained tail of a few hundred short messages undercounted by
     * thousands of tokens without it, so the tail filled past its
     * token budget. The anchor basis uses the same count, so the
     * learned ratio stays consistent.
     */
    const val MESSAGE_FRAMING_CHARS = 64L

    /**
     * Serialized size of one message as the provider sees it: visible text,
     * tool arguments, and the opaque reasoning state replayed with it
     * (Responses reasoning items on tool calls, provider-native state
     * items). Reasoning state can be the largest part of an assistant
     * message and was previously invisible to the estimate, so chats
     * compacted late and overflowed. Image bytes are not counted here;
     * they carry a bounded token allowance instead.
     */
    fun messageChars(message: com.androidharness.app.core.ChatMessage): Long {
        var chars = MESSAGE_FRAMING_CHARS + message.text.length +
            (message.toolName?.length ?: 0) + (message.toolCallId?.length ?: 0)
        for (call in message.toolCalls) {
            chars += call.name.length + call.argumentsJson.length
            for (item in call.responseReasoning) chars += item.toString().length
        }
        message.generation.state?.items?.forEach { chars += it.toString().length }
        return chars
    }
}
