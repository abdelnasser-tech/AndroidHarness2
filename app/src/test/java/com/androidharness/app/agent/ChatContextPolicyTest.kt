package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatContextPolicyTest {
    @Test fun `chat ceiling ignores the code setting and respects smaller models`() {
        assertEquals(250_000, ChatContextPolicy.limit(64_000, null, false))
        assertEquals(250_000, ChatContextPolicy.limit(1_000_000, 500_000, false))
        assertEquals(128_000, ChatContextPolicy.limit(1_000_000, 128_000, false))
        assertEquals(32_768, ChatContextPolicy.limit(32_768, null, true))
    }

    @Test fun `compaction reserves space for the reply`() {
        assertEquals(237_500, ChatContextPolicy.compactAt(250_000, 2_000))
        assertEquals(218_000, ChatContextPolicy.compactAt(250_000, 32_000))
    }
    @Test fun `code context shrinks to what the server reports and never grows`() {
        assertEquals(16_384, ChatContextPolicy.cap(1_000_000, 16_384))
        assertEquals(131_072, ChatContextPolicy.cap(131_072, 262_144))
        assertEquals(131_072, ChatContextPolicy.cap(131_072, null))
        assertEquals(131_072, ChatContextPolicy.cap(131_072, 0))
    }

    @Test fun `code context follows the model list and a learned window`() {
        assertEquals(198_000, ChatContextPolicy.codeLimit(1_000_000, null, 198_000, null))
        assertEquals(197_488, ChatContextPolicy.codeLimit(1_000_000, null, 1_048_576, 197_488))
        assertEquals(64_000, ChatContextPolicy.codeLimit(64_000, null, 198_000, null))
        assertEquals(32_768, ChatContextPolicy.codeLimit(1_000_000, 32_768, 198_000, 197_488))
        assertEquals(1_000_000, ChatContextPolicy.codeLimit(1_000_000, null, null, null))
    }

    @Test fun `a reply cap in the model list is not taken as the window`() {
        assertEquals(1_000_000, ChatContextPolicy.codeLimit(1_000_000, null, 8_192, null))
    }

    @Test fun `summary sizing follows the summary model, not the chat ceiling`() {
        // Configured 1M, summary model catalog 128k: chunks size to 128k.
        assertEquals(128_000, ChatContextPolicy.summaryLimit(1_000_000, 128_000, null, null, null))
        // ModelsDev smaller than the provider catalog wins.
        assertEquals(64_000, ChatContextPolicy.summaryLimit(1_000_000, 128_000, 64_000, null, null))
        // Server-reported and learned windows lower it further.
        assertEquals(32_768, ChatContextPolicy.summaryLimit(1_000_000, 128_000, 64_000, 32_768, null))
        assertEquals(48_000, ChatContextPolicy.summaryLimit(1_000_000, null, null, null, 48_000))
        // Nothing known: the configured setting, uncapped by the 250k chat ceiling.
        assertEquals(1_000_000, ChatContextPolicy.summaryLimit(1_000_000, null, null, null, null))
        // A reply cap in a catalog is not a window.
        assertEquals(1_000_000, ChatContextPolicy.summaryLimit(1_000_000, 8_192, null, null, null))
    }

    @Test fun `chat takes the smaller of the listed and learned windows`() {
        assertEquals(197_488L, ChatContextPolicy.modelLimit(1_048_576, 197_488))
        assertEquals(128_000L, ChatContextPolicy.modelLimit(128_000, null))
        assertEquals(null, ChatContextPolicy.modelLimit(null, null))
    }

    @Test fun `estimate anchors to the last counted input`() {
        val anchor = ContextEstimator.Anchor("p|m", inputTokens = 50_000, chars = 150_000)
        // Same size as the counted request: the provider count wins over
        // the chars/4 guess of 37,500.
        assertEquals(50_000, ContextEstimator.estimate(150_000, 0, 4.0, anchor, "p|m"))
        // Growth since the anchor is estimated at the learned ratio.
        assertEquals(60_000, ContextEstimator.estimate(190_000, 0, 4.0, anchor, "p|m"))
        // A different model does not inherit the anchor.
        assertEquals(37_500, ContextEstimator.estimate(150_000, 0, 4.0, anchor, "p|other"))
        // A stale anchor cannot hide a much larger prompt.
        assertTrue(ContextEstimator.estimate(1_500_000, 0, 4.0, anchor, "p|m") >= 187_500)
    }

    @Test fun `chars per token is learned and persisted in storage form`() {
        // 300k chars counted as 100k tokens observes 3.0 chars per token.
        val learned = ContextEstimator.learn(null, 300_000, 100_000)
        assertTrue(learned in 3.3..3.5)
        val again = ContextEstimator.learn(learned, 300_000, 100_000)
        assertTrue(again < learned && again > 3.0)
        // Tiny samples do not move the ratio.
        assertEquals(4.0, ContextEstimator.learn(null, 100, 10), 0.001)
        val ratios = mapOf("openrouter|google/gemini=x" to 3.25, "p|m" to 4.5)
        assertEquals(ratios, ContextEstimator.decode(ContextEstimator.encode(ratios)))
        assertEquals(emptyMap<String, Double>(),
            ContextEstimator.decode(setOf("broken", "=5", "k=abc")))
    }

    @Test fun `reasoning state bytes count toward the estimate`() {
        val plain = com.androidharness.app.core.ChatMessage(
            role = com.androidharness.app.core.Role.ASSISTANT, text = "answer")
        val withState = plain.copy(
            toolCalls = listOf(com.androidharness.app.core.ToolCallData(
                "a", "shell", "{}", responseReasoning = listOf(
                    kotlinx.serialization.json.buildJsonObject {
                        put("blob", kotlinx.serialization.json.JsonPrimitive("x".repeat(4_000)))
                    }))),
            generation = com.androidharness.app.core.GenerationMetadata(
                state = com.androidharness.app.core.ProviderMessageState(
                    "p", "hash", "m", "responses",
                    listOf(kotlinx.serialization.json.buildJsonObject {
                        put("blob", kotlinx.serialization.json.JsonPrimitive("y".repeat(8_000)))
                    }))))
        assertTrue(ContextEstimator.messageChars(withState) >
            ContextEstimator.messageChars(plain) + 12_000)
    }

    @Test fun `message chars count wire framing and tool identity`() {
        // A tail of a few hundred short messages undercounted by
        // thousands of tokens when framing was invisible.
        val short = com.androidharness.app.core.ChatMessage(
            role = com.androidharness.app.core.Role.USER, text = "ok")
        assertEquals(ContextEstimator.MESSAGE_FRAMING_CHARS + 2,
            ContextEstimator.messageChars(short))
        val result = com.androidharness.app.core.ChatMessage(
            role = com.androidharness.app.core.Role.TOOL, text = "done",
            toolName = "shell", toolCallId = "call_123")
        assertEquals(ContextEstimator.MESSAGE_FRAMING_CHARS + 4 + 5 + 8,
            ContextEstimator.messageChars(result))
    }

    @Test fun `ratio from estimate recovers the learned ratio`() {
        // 250K serialized chars charged 100K tokens plus meta and
        // image allowances: the ratio is 2.5, not the hardcoded 4.0
        // manual compaction used to size its retained tail.
        assertEquals(2.5, ContextEstimator.ratioFromEstimate(
            serializedChars = 250_000, totalTokens = 100_000 + 256 + 2_048,
            metaTokens = 256, imageTokens = 2_048), 0.001)
        // No usable basis falls back to the default.
        assertEquals(ContextEstimator.DEFAULT_CHARS_PER_TOKEN,
            ContextEstimator.ratioFromEstimate(0, 100_000, 256, 0), 0.001)
        assertEquals(ContextEstimator.DEFAULT_CHARS_PER_TOKEN,
            ContextEstimator.ratioFromEstimate(250_000, 256, 256, 0), 0.001)
        // Wild ratios clamp to the sanitized range.
        assertEquals(ContextEstimator.MAX_CHARS_PER_TOKEN,
            ContextEstimator.ratioFromEstimate(10_000_000, 1_000, 0, 0), 0.001)
    }
}
