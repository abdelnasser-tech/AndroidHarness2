package com.androidharness.app.llm

import com.androidharness.app.agent.RetryPolicy
import com.androidharness.app.agent.StreamRetrier
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.ui.chat.PausedReason
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * All three Meta policy signals plus 403 user_blocked: exactly one
 * attempt, no key rotation, no fallback hop, no auto-continue, and
 * partial tool calls never execute.
 */
class PolicyBlockTest {
    private val json = ProviderFactory.json
    private val chat = OpenAiCompatProvider(okhttp3.OkHttpClient(), json)
    private val responses = OpenAiResponsesProvider(okhttp3.OkHttpClient(), json)

    private fun el(payload: String) = json.parseToJsonElement(payload)

    @Test fun `chat content_filter finish is terminal failure and drops tool calls`() {
        val acc = linkedMapOf<String, Triple<StringBuilder, StringBuilder, StringBuilder>>()
        val indexToId = mutableMapOf<Int, String>()
        chat.parseChunk(el(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"shell","arguments":"{}"}}]}}]}""",
        ), acc, indexToId)
        val events = chat.parseChunk(el(
            """{"usage":{"prompt_tokens":100,"completion_tokens":0},"choices":[{"delta":{},"finish_reason":"content_filter"}]}""",
        ), acc, indexToId)
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals("content_policy_violation", failure.errorCode)
        assertEquals(false, failure.retryable)
        assertTrue("Do not resend it unchanged" in failure.message)
        assertTrue(events.none { it is StreamEvent.Done })
        assertTrue(events.none { it is StreamEvent.ToolCallReady || it is StreamEvent.ToolCallBatch })
        // Usage still surfaces for cost accounting.
        assertEquals(100, events.filterIsInstance<StreamEvent.Usage>().single().inputTokens)
        assertTrue(acc.isEmpty())
    }

    @Test fun `chat refusal field is terminal failure`() {
        val events = chat.parseChunk(el(
            """{"choices":[{"delta":{"refusal":"I can't help with that."},"finish_reason":"stop"}]}""",
        ), linkedMapOf())
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals(false, failure.retryable)
        assertTrue("streamed refusal" in failure.message)
        assertTrue(events.none { it is StreamEvent.Done })
    }

    @Test fun `responses refusal delta fails once and clears tool calls`() {
        val acc = linkedMapOf("item1" to Triple("call1", "shell", StringBuilder("{}")))
        val textStreamed = mutableMapOf<String, StringBuilder>()
        val first = responses.parseEvent(el(
            """{"type":"response.refusal.delta","item_id":"m1","content_index":0,"delta":"I can't"}""",
        ), acc, mutableMapOf(), textStreamed)
        val second = responses.parseEvent(el(
            """{"type":"response.refusal.done","item_id":"m1","content_index":0,"refusal":"I can't help."}""",
        ), acc, mutableMapOf(), textStreamed)
        assertEquals(1, first.filterIsInstance<StreamEvent.Failure>().size)
        assertEquals(false, first.filterIsInstance<StreamEvent.Failure>().single().retryable)
        assertTrue(second.none { it is StreamEvent.Failure })
        assertTrue(acc.isEmpty())
    }

    @Test fun `responses completed refusal part and incomplete content_filter fail without tools`() {
        val acc = linkedMapOf("item1" to Triple("call1", "shell", StringBuilder("{}")))
        val events = responses.parseEvent(el(
            """{"type":"response.completed","response":{"output":[{"type":"message","id":"m1","content":[{"type":"refusal","refusal":"No."}]}],"usage":{"input_tokens":50,"output_tokens":2}}}""",
        ), acc)
        assertEquals(1, events.filterIsInstance<StreamEvent.Failure>().size)
        assertTrue(events.none { it is StreamEvent.Done })
        assertTrue(events.none { it is StreamEvent.ToolCallReady || it is StreamEvent.ToolCallBatch })
        assertTrue(acc.isEmpty())

        val incomplete = responses.parseEvent(el(
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"content_filter"},"usage":{"input_tokens":50,"output_tokens":0}}}""",
        ), linkedMapOf())
        assertEquals(1, incomplete.filterIsInstance<StreamEvent.Failure>().size)
        assertTrue(incomplete.none { it is StreamEvent.Done })
    }

    @Test fun `user_blocked never rotates keys and surfaces plain language`() = runBlocking {
        val keys = mutableListOf<String>()
        val delegate = object : LlmProvider {
            override fun streamChat(
                config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions,
            ) = flow {
                keys += apiKey
                emit(StreamEvent.Failure(
                    """{"error":{"code":"user_blocked","message":"blocked"}}""",
                    403, errorCode = "user_blocked"))
            }
        }
        val pool = ProviderKeyPool(listOf(
            ProviderApiKey("a", value = "alpha-key"),
            ProviderApiKey("b", value = "beta-key")), rotate = true)
        val rotating = RotatingKeyProvider(delegate, { pool })
        val config = ProviderConfig(
            "pool-${System.nanoTime()}", "Fixture", ProviderType.OPENAI_COMPAT,
            "https://api.meta.ai/v1", "muse-ember-1.1")
        val events = rotating.streamChat(
            config, "ignored", "sys", emptyList(), emptyList(),
            RequestOptions(cacheKey = "policy-session")).toList()
        // One attempt only: the second key never sees the payload.
        assertEquals(1, keys.size)
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals(403, failure.code)
        assertEquals("user_blocked", failure.errorCode)
        assertEquals(false, failure.retryable)
        assertTrue("restricted this API key" in failure.message)
        assertTrue(events.none { it is StreamEvent.Retrying })
    }

    @Test fun `policy block is not retryable key scoped or fallback eligible`() {
        // Even wrapped in transient wording and a retryable status.
        assertFalse(RetryPolicy.isRetryable(
            null, "content_policy_violation: try again later", 503))
        assertFalse(RetryPolicy.isRetryable(null, "user_blocked", 403))
        assertFalse(RetryPolicy.keyScopedFault(403, "user_blocked"))
        assertFalse(RetryPolicy.keyScopedFault(400, "content_policy_violation"))
        assertEquals(FallbackFailureKind.TERMINAL, fallbackFailureKind(
            StreamEvent.Failure("filtered", 400, errorCode = "content_policy_violation")))
        assertEquals(FallbackFailureKind.TERMINAL, fallbackFailureKind(
            StreamEvent.Failure("blocked", 403, errorCode = "user_blocked")))
        // Safety-screening outage stays transient: it is not a verdict.
        assertTrue(RetryPolicy.isRetryable(
            null, "Content safety screening is temporarily unavailable", 503))
    }

    @Test fun `stream retrier makes one attempt and marks policy unrecoverable`() = runBlocking {
        var requests = 0
        var recoverable: Boolean? = null
        val failure = PolicyBlock.streamedFailure("finish_reason=content_filter")
        val result = StreamRetrier.run(
            streamFor = { requests++; flowOf(failure) },
            onAttemptStart = {}, hasOutput = { false }, handleEvent = {},
            retryReason = { it },
            emitEvent = { error("policy block must not retry") },
            onTerminalFailure = { recoverable = it },
        )
        assertEquals(failure.message, result)
        assertEquals(1, requests)
        assertEquals(false, recoverable)
    }

    @Test fun `paused card recognizes stored policy reasons`() {
        assertTrue(PausedReason.isPolicyBlock(
            "The provider filtered this prompt under its content policy (HTTP 400; " +
                "code: content_policy_violation). Do not resend it unchanged"))
        assertTrue(PausedReason.isPolicyBlock("HTTP 403 user_blocked"))
        assertFalse(PausedReason.isPolicyBlock("Stream stalled - no data received"))
        assertFalse(PausedReason.isPolicyBlock(null))
    }
}
