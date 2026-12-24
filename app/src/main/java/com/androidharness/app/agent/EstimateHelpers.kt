package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Silent-write/empty-answer checks, context estimation, question-option
 * extraction, and memory-query helpers, extracted verbatim from
 * AgentEngine. Estimate math is unchanged: it feeds compaction economics,
 * so numbers here are pinned by tests.
 */
internal object EstimateHelpers {

    /** Marks [key] as a buffered model when a round went silent after thinking, as a held-back write does. */
    suspend fun markSilentWrite(key: String, text: CharSequence, thinking: CharSequence, failure: String?, tools: List<com.androidharness.app.llm.ToolSchema>, markBufferedToolCalls: suspend (String) -> Unit) {
        if (text.isNotBlank() || thinking.isBlank() || tools.none { it.name == "write_file" }) return
        if (failure != null && !StreamRetrier.isStallFailure(failure)) return
        runCatching { markBufferedToolCalls(key) }
    }

    /**
     * Explanation for a run that ended with no visible answer text; null when
     * the stop looks normal. An answer WITH text is always normal, regardless
     * of how much reasoning accompanied it.
     */
    fun emptyAnswerReason(text: String, thinking: String?, finishReason: String?, reasoningTokens: Int? = null): String? {
        if (text.isNotBlank()) return null
        val cutOff = finishReason?.lowercase() in setOf("length", "max_tokens", "max_output_tokens")
        val reasoned = !thinking.isNullOrBlank() || (reasoningTokens ?: 0) > 0
        return when {
            reasoned && cutOff ->
                "Model reached the output limit while reasoning. Increase the output limit or lower thinking, then retry."
            reasoned ->
                "Model stopped after reasoning without producing an answer."
            cutOff -> "Model hit the token limit before producing output."
            else -> "Model returned no output at all: the model may be down, rate-limited, or incompatible."
        }
    }

    fun estimateContext(
        history: List<ChatMessage>,
        systemPrompt: String,
        tools: List<com.androidharness.app.llm.ToolSchema>,
        withBreakdown: Boolean = false,
        charsPerToken: Double? = null,
        anchor: ContextEstimator.Anchor? = null,
        anchorKey: String = "",
    ): ContextEstimate {
        // Serialized size as sent, reasoning state included; see
        // ContextEstimator.messageChars. The total is anchored to the
        // provider's last counted input when one matches this model, and
        // otherwise uses the learned chars-per-token ratio.
        val messagesChars = history.sumOf { ContextEstimator.messageChars(it) }
        // Bounded per-image allowance so image-heavy chats compact on time;
        // actual vision token cost varies by provider and resolution.
        val imageTokens = history.sumOf { ContextEstimator.presentImages(it) } *
            AgentEngine.IMAGE_ESTIMATE_TOKENS
        val toolsChars = tools.sumOf { it.wireChars.toLong() }
        val systemChars = systemPrompt.length.toLong()
        val serializedChars = messagesChars + toolsChars + systemChars
        val ratio = ContextEstimator.sanitized(charsPerToken)
        val total = ContextEstimator.estimate(
            serializedChars, imageTokens, ratio, anchor, anchorKey) + 256
        // Split the anchored total across the groups in proportion to
        // their serialized size, so the panel groups still add up.
        fun share(chars: Long): Int = if (serializedChars <= 0) 0
            else ((total - 256).coerceAtLeast(0).toLong() * chars / serializedChars).toInt()
        return ContextEstimate(
            messagesTokens = share(messagesChars),
            systemTokens = share(systemChars),
            toolsTokens = share(toolsChars),
            serializedChars = serializedChars,
            imageTokens = imageTokens,
            breakdown = if (withBreakdown) ContextBreakdown.of(history, systemPrompt, tools) else null,
        )
    }

    private val OPTION_BULLET = Regex("""^\s*(?:[-*•‣–]|\d{1,2}[.)])\s+(.+)$""")

    /**
     * Splits a trailing markdown bullet/numbered list off the question text:
     * returns the trimmed question and the extracted option labels. Only
     * fires when at least two consecutive trailing lines are bullets.
     */
    fun extractOptionsFromQuestion(question: String): Pair<String, List<String>> {
        val lines = question.trimEnd().lines()
        val opts = ArrayList<String>()
        var i = lines.lastIndex
        while (i >= 0) {
            val match = OPTION_BULLET.matchEntire(lines[i]) ?: break
            val text = match.groupValues[1].trim()
            if (text.isEmpty()) break
            opts.add(0, text)
            i--
        }
        if (opts.size < 2) return question to emptyList()
        return lines.take(i + 1).joinToString("\n").trimEnd() to opts.take(8)
    }

    fun estimateMemoryChars(sessionId: String?, memoryBudgets: Map<String, Int>): Int =
        sessionId?.let { memoryBudgets[it] } ?: com.androidharness.app.data.MemoryPrompt.MAX_CHARS

    fun recentMemoryQuery(history: List<ChatMessage>): String = history.filter { it.role == Role.USER }
        .takeLast(3).joinToString("\n") { it.text.take(2_000) }
}
