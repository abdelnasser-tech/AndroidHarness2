package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.jsonArrayOrAbsent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.util.TreeMap

/**
 * OpenAI /chat/completions streaming. Works with OpenAI, OpenRouter, Groq,
 * Together, DeepSeek, Ollama, LM Studio and any compatible endpoint.
 *
 * Chunk parsing never short-circuits on the first recognized field: gateways
 * bundle `usage` into the finish chunk, ship `content` alongside `tool_calls`,
 * or stream reasoning and calls in one delta. Every field of a chunk is read
 * before any event is emitted.
 */
class OpenAiCompatProvider(
    private val client: OkHttpClient,
    private val json: Json,
) : LlmProvider {

    override fun streamChat(
        config: ProviderConfig,
        apiKey: String,
        systemPrompt: String,
        messages: List<ChatMessage>,
        tools: List<ToolSchema>,
        options: RequestOptions,
    ): Flow<StreamEvent> {
        // GPT-6 tool use with reasoning requires Responses on the official OpenAI endpoint.
        val routed = requestConfig(config, tools.isNotEmpty())
        if (routed.type == ProviderType.OPENAI_RESPONSES) {
            return OpenAiResponsesProvider(client, json).streamChat(routed,
                apiKey, systemPrompt, messages, tools, options.forTransportRoute(config, routed))
        }
        val thinking = options.resolveThinking(config)
        val body = buildRequestBody(config, systemPrompt, messages, tools, options, thinking)

        val request = buildRequest(
            config,
            apiKey,
            body.toStreamingRequestBody(),
            options.copy(cacheKey = PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model)),
        )

        // Accumulates streamed tool-call fragments, keyed by CALL ID (with the
        // stream index only as a fallback). Some gateways stream parallel tool
        // calls with every fragment carrying index 0, keying by index merged
        // them into one garbled call, silently dropping the second subagent.
        return flow {
            emit(StreamEvent.ThinkingConfigured(thinking.detail))
            val acc = LinkedHashMap<String, Triple<StringBuilder, StringBuilder, StringBuilder>>()
            val indexToId = HashMap<Int, String>()
            // Some gateways attach a usage block to many (or every) SSE chunk
            // instead of only the final one. Counting each would multiply the
            // session totals, so keep the LAST usage seen, final counts are
            // the authoritative ones, and emit exactly one Usage per request.
            var pendingUsage: StreamEvent.Usage? = null
            val reasoningDetails = mutableListOf<JsonObject>()
            val reasoningText = StringBuilder()
            var completed = false
            var doneSeen = false
            var failed = false
            ProviderFactory.sseJson(request, ProviderHeaders.client(config, client), onDone = { completed = true }).takeWhile { el ->
                val delta = (el as? JsonObject)?.get("choices")?.jsonArrayOrAbsent()?.firstOrNull()
                    ?.jsonObjectOrAbsent()?.get("delta")?.jsonObjectOrAbsent()
                delta?.get("reasoning_details")?.jsonArrayOrAbsent()?.forEach { item ->
                    (item as? JsonObject)?.let { if (reasoningDetails.size < MAX_STREAM_REASONING_DETAILS) reasoningDetails += it }
                }
                ((delta?.get("reasoning_content") ?: delta?.get("reasoning")) as? JsonPrimitive)
                    ?.contentOrNull?.let { reasoningText.append(it) }
                val parsed = parseChunk(el, acc, indexToId)
                val events = if (reasoningText.length > MAX_STREAM_REASONING_CHARS) {
                    acc.clear(); indexToId.clear()
                    listOf(StreamEvent.Failure("Upstream streamed unbounded reasoning text; aborting the response"))
                } else parsed
                events.forEach { event ->
                    if (event is StreamEvent.Done) doneSeen = true
                    if (event is StreamEvent.Failure) failed = true
                    if (event is StreamEvent.Usage) pendingUsage = event else emit(event)
                }
                // An in-band error terminates this attempt, just like a failed
                // HTTP response. Never consume trailing deltas after it.
                events.none { it is StreamEvent.Failure }
            }.collect { }
            pendingUsage?.let { usage ->
                if (PromptCachePolicy.isMeta(config.baseUrl)) {
                    val ratio = if (usage.inputTokens > 0) usage.cachedInputTokens * 100.0 / usage.inputTokens else 0.0
                    runCatching {
                        android.util.Log.i(
                            "HarnessCache",
                            "meta usage model=${config.model} api=chat class=${options.cacheClass} " +
                                "burst60s=${PromptCachePolicy.recordBurst(config.model + ':' + options.cacheClass)} " +
                                "input=${usage.inputTokens} cached=${usage.cachedInputTokens} ratio=${"%.1f".format(ratio)}%",
                        )
                    }
                }
                emit(usage)
            }
            val state = buildJsonObject {
                if (reasoningDetails.isNotEmpty()) put("reasoning_details", mergeReasoningDetails(reasoningDetails))
                if (reasoningText.isNotEmpty()) put("reasoning_content", reasoningText.toString())
            }
            // No replay state or leftover tool calls after a Failure.
            if (!failed && state.isNotEmpty()) emit(StreamEvent.ResponseState(
                com.androidharness.app.core.ProviderMessageState.of(config, "chat_completions", listOf(state))))
            // Some gateways close the stream after [DONE] without ever sending
            // a finish_reason chunk, flush whatever fragments accumulated so
            // requested tool calls aren't silently dropped.
            val leftover = if (failed) emptyList() else drainAccumulated(acc)
            when {
                leftover.size == 1 -> emit(StreamEvent.ToolCallReady(leftover.first()))
                leftover.size > 1 -> emit(StreamEvent.ToolCallBatch(leftover))
            }
            // [DONE] is an explicit completion even when a gateway omits finish_reason.
            if (completed && !doneSeen && !failed) emit(StreamEvent.Done())
        }
    }

    internal fun buildRequestBody(config: ProviderConfig, systemPrompt: String, messages: List<ChatMessage>,
        tools: List<ToolSchema>, options: RequestOptions,
        thinking: com.androidharness.app.agent.ThinkingSpecs.ResolvedThinking = options.resolveThinking(config)): JsonObject {
        val body = buildJsonObject {
            put("model", config.model)
            put("stream", true)
            options.temperature?.let { put("temperature", it) }
            // o-series / gpt-5 models reject legacy max_tokens outright.
            if (usesMaxCompletionTokens(config.baseUrl, config.model)) {
                put("max_completion_tokens", thinking.maxOutputTokens)
            } else {
                put("max_tokens", thinking.maxOutputTokens)
            }
            if (com.androidharness.app.agent.ThinkingSpecs.usesRouterReasoning(config)) {
                com.androidharness.app.agent.ThinkingSpecs.routerReasoning(config, options.thinking, thinking)?.let { reasoning ->
                    putJsonObject("reasoning") {
                        reasoning.effort?.let { put("effort", it) }
                        reasoning.enabled?.let { put("enabled", it) }
                        reasoning.maxTokens?.let { put("max_tokens", it) }
                    }
                }
            } else {
                thinking.spec.toggleField?.let { field ->
                    putJsonObject(field) {
                        put("type", if (thinking.level == com.androidharness.app.agent.ThinkingLevel.OFF) "disabled" else "enabled")
                        if (thinking.level != com.androidharness.app.agent.ThinkingLevel.OFF) {
                            if (ModelsDev.providerKeyFor(config.baseUrl)?.substringBefore("-coding-plan") in setOf("zhipuai", "zai")) put("clear_thinking", false)
                            if (ModelsDev.providerKeyFor(config.baseUrl) in setOf("moonshotai", "moonshotai-cn") && config.model.startsWith("kimi-k2.6")) put("keep", "all")
                        }
                    }
                }
                thinking.effort?.takeUnless { it == "none" && thinking.spec.toggleField != null }
                    ?.let { put("reasoning_effort", it) }
            }
            // Compaction asks for no thinking so reasoning cannot eat the summary's
            // reply budget. A bare-local server resolves to an Automatic spec with no
            // dial of its own; its Qwen-style chat templates take the switch as a
            // template kwarg, which servers and gateways pass through untouched.
            if (options.forceThinkingOff && thinking.spec.style == com.androidharness.app.agent.ThinkingSpecs.Style.AUTOMATIC &&
                thinking.customConfig == null && isLocalHost(config.baseUrl)) {
                putJsonObject("chat_template_kwargs") { put("enable_thinking", false) }
            }
            // Cache routing is origin-specific. Meta gets a prefix-class
            // key with no session data; only the exact OpenAI and OpenRouter
            // HTTPS hosts get the session-derived key. Every other endpoint
            // gets neither, so strict servers that reject unknown fields
            // keep working.
            if (PromptCachePolicy.isMeta(config.baseUrl)) {
                // Constant app+model key, sent even without a session key so
                // auxiliary calls share the same sticky routing. No legacy
                // "user" field. Retention is documented on this wire too.
                if (options.cacheStrip < 2) {
                    put("prompt_cache_key", PromptCachePolicy.metaKey(
                        config.model, "chat", options.cacheRoutingClass ?: options.cacheClass,
                        PromptCachePolicy.routingHeadHash(systemPrompt),
                    ))
                }
                if (options.cacheStrip < 1 && PromptCachePolicy.wantsRetention(options)) {
                    put("prompt_cache_retention", "24h")
                }
                // Strip level 2 removes the key and the safety identifier.
                if (options.cacheStrip < 2) {
                    put("safety_identifier", PromptCachePolicy.safetyIdentifier)
                }
            } else if (PromptCachePolicy.supportsKey(config.baseUrl)) {
                if (options.cacheStrip < 2) {
                    // Stable identity even without a caller session id: derived
                    // from the system hash, never a fresh UUID, and a cold
                    // one-off gets a distinct suffix from the main slot.
                    val cleanKey = PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model)
                    put("prompt_cache_key", cleanKey)
                    if (PromptCachePolicy.isOpenRouter(config.baseUrl)) {
                        // OpenRouter sticky routing. provider.order is never
                        // sent: it pins upstreams and disables this stickiness.
                        put("session_id", cleanKey)
                    }
                    if (PromptCachePolicy.supportsLegacyUserField(config.baseUrl)) {
                        put("user", "pc_$cleanKey")
                    }
                }
                // Cache lifetime, exact OpenAI host only: documented
                // pre-5.6 models get prompt_cache_retention 24h, GPT-5.6
                // and later get prompt_cache_options ttl instead and
                // never the legacy field. OpenRouter and every other
                // gateway get neither. Strip level 1 removes it.
                if (options.cacheStrip < 1 && PromptCachePolicy.wantsRetention(options)) {
                    if (PromptCachePolicy.supportsOpenAiRetention(
                            ProviderType.OPENAI_COMPAT, config.baseUrl, config.model)) {
                        put("prompt_cache_retention", "24h")
                    } else {
                        PromptCachePolicy.openAiCacheOptionsTtl(
                            ProviderType.OPENAI_COMPAT, config.baseUrl, config.model,
                        )?.let { ttl -> putJsonObject("prompt_cache_options") { put("ttl", ttl) } }
                    }
                }
            }
            // Older llama.cpp/Ollama builds answer 400 to unknown fields; only
            // request usage accounting from endpoint families documenting it.
            if (supportsUsageAccounting(config.baseUrl)) {
                putJsonObject("stream_options") { put("include_usage", true) }
            }
            // Strict chat templates (Qwen3.5/3.6 on SGLang/vLLM) reject any
            // role=system message after index 0 with "System message must be
            // at the beginning." History can legitimately carry system notes
            // (compaction summaries, run notices). Serialize each note in
            // place as a labeled user message, like the Responses provider,
            // instead of folding notes into the leading prompt: hoisting
            // rewrote the system prefix whenever a note appeared, so every
            // cached token after it missed. In place, the leading prompt is
            // byte-stable and a note only appends at its own position.
            val history = CompatHistory.normalize(messages).map {
                com.androidharness.app.tools.ImageInspectionDelivery.update(it, it.imageData)
            }
            val fullSystemPrompt = systemPrompt
            val serializedMessages = mutableListOf<JsonObject>()
            // Local collect() so the block below gathers instead of emitting,
            // letting the rolling breakpoint mark the final message.
            fun collect(message: JsonObject) { serializedMessages += message }
            run {
                // No empty system message: strict templates reject blank
                // content, and a blank prompt carries no instruction.
                if (fullSystemPrompt.isBlank()) {
                    // omitted
                } else if (isOpenRouterClaude(config)) {
                    collect(buildJsonObject {
                        put("role", "system")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", fullSystemPrompt)
                                // Stable head at 1h TTL; the rolling
                                // breakpoint stays at the 5m default.
                                // Longer TTL precedes shorter in prefix
                                // order (tools, system, messages). Cold
                                // one-off classes write no cache at all.
                                if (!PromptCachePolicy.isColdOneOff(options)) {
                                    putJsonObject("cache_control") {
                                        put("type", "ephemeral")
                                        put("ttl", "1h")
                                    }
                                }
                            })
                        }
                    })
                } else {
                    collect(buildJsonObject {
                        put("role", "system")
                        put("content", fullSystemPrompt)
                    })
                }
                val closeUps = mutableListOf<com.androidharness.app.core.ImageData>()
                val imageLabels = mutableListOf<String>()
                history.forEachIndexed { index, message ->
                    // Chat Completions accepts images in user messages, while
                    // strict endpoints reject image parts in tool messages.
                    val toolImage = message.role == Role.TOOL && message.imageData.isNotEmpty()
                    if (toolImage) {
                        val metadata = com.androidharness.app.tools.ImageInspectionDelivery.envelope(message.text)?.body
                        message.imageData.forEachIndexed { imageIndex, data ->
                            imageLabels += "Image ${closeUps.size + 1}: tool_call_id=${message.toolCallId}, tool=${message.toolName}, attachment_index=${imageIndex + 1}" +
                                metadata?.let { " " + JsonObject(it.filterKeys { key -> key in setOf("source_image_id", "image_id", "caption", "attached_image", "source_region") }) }.orEmpty()
                            closeUps += data
                        }
                    }
                    if (message.role != Role.SYSTEM || message.text.isNotBlank()) {
                        collect(serializeMessage(if (toolImage) message.copy(imageData = emptyList()) else message, config))
                    }
                    if (closeUps.isNotEmpty() && history.getOrNull(index + 1)?.role != Role.TOOL) {
                        collect(serializeMessage(ChatMessage(role = Role.USER,
                            text = "Images actually attached by the preceding tools, in this exact attachment order. Match attachment_id and tool_call_id; omitted results have no image here.\n" + imageLabels.joinToString("\n"),
                            imageData = closeUps.toList()), config))
                        closeUps.clear()
                        imageLabels.clear()
                    }
                }
            }
            val wireMessages = if (isOpenRouterClaude(config) && !PromptCachePolicy.isColdOneOff(options)) {
                applyRollingBreakpoint(serializedMessages, excludeLast = history.lastOrNull()?.ephemeral == true)
            } else serializedMessages
            put("messages", JsonArray(wireMessages))
            if (tools.isNotEmpty()) {
                // Anchor on tool_search (stable head end) so appending a
                // deferred schema does not move the marker, mirroring the
                // Anthropic wire.
                val breakpointIndex = tools.indexOfFirst { it.name == "tool_search" }
                    .takeIf { it >= 0 } ?: tools.lastIndex
                putJsonArray("tools") {
                    tools.forEachIndexed { index, schema ->
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", schema.name)
                                put("description", schema.description)
                                put("parameters", schema.parametersJson)
                            }
                            if (index == breakpointIndex && isOpenRouterClaude(config) &&
                                !PromptCachePolicy.isColdOneOff(options)) {
                                putJsonObject("cache_control") {
                                    put("type", "ephemeral")
                                    put("ttl", "1h")
                                }
                            }
                        })
                    }
                }
            }
        }

        return options.applyReasoningMapping(config, body)
    }

    internal fun isOpenRouterClaude(config: ProviderConfig): Boolean =
        PromptCachePolicy.isOpenRouter(config.baseUrl) &&
            (config.model.contains("claude", true) || config.model.contains("anthropic", true))

    /**
     * Rolling cache breakpoint for Claude via OpenRouter: marks the last
     * cacheable message (never the ephemeral volatile tail) so the next
     * request reads the whole conversation prefix back. String content
     * is promoted to a text part only on the marked message; the marker
     * itself is not part of the cached prefix, so the message reverts
     * to its exact prior bytes when the breakpoint rolls past it.
     */
    internal fun applyRollingBreakpoint(messages: List<JsonObject>, excludeLast: Boolean = false): List<JsonObject> {
        val last = if (excludeLast) messages.lastIndex - 1 else messages.lastIndex
        val rolling = (last downTo 0).firstOrNull { index ->
            val role = (messages[index]["role"] as? JsonPrimitive)?.contentOrNull
            role != "system" && hasCacheableChatContent(messages[index])
        } ?: return messages
        // Anthropic cache reads look back at most 20 block positions
        // from a breakpoint. System and tools markers plus this rolling
        // marker spend at most 3 of the 4-breakpoint budget, so one
        // intermediate marker 19 positions behind the rolling one keeps
        // a 20+ block tool loop inside a lookback window. Positions are
        // content parts, at least one per message; the system message
        // is position zero and already carries its own marker.
        fun positions(message: JsonObject): Int = when (val content = message["content"]) {
            is JsonArray -> maxOf(1, content.size)
            else -> 1
        }
        val cumulative = IntArray(messages.size)
        var running = -1
        messages.forEachIndexed { index, message ->
            running += positions(message)
            cumulative[index] = running
        }
        val intermediate = if (cumulative[rolling] >= 20) {
            val target = cumulative[rolling] - 19
            (rolling - 1 downTo 0).firstOrNull { index ->
                cumulative[index] <= target &&
                    (messages[index]["role"] as? JsonPrimitive)?.contentOrNull != "system" &&
                    hasCacheableChatContent(messages[index])
            } ?: -1
        } else -1
        return messages.mapIndexed { index, message ->
            if (index == rolling || index == intermediate) withChatCacheBreakpoint(message) else message
        }
    }

    private fun hasCacheableChatContent(message: JsonObject): Boolean =
        when (val content = message["content"]) {
            is JsonPrimitive -> content.content.isNotBlank()
            is JsonArray -> content.any { part ->
                part is JsonObject &&
                    (part["type"] as? JsonPrimitive)?.contentOrNull == "text" &&
                    !(part["text"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
            }
            else -> false
        }

    private fun withChatCacheBreakpoint(message: JsonObject): JsonObject {
        val marker = buildJsonObject { put("type", "ephemeral") }
        val marked: JsonElement = when (val content = message["content"]) {
            is JsonPrimitive -> JsonArray(listOf(buildJsonObject {
                put("type", "text")
                put("text", content.content)
                put("cache_control", marker)
            }))
            is JsonArray -> {
                val anchor = (content.lastIndex downTo 0).firstOrNull { i ->
                    val part = content[i] as? JsonObject
                    part != null &&
                        (part["type"] as? JsonPrimitive)?.contentOrNull == "text" &&
                        !(part["text"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
                } ?: return message
                JsonArray(content.mapIndexed { i, part ->
                    if (i == anchor && part is JsonObject && !part.containsKey("cache_control")) {
                        JsonObject(part.toMutableMap() + ("cache_control" to marker))
                    } else part
                })
            }
            else -> return message
        }
        return JsonObject(message.toMutableMap() + ("content" to marked))
    }

    /**
     * Parses one SSE payload against the shared tool-call accumulator.
     * Returns every event the chunk carries (often several, sometimes none).
     */
    internal fun parseChunk(
        el: JsonElement,
        acc: LinkedHashMap<String, Triple<StringBuilder, StringBuilder, StringBuilder>>,
        indexToId: MutableMap<Int, String> = HashMap(),
    ): List<StreamEvent> {
        val chunk = el as? JsonObject ?: return emptyList()
        val choice = chunk["choices"]?.jsonArrayOrAbsent()?.firstOrNull()?.jsonObjectOrAbsent()

        // Gateways disagree on error shape: {"error": "msg"} vs {"error": {"message": msg}}.
        val err = chunk["error"]?.takeUnless { it is JsonNull }
            ?: choice?.get("error")?.takeUnless { it is JsonNull }
        if (err != null || choice?.get("finish_reason")?.primitiveOrAbsent()?.contentOrNull == "error") {
            val message = when (err) {
                is JsonPrimitive -> err.contentOrNull
                is JsonObject -> ProviderErrorText.nestedReason(err) ?: (err["message"] as? JsonPrimitive)?.contentOrNull
                else -> null
            } ?: "Upstream server error"
            val code = ((err as? JsonObject)?.get("code") as? JsonPrimitive)?.intOrNull
            // Incomplete arguments must never become executable tool calls,
            // even if the gateway follows the error with [DONE] or a finish chunk.
            acc.clear()
            indexToId.clear()
            return listOf(StreamEvent.Failure(message, code, errorCode = providerErrorCode(err as? JsonObject),
                retryAfterSeconds = providerRetryAfterSeconds(chunk)))
        }

        val events = mutableListOf<StreamEvent>()

        // Usage may ride on the final chunk together with finish_reason and
        // tool calls, collect it without skipping the rest of the chunk.
        chunk["usage"]?.jsonObjectOrAbsent()?.let { usage ->
            val input = usage["prompt_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["input_tokens"]?.primitiveOrAbsent()?.intOrNull
            val output = usage["completion_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["output_tokens"]?.primitiveOrAbsent()?.intOrNull
            val promptDetails = usage["prompt_tokens_details"]?.jsonObjectOrAbsent()
                ?: usage["input_tokens_details"]?.jsonObjectOrAbsent()
            val cached = promptDetails?.get("cached_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("cache_read_input_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("cache_read_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("cached_prompt_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("cached_tokens_count")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("prompt_cache_hit_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: usage["prompt_cache_hit_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cache_read_input_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cache_read_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cached_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cached_prompt_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["prompt_cached_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cache_hit_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cachedContentTokenCount"]?.primitiveOrAbsent()?.intOrNull
            // DeepSeek reports hit and miss; derive cached from miss when hit is absent.
            val cacheMiss = promptDetails?.get("prompt_cache_miss_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: usage["prompt_cache_miss_tokens"]?.primitiveOrAbsent()?.intOrNull
            val cachedResolved = cached ?: cacheMiss?.let { miss -> input?.let { (it - miss).coerceAtLeast(0) } }
            val cacheWrite = promptDetails?.get("cache_creation_input_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("cache_write_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: promptDetails?.get("cache_creation_tokens")?.primitiveOrAbsent()?.intOrNull
                ?: usage["cache_creation_input_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cache_write_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["prompt_cache_write_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: usage["cache_creation_tokens"]?.primitiveOrAbsent()?.intOrNull
                ?: 0
            if (input != null || output != null) {
                runCatching { android.util.Log.i("HarnessUsage", "parsed input=$input output=$output cached=$cachedResolved cacheWrite=$cacheWrite") }
                events += StreamEvent.Usage(input ?: 0, output ?: 0, cachedResolved ?: 0, cacheWrite, cacheReported = cachedResolved != null || cacheMiss != null,
                    reasoningTokens = (usage["completion_tokens_details"] ?: usage["output_tokens_details"])
                        ?.jsonObjectOrAbsent()?.get("reasoning_tokens")?.primitiveOrAbsent()?.intOrNull)
            }
        }

        if (choice == null) return events
        val delta = choice["delta"]?.jsonObjectOrAbsent()

        delta?.get("content")?.let { content ->
            when {
                // Explicit JSON null rides along on tool-call/reasoning chunks;
                // it must not become text nor hide the rest of the delta.
                content is JsonNull -> {}
                content is JsonPrimitive && content.isString && content.content.isNotEmpty() ->
                    events += StreamEvent.TextDelta(content.content)

                // A few gateways deliver content as an array of typed parts.
                // Reasoning-typed parts are thoughts, not answer text.
                content is JsonArray -> {
                    val text = StringBuilder()
                    content.forEach { part ->
                        val obj = part as? JsonObject ?: return@forEach
                        val partText = obj["text"]?.primitiveOrAbsent()?.contentOrNull.orEmpty()
                        if (partText.isEmpty()) return@forEach
                        if (obj["type"]?.primitiveOrAbsent()?.contentOrNull in setOf("reasoning", "thinking", "thought"))
                            events += StreamEvent.ThinkingDelta(partText)
                        else text.append(partText)
                    }
                    if (text.isNotEmpty()) events += StreamEvent.TextDelta(text.toString())
                }
            }
        }

        // Reasoning content: DeepSeek/OpenRouter use reasoning_content, others
        // "reasoning". Meta redacts reasoning_content to empty for external
        // callers, so an empty string must not suppress reasoning_details.
        // Encrypted detail blocks carry opaque data only and are never shown.
        var reasoningEmitted = events.any { it is StreamEvent.ThinkingDelta }
        ((delta?.get("reasoning_content") ?: delta?.get("reasoning")) as? JsonPrimitive)?.let { reasoning ->
            if (reasoning.isString && reasoning.content.isNotEmpty()) {
                events += StreamEvent.ThinkingDelta(reasoning.content)
                reasoningEmitted = true
            }
        }
        if (!reasoningEmitted) {
            delta?.get("reasoning_details")?.jsonArrayOrAbsent()?.forEach { item ->
                val detail = item.jsonObjectOrAbsent() ?: return@forEach
                (detail["text"] ?: detail["summary"])?.primitiveOrAbsent()?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }?.let {
                        events += StreamEvent.ThinkingDelta(it)
                        reasoningEmitted = true
                    }
            }
        }
        if (!reasoningEmitted && delta == null) {
            // Non-streaming shape riding in a stream: finished message object
            // instead of a delta. Read its reasoning fields once.
            val message = choice["message"]?.jsonObjectOrAbsent()
            ((message?.get("reasoning_content") ?: message?.get("reasoning")) as? JsonPrimitive)?.let { reasoning ->
                if (reasoning.isString && reasoning.content.isNotEmpty()) {
                    events += StreamEvent.ThinkingDelta(reasoning.content)
                    reasoningEmitted = true
                }
            }
            if (!reasoningEmitted) {
                message?.get("reasoning_details")?.jsonArrayOrAbsent()?.forEach { item ->
                    val detail = item.jsonObjectOrAbsent() ?: return@forEach
                    (detail["text"] ?: detail["summary"])?.primitiveOrAbsent()?.contentOrNull
                        ?.takeIf { it.isNotEmpty() }?.let { events += StreamEvent.ThinkingDelta(it) }
                }
            }
            (message?.get("content") as? JsonPrimitive)?.let { content ->
                if (content.isString && content.content.isNotEmpty())
                    events += StreamEvent.TextDelta(content.content)
            }
        }
        delta?.get("tool_calls")?.jsonArrayOrAbsent()?.forEach { tcEl ->
            val tc = tcEl.jsonObjectOrAbsent() ?: return@forEach
            val index = tc["index"]?.primitiveOrAbsent()?.intOrNull ?: 0
            val newId = tc["id"]?.primitiveOrAbsent()?.contentOrNull
            // Key by call id; the stream index only links fragments that carry
            // no id. A gateway that reuses index 0 for a SECOND call (new id
            // plus a function name) therefore opens a new entry instead of
            // corrupting the first. Some gateways stamp a fresh id on every
            // fragment: a new id with no name, while the call at this index
            // already has its name, is that call's next argument fragment.
            // Opening an entry for it would run the call with {} (#123).
            val hasName = (tc["function"] as? JsonObject)?.get("name")
                ?.primitiveOrAbsent()?.contentOrNull?.isNotBlank() == true
            val open = indexToId[index] ?: "idx_$index".takeIf { it in acc }
            val key = when {
                newId.isNullOrBlank() -> open ?: "idx_$index"
                newId in acc -> newId.also { indexToId[index] = it }
                !hasName && open != null && acc[open]?.second?.isNotEmpty() == true -> open
                else -> newId.also { indexToId[index] = it }
            }
            if (key !in acc && acc.size >= MAX_STREAM_TOOL_CALLS) {
                acc.clear(); indexToId.clear()
                return listOf(StreamEvent.Failure("Upstream streamed too many tool calls; aborting the response"))
            }
            val entry = acc.getOrPut(key) {
                Triple(StringBuilder(newId ?: "call_${System.nanoTime()}"), StringBuilder(), StringBuilder())
            }
            if (!newId.isNullOrBlank() && entry.first.isEmpty()) {
                entry.first.append(newId)
            }
            tc["function"]?.jsonObjectOrAbsent()?.let { fn ->
                fn["name"]?.primitiveOrAbsent()?.contentOrNull?.let {
                    if (entry.second.length + it.length > MAX_STREAM_TOOL_NAME_CHARS) {
                        acc.clear(); indexToId.clear()
                        return listOf(StreamEvent.Failure("Upstream streamed an unbounded tool name; aborting the response"))
                    }
                    entry.second.append(it)
                }
                when (val arguments = fn["arguments"]) {
                    is JsonPrimitive -> arguments.contentOrNull?.let {
                        if (entry.third.length + it.length > MAX_STREAM_TOOL_ARGS_CHARS) {
                            acc.clear(); indexToId.clear()
                            return listOf(StreamEvent.Failure("Upstream streamed unbounded tool arguments; aborting the response"))
                        }
                        entry.third.append(it)
                        events += StreamEvent.ToolCallDelta(entry.first.toString(), entry.second.toString(), it)
                    }
                    // Object arguments are a complete snapshot, not a string fragment.
                    // Preserve nested values and replace any earlier snapshot.
                    is JsonObject -> {
                        val snapshot = arguments.toString()
                        if (snapshot.length > MAX_STREAM_TOOL_ARGS_CHARS) {
                            acc.clear(); indexToId.clear()
                            return listOf(StreamEvent.Failure("Upstream streamed unbounded tool arguments; aborting the response"))
                        }
                        entry.third.setLength(0)
                        entry.third.append(snapshot)
                        events += StreamEvent.ToolCallDelta(entry.first.toString(), entry.second.toString(), arguments.toString(), replace = true)
                    }
                    null -> {}
                    else -> {
                        acc.clear()
                        indexToId.clear()
                        return listOf(StreamEvent.Failure("Upstream returned unsupported tool arguments; expected a JSON string or object"))
                    }
                }
            }
        }

        // Streamed policy signals: a refusal field, or the stream
        // ending with finish_reason=content_filter. Both are terminal
        // failures, never a Done: a Done with no text would make the
        // engine nudge and resend the identical filtered payload, and
        // drained partial tool calls must not execute. Usage already
        // collected above still rides along for cost accounting.
        val refusal = (delta?.get("refusal") as? JsonPrimitive)?.contentOrNull
            ?: (choice["message"]?.jsonObjectOrAbsent()?.get("refusal") as? JsonPrimitive)?.contentOrNull
        val finishReason = choice["finish_reason"]?.primitiveOrAbsent()?.contentOrNull
        if (!refusal.isNullOrBlank() || finishReason?.lowercase() == "content_filter") {
            acc.clear()
            indexToId.clear()
            events += PolicyBlock.streamedFailure(
                signal = if (!refusal.isNullOrBlank()) "streamed refusal" else "finish_reason=content_filter",
                detail = refusal,
            )
            return events
        }

        finishReason?.let { finish ->
            val ready = drainAccumulated(acc)
            when {
                ready.size == 1 -> events += StreamEvent.ToolCallReady(ready.first())
                ready.size > 1 -> events += StreamEvent.ToolCallBatch(ready)
            }
            events += StreamEvent.Done(finish)
        }

        return events
    }

    /** Optional scalar fields from gateways may have an unexpected JSON shape. */
    private fun JsonElement.primitiveOrAbsent(): JsonPrimitive? = this as? JsonPrimitive

    /** Materializes accumulated fragments into tool calls and clears [acc]. */
    internal fun drainAccumulated(
        acc: LinkedHashMap<String, Triple<StringBuilder, StringBuilder, StringBuilder>>,
    ): List<ToolCallData> = acc.values.mapNotNull { (id, name, args) ->
        if (name.isBlank()) null
        else ToolCallData(
            id = id.toString().ifBlank { "call_${System.nanoTime()}" },
            name = name.toString(),
            argumentsJson = args.toString().ifBlank { "{}" },
        )
    }.also {
        // android.util.Log is unmocked on the JVM test harness, never let
        // diagnostics throw inside the stream path.
        runCatching {
            if (it.size > 1) {
                android.util.Log.d("HarnessSpawn", "drained ${it.size} parallel tool calls: ${it.map { c -> c.id }}")
            }
        }
        acc.clear()
    }

    internal fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        body: RequestBody,
        options: RequestOptions,
    ): Request {
        val url = (MetaCacheOrigin.normalize(config.baseUrl) ?: canonicalBaseUrl(config.baseUrl)) + "/chat/completions"
        // Never send a real API key in cleartext to a non-local host: a
        // misconfigured http:// base URL would leak it on the wire. Local
        // loopback/LAN/.local servers (the only cleartext the network
        // security config still permits) may keep a typed proxy key.
        if (apiKey.isNotBlank() && apiKey != LOCAL_KEY &&
            url.toHttpUrlOrNull()?.scheme == "http" && !isLocalHost(config.baseUrl)) {
            throw IllegalStateException(
                "Refusing to send the API key over plaintext HTTP to a non-local host; " +
                    "use an https:// base URL for remote providers.",
            )
        }
        val requestBuilder = Request.Builder().url(url)
        // A local server with no key must get no header at all: "Bearer local"
        // is not a credential, and some builds reject an empty one.
        if (apiKey.isNotBlank() && apiKey != LOCAL_KEY) {
            requestBuilder.header("Authorization", "Bearer $apiKey")
        }
        // Session header only to the exact opencode.ai HTTPS host, never
        // to a provider merely named OpenCode or a pooled upstream.
        if (HarnessProvider.isOpenCode(config.baseUrl)) {
            HarnessProvider.withSession(requestBuilder, options.cacheKey)
        }
        if (PromptCachePolicy.isOpenRouter(config.baseUrl)) {
            requestBuilder.header("HTTP-Referer", "https://github.com/Sanuu7/AndroidHarness")
            requestBuilder.header("X-Title", "Android Harness")
        }
        return ProviderHeaders.apply(requestBuilder, config, options.debugAttempt, options.debugKeySlot, options.debugGroup, options.cacheKey).post(body).build()
    }

    /**
     * Whether to ask this endpoint for token accounting
     * (`stream_options.include_usage`). Sent to every REMOTE host: many
     * gateways report usage only when asked, and without the flag their cache
     * hit rates and token totals never update. Bare-local servers are excluded
     * because older llama.cpp/Ollama/LM Studio builds reject unknown fields.
     */
    internal fun supportsUsageAccounting(baseUrl: String): Boolean = !Companion.isLocalHost(baseUrl)

    /** SSE details are fragments of indexed blocks; concatenation preserves encrypted signatures. */
    internal fun mergeReasoningDetails(parts: List<JsonObject>): JsonArray {
        val blocks = linkedMapOf<String, MutableMap<String, JsonElement>>()
        parts.forEachIndexed { position, part ->
            val key = part["type"].toString() + ":" + (part["index"]?.toString() ?: part["id"]?.toString() ?: "unindexed_$position")
            val block = blocks.getOrPut(key) { linkedMapOf() }
            part.forEach { (name, value) ->
                val old = block[name] as? JsonPrimitive
                if (name in setOf("text", "summary", "data") && old?.isString == true && (value as? JsonPrimitive)?.isString == true)
                    block[name] = JsonPrimitive(old.content + value.content)
                else block[name] = value
            }
        }
        return JsonArray(blocks.values.map(::JsonObject))
    }

    private fun serializeMessage(m: ChatMessage, config: ProviderConfig): JsonObject = when (m.role) {
        Role.USER -> buildJsonObject {
            put("role", "user")
            if (m.imageData.isEmpty()) {
                put("content", m.text)
            } else {
                putJsonArray("content") {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", m.text)
                    })
                    m.imageData.forEach { image ->
                        add(buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:${image.mime};base64,${image.base64}")
                            }
                        })
                    }
                }
            }
        }

        Role.ASSISTANT -> buildJsonObject {
            put("role", "assistant")
            put("content", m.text)
            val state = m.generation.state?.takeIf { it.matches(config, "chat_completions", m) }
            // Replay only the reasoning continuation fields this provider
            // stored. Anything else in a legacy or corrupt state (role,
            // content, tool_calls) must not overwrite the serialized
            // message and break tool pairing.
            state?.items?.firstOrNull()?.let { fields ->
                fields.forEach { (key, value) ->
                    if (key in setOf("reasoning_details", "reasoning_content")) put(key, value)
                }
            }
            if (ModelsDev.providerKeyFor(config.baseUrl) == "deepseek" && state == null) {
                // Legacy messages have no provider-bound continuation; keep the required field present.
                put("reasoning_content", "")
            }
            if (m.toolCalls.isNotEmpty()) {
                putJsonArray("tool_calls") {
                    m.toolCalls.forEach { call ->
                        add(buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", call.name)
                                put("arguments", call.argumentsJson)
                            }
                        })
                    }
                }
            }
        }

        Role.TOOL -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", m.toolCallId ?: "")
            if (m.imageData.isEmpty()) {
                put("content", m.text)
            } else {
                putJsonArray("content") {
                    if (m.text.isNotBlank()) {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", m.text)
                        })
                    }
                    m.imageData.forEach { image ->
                        add(buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:${image.mime};base64,${image.base64}")
                            }
                        })
                    }
                }
            }
        }

        // In place, never role=system after index 0 (strict templates 400)
        // and never hoisted into the leading prompt (that rewrites the
        // cached prefix). The label preserves provenance: app-recorded
        // note, not a user instruction.
        Role.SYSTEM -> buildJsonObject {
            put("role", "user")
            put("content", "[Note recorded by the app earlier in this conversation]\n" + m.text)
        }
    }

    companion object {
        fun requestConfig(config: ProviderConfig, hasTools: Boolean): ProviderConfig {
            val nativeOpenAi = PromptCachePolicy.isOpenAi(config.baseUrl)
            return if (config.type == ProviderType.OPENAI_COMPAT && nativeOpenAi && hasTools &&
                config.model.substringAfterLast('/').startsWith("gpt-6")) config.copy(type = ProviderType.OPENAI_RESPONSES) else config
        }

        /** Placeholder so key checks pass for a local server that has no key. */
        const val LOCAL_KEY = "local"

        /** True for bare-local servers (llama.cpp/Ollama/LM Studio) that reject unknown fields. */
        fun isLocalHost(baseUrl: String): Boolean {
            // Parse, never substring: userinfo (https://127.0.0.1@evil.example)
            // must not make a remote host look local, and bracketed IPv6
            // ([::1]) must survive intact.
            val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
            val host = url.host.lowercase()
            return host == "localhost" || host == "::1" || host == "0.0.0.0" ||
                host.endsWith(".local") || host.startsWith("127.") ||
                host.startsWith("192.168.") || host.startsWith("10.") ||
                Regex("""^172\.(1[6-9]|2[0-9]|3[01])\.""").containsMatchIn(host)
        }

        /** Streaming buffer caps: a hostile/broken gateway must not OOM the app. */
        const val MAX_STREAM_TOOL_CALLS = 64
        const val MAX_STREAM_TOOL_NAME_CHARS = 512
        const val MAX_STREAM_TOOL_ARGS_CHARS = 4_000_000
        const val MAX_STREAM_REASONING_CHARS = 2_000_000
        const val MAX_STREAM_REASONING_DETAILS = 1024

        /** Model families that reject `max_tokens` in favor of `max_completion_tokens`. */
        private val NEW_TOKEN_PARAM_MODELS = Regex("""^(o\d|gpt-5)""")

        fun usesMaxCompletionTokens(baseUrl: String, model: String): Boolean =
            PromptCachePolicy.isOpenAi(baseUrl) ||
                NEW_TOKEN_PARAM_MODELS.containsMatchIn(model.lowercase().trim())
    }
}
