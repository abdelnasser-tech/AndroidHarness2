package com.androidharness.app.agent

import com.androidharness.app.core.*
import com.androidharness.app.llm.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class HistoryCompactorTest {
    private val config = ProviderConfig("test", "Fixture", ProviderType.OPENAI_COMPAT, "http://127.0.0.1/v1", "model")
    private val history = listOf(ChatMessage(role = Role.USER, text = "goal " + "x".repeat(70_000)),
        ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(ToolCallData("a", "shell", "{\"command\":\"pwd\"}"))),
        ChatMessage(role = Role.TOOL, toolCallId = "a", toolName = "shell", text = "/workspace/keep-me"))
    private fun provider(reply: (List<ChatMessage>) -> Flow<StreamEvent>) = object : LlmProvider {
        override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
            messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
            assertTrue(tools.isEmpty()); assertEquals(ThinkingLevel.OFF, options.thinking)
            assertEquals(Role.USER, messages.single().role); assertTrue(messages.single().toolCalls.isEmpty())
            assertTrue(messages.single().imageData.isEmpty()); return reply(messages)
        }
    }
    private suspend fun compact(p: LlmProvider, history: List<ChatMessage> = this.history, timeout: Long = 1000) =
        HistoryCompactor.summarize(p, config, "key", history, 32_000, "sid", stallTimeoutMs = timeout)

    @Test fun `large transcript splits then merges preserving tool outcomes`() = runBlocking {
        val inputs = mutableListOf<String>()
        val result = compact(provider { messages ->
            val text = messages.single().text; inputs += text
            flowOf(StreamEvent.TextDelta(if (text.contains("keep-me")) "Keep /workspace/keep-me" else "Keep goal"), StreamEvent.Done("stop"))
        })
        assertTrue(inputs.size >= 3)
        // Chunk size scales with the summary window: at 32k context with a
        // 4000 token reply budget it is far larger than the old fixed cap.
        assertTrue(inputs.all { it.length <= HistoryCompactor.chunkChars(32_000, 4_000, 3.0) })
        assertTrue(inputs.any { it.contains("Tool call shell") && it.contains("/workspace/keep-me") })
        assertTrue(result.contains("/workspace/keep-me"))
    }

    @Test fun `summary budget leaves room for models that reason anyway`() = runBlocking {
        val budgets = mutableListOf<Int>()
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                budgets += options.maxOutputTokens
                return flowOf(StreamEvent.TextDelta("Keep goal"), StreamEvent.Done("stop"))
            }
        }
        HistoryCompactor.summarize(p, config, "key", history.take(1).map { it.copy(text = "goal") }, 262_144, "sid")
        assertEquals(listOf(HistoryCompactor.MAX_SUMMARY_TOKENS), budgets)
        budgets.clear()
        HistoryCompactor.summarize(p, config, "key", history.take(1).map { it.copy(text = "goal") }, 16_384, "sid")
        assertEquals(listOf(2_048), budgets)
    }

    @Test fun `a server that rejects the thinking dial gets one plain retry`() = runBlocking {
        val attempts = mutableListOf<Boolean>()
        var first = true
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                attempts += options.forceThinkingOff
                if (first) { first = false; return flowOf(StreamEvent.Failure("bad request", code = 400)) }
                return flowOf(StreamEvent.TextDelta("Keep goal"), StreamEvent.Done("stop"))
            }
        }
        HistoryCompactor.summarize(p, config, "key", history.take(1).map { it.copy(text = "goal") }, 262_144, "sid")
        assertEquals(listOf(true, false), attempts)
    }

    @Test fun `a failure the dial did not cause is not retried around`() {
        var calls = 0
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                calls += 1
                return flowOf(StreamEvent.Failure("unauthorized", code = 401))
            }
        }
        assertThrows(Exception::class.java) {
            runBlocking { HistoryCompactor.summarize(p, config, "key", history.take(1).map { it.copy(text = "goal") }, 262_144, "sid") }
        }
        assertEquals(1, calls)
    }

    @Test fun `a rejected thinking dial is dropped for the rest of the chat`() = runBlocking {
        val attempts = mutableListOf<Boolean>()
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                attempts += options.forceThinkingOff
                if (options.forceThinkingOff) return flowOf(StreamEvent.Failure("unknown field chat_template_kwargs", code = 400))
                return flowOf(StreamEvent.TextDelta("Keep goal"), StreamEvent.Done("stop"))
            }
        }
        HistoryCompactor.summarize(p, config, "key", history, 32_000, "sid")
        assertTrue(attempts.size > 3)
        assertEquals(listOf(true, false), attempts.take(2))
        assertTrue(attempts.drop(1).none { it })
    }

    @Test fun `a remote 400 is not retried because the dial never went there`() = runBlocking {
        var calls = 0
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                calls += 1
                return flowOf(StreamEvent.Failure("context length exceeded", code = 400))
            }
        }
        val remote = config.copy(baseUrl = "https://api.example.com/v1")
        val e = runCatching {
            HistoryCompactor.summarize(p, remote, "key", history.take(1).map { it.copy(text = "goal") }, 262_144, "sid")
        }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("HTTP 400"))
        assertEquals(1, calls)
    }

    @Test fun `chunking never drops oversized text or arguments`() {
        val transcript = HistoryCompactor.transcriptChunks(history, 99).toList()
        assertTrue(transcript.all { it.length <= 99 })
        assertEquals(70_000, transcript.joinToString("").count { it == 'x' })
        assertTrue(transcript.joinToString("").contains("{\"command\":\"pwd\"}"))
    }

    @Test fun `chunk boundaries preserve emoji surrogate pairs`() {
        val message = ChatMessage(role = Role.USER, text = "😀".repeat(100))
        val chunks = HistoryCompactor.transcriptChunks(listOf(message), 99).toList()
        assertTrue(chunks.all { it.length <= 99 && !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
        assertTrue(chunks.joinToString("").contains(message.text))
    }

    @Test fun `partial stream failure never returns a summary`() = runBlocking {
        val e = runCatching { compact(provider { flowOf(StreamEvent.TextDelta("partial"), StreamEvent.Failure("invalid request", 422)) }) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("422")); assertTrue(e?.message.orEmpty().contains("invalid request"))
    }

    @Test fun `nested batch failure discards text`() = runBlocking {
        val e = runCatching { compact(provider { flowOf(StreamEvent.Batch(listOf(StreamEvent.TextDelta("partial"), StreamEvent.Failure("denied", 402)))) }) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("402"))
    }

    @Test fun `abruptly closed summary fails but budget cut omits at minimum size`() = runBlocking {
        assertTrue(runCatching {
            compact(provider { flowOf(StreamEvent.TextDelta("partial")) })
        }.isFailure)
        // A budget cut splits down to minimum size, then omits those segments
        // with an explicit note instead of failing the whole compaction.
        val result = compact(provider {
            flowOf(StreamEvent.TextDelta("partial"), StreamEvent.Done("MAX_TOKENS"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "x".repeat(4_000))))
        assertTrue(result.contains("incomplete summary"))
    }

    @Test fun `empty summary splits then omits instead of failing compaction`() = runBlocking {
        var calls = 0
        val result = compact(provider { messages ->
            calls++
            if (messages.single().text.length > 2_000) flowOf(StreamEvent.Done("stop"))
            else flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "goal " + "x".repeat(8_000))))
        assertTrue(result.contains("summary"))
        assertTrue(calls <= HistoryCompactor.MAX_REQUESTS)
        val omitted = compact(provider { flowOf(StreamEvent.Done("stop")) },
            history = listOf(ChatMessage(role = Role.USER, text = "small")))
        assertTrue(omitted.contains("empty summary"))
    }

    @Test fun `incomplete max_output_tokens splits like a budget cut`() = runBlocking {
        val result = compact(provider { messages ->
            if (messages.single().text.length > 2_000)
                flowOf(StreamEvent.Done("max_output_tokens"))
            else flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "goal " + "x".repeat(8_000))))
        assertTrue(result.contains("summary"))
    }

    @Test fun `stalled stream with partial output exits and cancellation propagates`() = runBlocking {
        val p = provider { flow { emit(StreamEvent.TextDelta("partial")); awaitCancellation() } }
        assertTrue(runCatching { compact(p, timeout = 20) }.exceptionOrNull()?.message.orEmpty().contains("stalled", true))
        val started = CompletableDeferred<Unit>()
        val job = async { compact(provider { flow { started.complete(Unit); awaitCancellation() } }) }
        started.await(); job.cancelAndJoin(); assertTrue(job.isCancelled)
    }

    @Test fun `model changes and usage apply to subsequent chunks`() = runBlocking {
        var calls = 0
        val switched = config.copy(id = "other", model = "other-model")
        val configs = mutableListOf<ProviderConfig>()
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String, messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                configs += config
                return flow { if (calls++ == 0) emit(StreamEvent.ProviderChanged(switched, "Switched"))
                    emit(StreamEvent.TextDelta("summary")); emit(StreamEvent.Usage(12, 3)); emit(StreamEvent.Done("stop")) }
            }
        }
        val usageModels = mutableListOf<String>()
        HistoryCompactor.summarize(p, config, "key", history, 32000, "sid", event = { e, cfg -> if (e is StreamEvent.Usage) usageModels += cfg.model })
        assertTrue(configs.drop(1).all { it == switched }); assertTrue(usageModels.all { it == switched.model })
    }

    @Test fun `a summary cut by the reply budget splits the input and retries`() = runBlocking {
        val inputs = mutableListOf<String>()
        val result = compact(provider { messages ->
            val text = messages.single().text
            inputs += text
            if (text.length > 4_000) flowOf(StreamEvent.TextDelta("partial"), StreamEvent.Done("length"))
            else flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "goal " + "x".repeat(12_000))))
        assertTrue(result.isNotEmpty())
        assertTrue(inputs.count { it.length > 4_000 } >= 2)
        assertTrue(inputs.any { it.length <= 4_000 })
    }

    @Test fun `a chunk too small to split omits the cut segment instead of failing`() = runBlocking {
        for (reason in listOf("length", "max_tokens", "incomplete")) {
            val result = compact(provider {
                flowOf(StreamEvent.TextDelta("partial"), StreamEvent.Done(reason))
            }, history = listOf(ChatMessage(role = Role.USER, text = "x".repeat(1_000))))
            assertTrue(reason, result.contains("omitted because the provider"))
            assertTrue(reason, result.contains("incomplete summary"))
        }
    }

    @Test fun `content filter splits to isolate then omits only the filtered segment`() = runBlocking {
        var calls = 0
        val result = compact(provider { messages ->
            calls++
            val text = messages.single().text
            when {
                text.contains("FILTERME") -> flowOf(StreamEvent.Done("content_filter"))
                text.contains("omitted because") -> flowOf(
                    StreamEvent.TextDelta("summary [segment omitted because the provider content filter rejected it]"),
                    StreamEvent.Done("stop"))
                else -> flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
            }
        }, history = listOf(ChatMessage(role = Role.USER,
            text = "goal " + "x".repeat(6_000) + " FILTERME " + "y".repeat(6_000))))
        assertTrue(result.contains("omitted because the provider"))
        assertTrue(calls <= HistoryCompactor.MAX_REQUESTS)
    }

    @Test fun `content filter on a small chunk omits instead of failing compaction`() = runBlocking {
        val result = compact(provider {
            flowOf(StreamEvent.Done("content_filter"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
        assertTrue(result.contains("content filter rejected"))
    }

    @Test fun `large context models get larger chunks and fewer requests`() = runBlocking {
        val inputs = mutableListOf<String>()
        HistoryCompactor.summarize(provider { messages ->
            inputs += messages.single().text
            flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
        }, config, "key",
            listOf(ChatMessage(role = Role.USER, text = "x".repeat(300_000))),
            1_000_000, "sid")
        // A 1M window takes the whole transcript in one request instead of
        // fixed 160k chunks plus merge rounds.
        assertEquals(1, inputs.size)
        assertTrue(inputs.single().length > HistoryCompactor.MAX_LARGE_INPUT_CHARS)
    }

    @Test fun `oversized summary gets one compression pass over the summary only`() = runBlocking {
        var calls = 0
        val result = compact(provider { messages ->
            calls++
            if (messages.single().text.contains("Compress this summary"))
                flowOf(StreamEvent.TextDelta("short summary"), StreamEvent.Done("stop"))
            else flowOf(StreamEvent.TextDelta("s".repeat(30_000)), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
        assertEquals("short summary", result)
        assertEquals(2, calls)
    }

    @Test fun `summary inside accepted ceiling skips the compression pass`() = runBlocking {
        var calls = 0
        // 32k context: target 4,000, accepted 6,000. A 5,500-char summary
        // overshot the old 5,000 trigger and paid a second cold pass even
        // though it was already acceptable capped.
        val result = compact(provider {
            calls++
            flowOf(StreamEvent.TextDelta("s".repeat(5_500)), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
        assertEquals(5_500, result.length)
        assertEquals(1, calls)
        assertEquals(HistoryCompactor.acceptedSummaryChars(32_000),
            HistoryCompactor.compressionTriggerChars(32_000))
        // The prompt asks under target so routine overshoot stays accepted.
        assertEquals(3_000, HistoryCompactor.summaryPromptChars(32_000))
        assertEquals(12_000, HistoryCompactor.summaryPromptChars(1_000_000))
    }

    @Test fun `summary still large after compression is accepted capped, not failed`() = runBlocking {
        var calls = 0
        val result = compact(provider {
            calls++
            flowOf(StreamEvent.TextDelta("s".repeat(60_000)), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
        assertEquals(HistoryCompactor.acceptedSummaryChars(32_000), result.length)
        assertEquals(2, calls)
    }

    @Test fun `request cap counts compression requests`() = runBlocking {
        var calls = 0
        // Many chunks at an 8k-context limit, each summary oversized, so
        // each chunk also spends a compression request and the cap stops
        // the run at 24 sends in total.
        val e = runCatching {
            HistoryCompactor.summarize(provider { messages ->
                calls++
                if (messages.single().text.contains("Compress this summary"))
                    flowOf(StreamEvent.TextDelta("short"), StreamEvent.Done("stop"))
                else flowOf(StreamEvent.TextDelta("s".repeat(25_000)), StreamEvent.Done("stop"))
            }, config, "key",
                listOf(ChatMessage(role = Role.USER, text = "x".repeat(400_000))), 8_192, "sid")
        }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("${HistoryCompactor.MAX_REQUESTS} summary requests"))
        assertEquals(HistoryCompactor.MAX_REQUESTS, calls)
    }

    @Test fun `request cap counts the thinking dial retry`() = runBlocking {
        var calls = 0
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                calls++
                if (options.forceThinkingOff) return flowOf(StreamEvent.Failure("unknown field", code = 400))
                return flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
            }
        }
        // Many chunks at an 8k-context limit; the first chunk spends two
        // attempts (dial rejected, plain retry), so the cap stops the run
        // at 24 sends in total.
        val e = runCatching {
            HistoryCompactor.summarize(p, config, "key",
                listOf(ChatMessage(role = Role.USER, text = "x".repeat(500_000))), 8_192, "sid")
        }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("${HistoryCompactor.MAX_REQUESTS} summary requests"))
        assertEquals(HistoryCompactor.MAX_REQUESTS, calls)
    }

    @Test fun `request cap counts fallback hops and in-stream retries`() = runBlocking {
        // A fallback hop announces its next send with ProviderChanged and a
        // fallback or key-rotation retry with Retrying; both count before
        // the send they announce.
        for (announce in listOf<StreamEvent>(
            StreamEvent.ProviderChanged(config.copy(id = "other", model = "other-model"), "switched"),
            StreamEvent.Retrying(1, 0, "retrying"),
        )) {
            val e = runCatching {
                compact(provider {
                    flow {
                        repeat(30) { emit(announce) }
                        emit(StreamEvent.TextDelta("summary"))
                        emit(StreamEvent.Done("stop"))
                    }
                }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
            }.exceptionOrNull()
            assertTrue(announce.toString(),
                e?.message.orEmpty().contains("${HistoryCompactor.MAX_REQUESTS} summary requests"))
        }
    }

    @Test fun `oversized summary stream is capped then compressed, never failed for size`() = runBlocking {
        var calls = 0
        var compressionInput = ""
        val result = compact(provider { messages ->
            calls++
            if (messages.single().text.contains("Compress this summary")) {
                compressionInput = messages.single().text
                flowOf(StreamEvent.TextDelta("short summary"), StreamEvent.Done("stop"))
            } else flowOf(
                StreamEvent.TextDelta("s".repeat(60_000)),
                StreamEvent.TextDelta("s".repeat(60_000)),
                StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
        assertEquals("short summary", result)
        assertEquals(2, calls)
        // Collection stopped exactly at the stream guard; the only extra
        // chars are the compression prompt itself, whose PRESERVE_DETAIL
        // list lengthened past the old fixed 300-char allowance. The cap
        // is unchanged, so derive the overhead from the prompt template
        // instead of pinning a stale constant.
        assertEquals(
            HistoryCompactor.acceptedSummaryChars(32_000) * 3 +
                HistoryCompactor.compressionPrompt(
                    HistoryCompactor.summaryPromptChars(32_000), "").length,
            compressionInput.length)
    }

    @Test fun `oversized compression stream is accepted capped, never failed for size`() = runBlocking {
        var calls = 0
        val result = compact(provider {
            calls++
            flowOf(StreamEvent.TextDelta("s".repeat(200_000)), StreamEvent.Done("stop"))
        }, history = listOf(ChatMessage(role = Role.USER, text = "small history")))
        assertEquals(HistoryCompactor.acceptedSummaryChars(32_000), result.length)
        assertEquals(2, calls)
    }

    @Test fun `meta reasoning summary setting reaches the request`() = runBlocking {
        val seen = mutableListOf<com.androidharness.app.data.MetaReasoningSummary>()
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                seen += options.metaReasoningSummary
                return flowOf(StreamEvent.TextDelta("summary"), StreamEvent.Done("stop"))
            }
        }
        val history = listOf(ChatMessage(role = Role.USER, text = "goal"))
        HistoryCompactor.summarize(p, config, "key", history, 262_144, "sid",
            metaReasoningSummary = com.androidharness.app.data.MetaReasoningSummary.CONCISE)
        HistoryCompactor.summarize(p, config, "key", history, 262_144, "sid")
        assertEquals(listOf(
            com.androidharness.app.data.MetaReasoningSummary.CONCISE,
            com.androidharness.app.data.MetaReasoningSummary.DETAILED), seen)
    }

    @Test fun `warm summary replays the exact main prefix with pinned routing`() = runBlocking {
        val tools = listOf(ToolSchema("shell", "Run a command",
            kotlinx.serialization.json.buildJsonObject { }))
        val mainMessages = listOf(
            ChatMessage(role = Role.USER, text = "goal"),
            ChatMessage(role = Role.ASSISTANT, text = "working"),
            ChatMessage(role = Role.USER, text = "latest retained question"),
        )
        val mainOptions = RequestOptions(maxOutputTokens = 32_768, thinking = ThinkingLevel.HIGH,
            cacheKey = "sid", cacheClass = "code", metaCacheRetention24h = true, temperature = 0.7)
        var seenSystem: String? = null
        var seenMessages: List<ChatMessage> = emptyList()
        var seenTools: List<ToolSchema> = emptyList()
        var seenOptions: RequestOptions? = null
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                seenSystem = systemPrompt; seenMessages = messages
                seenTools = tools; seenOptions = options
                return flowOf(StreamEvent.TextDelta("warm summary"), StreamEvent.Done("stop"))
            }
        }
        val paths = mutableListOf<Pair<HistoryCompactor.Path, HistoryCompactor.ColdReason?>>()
        val result = HistoryCompactor.summarize(p, config, "key", mainMessages.dropLast(1),
            262_144, "sid",
            warm = HistoryCompactor.WarmPrefix("frozen system", tools, mainMessages, mainOptions,
                retainedAnchor = HistoryCompactor.retainedAnchor(mainMessages.last())),
            path = { path, reason -> paths += path to reason })
        assertEquals("warm summary", result)
        assertEquals("frozen system", seenSystem)
        assertEquals(tools, seenTools)
        // Exact main prefix, then one trailing summarize instruction.
        assertEquals(mainMessages, seenMessages.dropLast(1))
        val instruction = seenMessages.last().text
        assertTrue(instruction.contains("Do not call any tools"))
        assertTrue(instruction.contains("latest retained question"))
        // Routing pinned to the main class, diagnostics class compaction,
        // retention faithful to the main turn. Thinking is the one
        // deliberate exception: forced off like the transcript path, so
        // the routine summary does not pay main-level reasoning (params
        // are not prefix bytes; keepalive proves the hit survives).
        assertEquals("compaction", seenOptions?.cacheClass)
        assertEquals("code", seenOptions?.cacheRoutingClass)
        assertEquals(true, seenOptions?.metaCacheRetention24h)
        assertEquals(ThinkingLevel.OFF, seenOptions?.thinking)
        assertEquals(32_768, seenOptions?.maxOutputTokens)
        assertEquals(0.7, seenOptions?.temperature)
        assertEquals("sid", seenOptions?.cacheKey)
        assertEquals(true, seenOptions?.forceThinkingOff)
        assertEquals(listOf(HistoryCompactor.Path.WARM to null), paths)
    }

    @Test fun `memory generation overrides apply to warm replay instead of forcing transcript`() = runBlocking {
        var seenOptions: RequestOptions? = null
        var seenTools: List<ToolSchema> = emptyList()
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                seenOptions = options; seenTools = tools
                return flowOf(StreamEvent.TextDelta("warm summary"), StreamEvent.Done("stop"))
            }
        }
        val messages = listOf(ChatMessage(role = Role.USER, text = "goal"))
        val tools = listOf(ToolSchema("shell", "Run", kotlinx.serialization.json.buildJsonObject { }))
        val result = HistoryCompactor.summarize(p, config, "key", messages, 262_144, "sid",
            thinkingOverride = ThinkingLevel.LOW, temperature = 0.1, maxSummaryTokens = 2_048,
            warm = HistoryCompactor.WarmPrefix("system", tools, messages,
                RequestOptions(maxOutputTokens = 32_768, thinking = ThinkingLevel.MAX,
                    cacheClass = "main", temperature = 0.7, metaCacheRetention24h = true)))
        assertEquals("warm summary", result)
        assertEquals(tools, seenTools)
        assertEquals(ThinkingLevel.LOW, seenOptions?.thinking)
        assertEquals(0.1, seenOptions?.temperature)
        assertEquals(2_048, seenOptions?.maxOutputTokens)
        assertEquals("main", seenOptions?.cacheRoutingClass)
        assertEquals(true, seenOptions?.metaCacheRetention24h)
    }

    @Test fun `warm tool calls are rejected and fall back to the transcript`() = runBlocking {
        var calls = 0
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                calls++
                return if (tools.isNotEmpty())
                    flowOf(StreamEvent.ToolCallReady(ToolCallData("x", "shell", "{}")), StreamEvent.Done("tool_calls"))
                else flowOf(StreamEvent.TextDelta("transcript summary"), StreamEvent.Done("stop"))
            }
        }
        val messages = listOf(ChatMessage(role = Role.USER, text = "goal"))
        val paths = mutableListOf<Pair<HistoryCompactor.Path, HistoryCompactor.ColdReason?>>()
        val result = HistoryCompactor.summarize(p, config, "key", messages, 262_144, "sid",
            warm = HistoryCompactor.WarmPrefix("system",
                listOf(ToolSchema("shell", "Run", kotlinx.serialization.json.buildJsonObject { })),
                messages, RequestOptions(cacheClass = "main")),
            path = { path, reason -> paths += path to reason })
        assertEquals("transcript summary", result)
        assertEquals(2, calls)
        assertEquals(listOf(
            HistoryCompactor.Path.WARM to null,
            HistoryCompactor.Path.TRANSCRIPT to HistoryCompactor.ColdReason.WARM_FAILED,
        ), paths)
    }

    @Test fun `warm prefix too large reports cold reason instead of silent transcript`() = runBlocking {
        val paths = mutableListOf<Pair<HistoryCompactor.Path, HistoryCompactor.ColdReason?>>()
        // Oversized warm prefix via tool schemas, small history: the
        // transcript fits one chunk, so exactly one path report is due.
        // A 20k history instead chunks into several transcript requests,
        // each legitimately reporting TOO_LARGE.
        val messages = listOf(ChatMessage(role = Role.USER, text = "goal"))
        val result = HistoryCompactor.summarize(
            provider { flowOf(StreamEvent.TextDelta("transcript summary"), StreamEvent.Done("stop")) },
            config, "key", messages, 4_096, "sid",
            warm = HistoryCompactor.WarmPrefix("system",
                listOf(ToolSchema("shell", "x".repeat(20_000),
                    kotlinx.serialization.json.buildJsonObject { })), messages,
                RequestOptions(cacheClass = "main")),
            path = { path, reason -> paths += path to reason })
        assertEquals("transcript summary", result)
        assertEquals(listOf(
            HistoryCompactor.Path.TRANSCRIPT to HistoryCompactor.ColdReason.TOO_LARGE,
        ), paths)
    }

    @Test fun `warm overflow falls back to chunked transcript`() = runBlocking {
        var calls = 0
        val p = object : LlmProvider {
            override fun streamChat(config: ProviderConfig, apiKey: String, systemPrompt: String,
                messages: List<ChatMessage>, tools: List<ToolSchema>, options: RequestOptions): Flow<StreamEvent> {
                calls++
                return if (tools.isNotEmpty())
                    flowOf(StreamEvent.Failure("prompt is too long: 300000 tokens > 262144 maximum", code = 400))
                else flowOf(StreamEvent.TextDelta("transcript summary"), StreamEvent.Done("stop"))
            }
        }
        val messages = listOf(ChatMessage(role = Role.USER, text = "goal"))
        val result = HistoryCompactor.summarize(p, config, "key", messages, 262_144, "sid",
            warm = HistoryCompactor.WarmPrefix("system",
                listOf(ToolSchema("shell", "Run", kotlinx.serialization.json.buildJsonObject { })),
                messages, RequestOptions(cacheClass = "main")))
        assertEquals("transcript summary", result)
        assertEquals(2, calls)
    }

    @Test fun `summary sizing scales with the summary model window`() {
        assertEquals(4_000, HistoryCompactor.summaryTargetChars(32_000))
        assertEquals(12_000, HistoryCompactor.summaryTargetChars(192_000))
        assertEquals(16_000, HistoryCompactor.summaryTargetChars(1_000_000))
        // Accepted cap is twice target, so routine overshoot does not buy a cold compression pass.
        assertEquals(24_000, HistoryCompactor.acceptedSummaryChars(192_000))
        // Chunk chars grow with the window instead of stopping at 160k.
        assertTrue(HistoryCompactor.chunkChars(1_000_000, 16_384, 3.0) > 1_000_000)
        assertTrue(HistoryCompactor.chunkChars(32_000, 4_000, 3.0) in 60_000..80_000)
        assertTrue(HistoryCompactor.sameWire(config, config.copy()))
        // A duplicate saved connection to the same endpoint and model
        // shares the cache scope; provider id alone must not force cold.
        assertTrue(HistoryCompactor.sameWire(config, config.copy(id = "duplicate")))
        assertTrue(HistoryCompactor.sameWire(
            config.copy(baseUrl = "https://api.meta.ai/v1"),
            config.copy(id = "duplicate", baseUrl = "HTTPS://API.META.AI:443/v1/")))
        assertFalse(HistoryCompactor.sameWire(config, config.copy(model = "other")))
        assertFalse(HistoryCompactor.sameWire(config, config.copy(type = ProviderType.ANTHROPIC)))
        assertFalse(HistoryCompactor.sameWire(config, config.copy(baseUrl = "https://api.example.com/v1")))
        // Headers can select a different account or gateway scope.
        assertFalse(HistoryCompactor.sameWire(config, config.copy(
            headers = listOf(ProviderHeader("x-project", "other")))))
    }

    @Test fun `compaction cache label states warm truth and cold reason`() {
        // Warm without an exact-gate proof is unproven, never exact:
        // a restart wrapper or a tail-only diff alone cannot claim
        // the replay matched the last main baseline.
        assertEquals("compactionWarmNoSnapshot", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, "firstRequestRestart"))
        assertEquals("compactionWarmNoSnapshot", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, "firstRequestNoSnapshot"))
        assertEquals("compactionWarmPrefixChanged+toolsAppend", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, "toolsAppend"))
        assertEquals("compactionWarmPrefixChanged+msg[5](TOOL)", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, "msg[5](TOOL)"))
        // Exact replay does not claim the current prefix change, and
        // a changed replay names the exact component.
        assertEquals("compactionWarm", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null,
            "firstRequestPrefixChanged+system[0]+key", exactReplay = true))
        assertEquals("compactionWarmPrefixChanged+imageEvicted+msg[103](TOOL)",
            compactionCacheLabel(
                HistoryCompactor.Path.WARM, null,
                "firstRequestPrefixChanged+system[0]+key",
                changedComponents = listOf("imageEvicted", "msg[103](TOOL)")))
        assertEquals("compactionWarmNoSnapshot", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, "msg[9](USER(tail))"))
        // Identity change around unchanged prefix bytes is its own
        // label, and unknown gate components stay unproven.
        assertEquals("compactionWarmIdentityChanged+params+key", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, null,
            changedComponents = listOf("params", "key")))
        assertEquals("compactionWarmNoSnapshot", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, null,
            unknownComponents = listOf("history", "headers")))
        assertEquals("compactionWarm", compactionCacheLabel(
            HistoryCompactor.Path.WARM, null, null, exactReplay = true))
        assertEquals("compactionColdDifferentModel", compactionCacheLabel(
            HistoryCompactor.Path.TRANSCRIPT,
            HistoryCompactor.ColdReason.DIFFERENT_MODEL, null))
        assertEquals("compactionColdWarmFailed", compactionCacheLabel(
            HistoryCompactor.Path.TRANSCRIPT,
            HistoryCompactor.ColdReason.WARM_FAILED, null))
    }

    @Test fun `every summary prompt preserves decision-grade detail verbatim`() {
        // At the 0.90 fold on a 1M window roughly 840k tokens of history
        // become a ~12k-char summary (210:1), so the preserve list is
        // the detail policy. All four prompt shapes (warm, transcript,
        // merge via transcript, compression) must carry the same list:
        // exact values character-for-character, rejected options with
        // why, and open threads beyond unresolved errors.
        val prompts = listOf(
            HistoryCompactor.warmInstruction(12_000, null),
            HistoryCompactor.warmInstruction(12_000, "a user message beginning \"ship it\""),
            HistoryCompactor.transcriptPrompt(12_000),
            HistoryCompactor.compressionPrompt(12_000, "prior summary"),
        )
        for (prompt in prompts) {
            assertTrue(prompt.contains(HistoryCompactor.PRESERVE_DETAIL))
            assertTrue(prompt.contains("character-for-character"))
            assertTrue(prompt.contains("never round or paraphrase an identifier"))
            assertTrue(prompt.contains("options rejected with why"))
            assertTrue(prompt.contains("pending questions"))
            assertTrue(prompt.contains("owed verification"))
            assertTrue(prompt.contains("standing instructions"))
        }
        // The summary budget itself is unchanged: detail is preserved by
        // reallocating the same ask, not by inflating fold cost.
        assertEquals(12_000, HistoryCompactor.summaryPromptChars(1_000_000))
        assertEquals(32_000, HistoryCompactor.acceptedSummaryChars(1_000_000))
        assertEquals(32_000, HistoryCompactor.compressionTriggerChars(1_000_000))
    }

    @Test fun `capped summary keeps head and tail`() {
        val text = "HEAD" + "x".repeat(10_000) + "NEXT STEPS"
        val capped = HistoryCompactor.capSummary(text, 1_000)
        assertEquals(1_000, capped.length)
        assertTrue(capped.startsWith("HEAD"))
        assertTrue(capped.endsWith("NEXT STEPS"))
    }

    @Test fun `extendCaptured appends only newer messages to the exact capture`() {
        val m1 = ChatMessage(role = Role.USER, text = "one")
        val m2 = ChatMessage(role = Role.ASSISTANT, text = "two")
        val tail = ChatMessage(role = Role.USER, text = "tail", ephemeral = true)
        val m3 = ChatMessage(role = Role.TOOL, toolCallId = "a", toolName = "shell", text = "result")
        val captured = HistoryCompactor.WarmPrefix("sys-old", emptyList(), listOf(m1, m2, tail), RequestOptions())
        val extended = HistoryCompactor.extendCaptured(captured, listOf(m1, m2, m3))
        assertEquals("sys-old", extended?.systemPrompt)
        assertEquals(listOf(m1, m2, tail, m3), extended?.messages)
        // Capture alone is not exact proof; the gate on the actual
        // summary request decides.
        assertEquals(false, extended?.exactReplay)
        // Early rewrite since capture: no extension. Captured identity
        // still replays the exact system, tools, and options with the
        // current history, so a volatile system change after the last
        // main request cannot change the routing key.
        val rewritten = ChatMessage(role = Role.USER, text = "changed")
        val current = listOf(rewritten, m2, m3)
        assertNull(HistoryCompactor.extendCaptured(captured, current))
        val identity = HistoryCompactor.replayCapturedIdentity(
            captured, current,
            "firstRequestPrefixChanged+system[0]+msg[0](USER)+key")
        assertEquals("sys-old", identity?.systemPrompt)
        assertEquals(current, identity?.messages)
        assertEquals(captured.options, identity?.options)
        assertEquals(listOf("msg[0](USER)"), identity?.changedComponents)
        assertNull(HistoryCompactor.extendCaptured(null, listOf(m1)))
        assertNull(HistoryCompactor.replayCapturedIdentity(null, current, null))
    }
}
