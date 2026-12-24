package com.androidharness.app.llm

/**
 * Provider content-policy blocks: all three Meta signals plus the
 * escalation (non-streamed HTTP 400 `content_policy_violation`,
 * streamed Responses refusal part, streamed Chat
 * `finish_reason=content_filter`, HTTP 403 `user_blocked` after
 * repeated violations), Anthropic `stop_reason=refusal`, and Gemini
 * `finishReason=SAFETY`/`RECITATION` / `promptFeedback.blockReason`.
 *
 * A policy block is never retryable as-is. Resending the identical
 * payload bills the full (mostly uncached) input again and, worse,
 * repeated violations can restrict the API key. Every retry layer
 * (strip loop, key rotation, fallback hop, stream retrier, paused
 * card resume) must treat these as terminal and offer recovery that
 * changes the history instead: drop/edit the triggering tool result,
 * compact (compaction bisects and omits filtered segments), or
 * switch model/provider.
 */
internal object PolicyBlock {

    /** Error codes that mean "the prompt itself was filtered". */
    private val POLICY_CODES = setOf(
        "content_policy_violation", "content_filter", "content_filtered",
        "content_filter_error", "policy_violation", "safety_filter",
        "invalid_prompt", "prompt_invalid",
    )

    private fun norm(code: String?): String =
        code.orEmpty().lowercase().replace('-', '_').replace(' ', '_')

    /** True for a policy/filter error code, whatever the HTTP status. */
    fun isPolicyCode(errorCode: String?): Boolean {
        val code = norm(errorCode)
        return code in POLICY_CODES || "content_policy" in code || "content_filter" in code
    }

    /** True for Meta's key-restriction escalation (HTTP 403). */
    fun isUserBlockedCode(errorCode: String?): Boolean = norm(errorCode) == "user_blocked"

    /**
     * Text-level detection for layers that only kept the message
     * (stream retrier, paused card, compaction). Matches the codes
     * and the plain-language wording this app itself surfaces, so a
     * stored reason is still recognized after a restart.
     */
    fun isPolicyText(message: String?, errorCode: String? = null): Boolean {
        if (isPolicyCode(errorCode) || isUserBlockedCode(errorCode)) return true
        val text = message.orEmpty().lowercase()
        return "content_policy_violation" in text ||
            "content_filter" in text ||
            "user_blocked" in text ||
            "filtered this prompt under its content policy" in text ||
            "content management policy" in text ||
            "api key has been restricted" in text ||
            "stop_reason=refusal" in text ||
            "finishreason=safety" in text ||
            "finishreason=recitation" in text ||
            "finishreason=image_recitation" in text ||
            "blockreason=safety" in text
    }

    /**
     * Anthropic streamed refusal: HTTP 200, `message_delta` carries
     * `stop_reason: "refusal"` (and `stop_details` with an optional
     * explanation). Same terminal treatment as a Meta refusal part:
     * resending the identical history just bills it again.
     */
    fun anthropicRefusalFailure(stopReason: String?, detail: String? = null): StreamEvent.Failure? =
        if (norm(stopReason) == "refusal") streamedFailure("stop_reason=refusal", detail) else null

    /**
     * Gemini safety verdicts: candidate `finishReason` or prompt-level
     * `promptFeedback.blockReason`. SAFETY, RECITATION (output flagged
     * as reciting a source, e.g. copyrighted text) and their policy
     * siblings are verdicts on this exact payload, never transient:
     * resending it unchanged re-bills the full input and the model
     * stops at the same place. OTHER / UNSPECIFIED / LANGUAGE /
     * MALFORMED_FUNCTION_CALL stay ordinary finishes. [detail] is
     * Gemini's `blockReasonMessage` when it sent one.
     */
    fun geminiSafetyFailure(
        finishReason: String?,
        blockReason: String? = null,
        detail: String? = null,
    ): StreamEvent.Failure? {
        val policy = setOf(
            "safety", "image_safety", "prohibited_content",
            "image_prohibited_content", "blocklist", "spii", "jailbreak",
            "recitation", "image_recitation", "model_armor",
        )
        val finish = norm(finishReason)
        val block = norm(blockReason)
        return when {
            block in policy -> streamedFailure("blockReason=${block.uppercase()}", detail)
            finish in policy -> streamedFailure("finishReason=${finish.uppercase()}", detail)
            else -> null
        }
    }

    /** Any policy block, including the 403 escalation. */
    fun isBlock(failure: StreamEvent.Failure): Boolean =
        isUserBlocked(failure) ||
            (failure.code == 400 && isContentPolicyRejection(failure)) ||
            isPolicyCode(failure.errorCode)

    /** HTTP 403 `user_blocked`: the key, not just this prompt, is restricted. */
    fun isUserBlocked(failure: StreamEvent.Failure): Boolean =
        isUserBlockedCode(failure.errorCode) ||
            (failure.code == 403 && "user_blocked" in failure.message.lowercase())

    private const val RECOVERY =
        "Do not resend it unchanged: repeated violations can restrict " +
            "the API key. Drop or edit the last tool result, compact " +
            "the chat, or switch model/provider."

    /**
     * Terminal failure for a streamed policy signal (refusal part or
     * content_filter finish). [detail] is the provider's refusal text
     * when it sent one. No HTTP status: the stream itself was 200.
     */
    fun streamedFailure(signal: String, detail: String? = null): StreamEvent.Failure {
        val refusal = detail?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { " Provider said: ${it.take(300)}" }.orEmpty()
        return StreamEvent.Failure(
            message = "The provider filtered this prompt under its content policy " +
                "($signal; code: content_policy_violation).$refusal " +
                "The trigger is often recent tool output or earlier history " +
                "rather than your latest message. $RECOVERY",
            code = null,
            errorCode = "content_policy_violation",
            retryable = false,
        )
    }

    /** Plain-language replacement for a raw 403 `user_blocked`. */
    fun userBlockedFailure(failure: StreamEvent.Failure): StreamEvent.Failure =
        failure.copy(
            message = "The provider restricted this API key after repeated " +
                "content-policy violations (HTTP 403; code: user_blocked). " +
                "Retrying, including with another saved key, will not help " +
                "and can make the restriction worse. Wait for the " +
                "restriction to lift or contact the provider; meanwhile " +
                "compact the chat or switch model/provider before sending " +
                "anything else from this history.",
            errorCode = "user_blocked",
            retryable = false,
        )

    /** Recovery sentence shared by the 400 wording in PromptCachePolicy. */
    fun recoveryText(): String = RECOVERY
}
