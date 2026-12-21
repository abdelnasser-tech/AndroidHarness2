package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.TreeMap

/** Anthropic /v1/messages streaming with tool_use / tool_result blocks. */
class AnthropicProvider(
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
        val thinking = options.resolveThinking(config)
        val body = buildRequestBody(config, systemPrompt, messages, tools, options, thinking)
        val request = buildRequest(
            config,
            apiKey,
            body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()),
            options.copy(cacheKey = PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model)),
        )

        return flow {
            emit(StreamEvent.ThinkingConfigured(thinking.detail))
            parseStream(ProviderFactory.sseJson(request, ProviderHeaders.client(config, client)), config).collect { emit(it) }
        }
    }

    internal fun buildRequestBody(config: ProviderConfig, systemPrompt: String, messages: List<ChatMessage>,
        tools: List<ToolSchema>, options: RequestOptions,
        thinking: com.androidharness.app.agent.ThinkingSpecs.ResolvedThinking = options.resolveThinking(config)): JsonObject {
        val body = buildJsonObject {
            put("model", config.model)
            put("max_tokens", thinking.maxOutputTokens)
            put("stream", true)
            // Anthropic caps temperature at 1.0.
            options.temperature?.let { put("temperature", it.coerceIn(0.0, 1.0)) }
            when (thinking.spec.style) {
                com.androidharness.app.agent.ThinkingSpecs.Style.ADAPTIVE -> {
                    putJsonObject("thinking") {
                        put("type", if (thinking.level == com.androidharness.app.agent.ThinkingLevel.OFF) "disabled" else if (ModelsDev.providerKeyFor(config.baseUrl) == "deepseek") "enabled" else "adaptive")
                        if (thinking.level != com.androidharness.app.agent.ThinkingLevel.OFF && config.model.startsWith("claude-")) put("display", "summarized")
                    }
                    if (thinking.level != com.androidharness.app.agent.ThinkingLevel.OFF) {
                        putJsonObject("output_config") { put("effort", thinking.effort!!) }
                    }
                }
                com.androidharness.app.agent.ThinkingSpecs.Style.BUDGET -> {
                    putJsonObject("thinking") {
                        put("type", if (thinking.budget == 0) "disabled" else "enabled")
                        thinking.budget?.takeIf { it > 0 }?.let { put("budget_tokens", it) }
                    }
                }
                else -> {}
            }
            // Cache breakpoints, prefix order tools -> system -> messages.
            // Stable head may use 1h TTL; longer TTL must precede shorter,
            // so rolling history stays 5m. Minimum-length guard avoids
            // markers Anthropic silently skips or rejects on empty text.
            // Meta Messages is different: cache_control accepts only the
            // 5m TTL (1h would be rejected), no minimum cacheable length
            // is documented, and prompt_cache_key / prompt_cache_retention
            // are unknown top-level fields there. Pin ttl="5m" explicitly
            // instead of relying on an adapter default, never send 1h,
            // and do not apply Claude minimums to Muse models.
            // Cold one-off classes (title, improve, cold aside, automation,
            // vision) write no cache breakpoints: the write premium buys a
            // prefix nothing will read back. A warm aside routes as main
            // and keeps its breakpoints, which are how it reads the prefix.
            val writeBreakpoints = !PromptCachePolicy.isColdOneOff(options)
            val metaMessages = MetaCacheOrigin.isMetaMessages(config.baseUrl)
            val minCacheTokens = if (metaMessages) 0 else minCacheableTokens(config.model)
            val stableTtl1h = !metaMessages && supportsOneHourTtl(config)
            val toolsTokens = estimateTokens(tools.joinToString("") {
                it.name + it.description + it.parametersJson.toString()
            })
            val systemTokens = estimateTokens(systemPrompt)
            if (systemPrompt.isNotBlank()) putJsonArray("system") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", systemPrompt)
                    if (writeBreakpoints && systemPrompt.isNotBlank() && toolsTokens + systemTokens >= minCacheTokens) {
                        put("cache_control", cacheControl(stableTtl1h, explicitTtl5m = metaMessages))
                    }
                })
            }
            putJsonArray("messages") {
                // Volatile tail: merged into the last user turn by the
                // serializer, or standalone. Either way the rolling
                // breakpoint anchors on the last NON-ephemeral block so
                // volatile text is never written into the cache.
                val history = CompatHistory.normalize(messages)
                val serialized = serializeMessages(history, config)
                val hasTail = history.lastOrNull()?.ephemeral == true
                val prevRole = history.getOrNull(history.lastIndex - 1)?.role
                val tailMerged = hasTail && prevRole != null &&
                    prevRole != com.androidharness.app.core.Role.ASSISTANT
                val tailStandalone = hasTail && !tailMerged
                (if (writeBreakpoints) applyCacheBreakpoints(serialized,
                    ephemeralTailCount = if (tailStandalone) 1 else 0,
                    tailMergedLastBlocks = if (tailMerged) 1 else 0,
                    anchorTtl1h = stableTtl1h,
                    explicitTtl5m = metaMessages,
                    minPrefixTokens = minCacheTokens,
                    prefixTokensBeforeMessages = toolsTokens + systemTokens) else serialized).forEach { add(it) }
            }
            if (tools.isNotEmpty()) {
                // Preserve caller order: DeferredTools appends loaded schemas; re-sorting inserts mid-list and breaks prompt cache prefix.
                val sortedTools = tools
                // Anchor the tools breakpoint on tool_search (stable head end) so appending a loaded
                // schema does not move the marker off the previous last tool and rewrite its bytes.
                val breakpointIndex = sortedTools.indexOfFirst { it.name == "tool_search" }.takeIf { it >= 0 } ?: sortedTools.lastIndex
                putJsonArray("tools") {
                    sortedTools.forEachIndexed { index, schema ->
                        add(buildJsonObject {
                            put("name", schema.name)
                            put("description", schema.description)
                            put("input_schema", schema.parametersJson)
                            if (writeBreakpoints && index == breakpointIndex && toolsTokens >= minCacheTokens) {
                                put("cache_control", cacheControl(stableTtl1h, explicitTtl5m = metaMessages))
                            }
                        })
                    }
                }
            }
            // metadata.user_id is an abuse-detection identity, not a cache
            // routing key. Meta maps it to safety_identifier; Anthropic
            // documents it the same way. Send the stable per-install hashed
            // safety value on every request on this wire, never the session
            // cacheKey: that would rotate the identity per chat and leak the
            // session id. No prompt_cache_key, prompt_cache_retention,
            // safety_identifier, or user field is added on this wire;
            // unknown fields return HTTP 400 on Meta Messages.
            putJsonObject("metadata") { put("user_id", PromptCachePolicy.safetyIdentifier) }
        }

        return options.applyReasoningMapping(config, body)
    }

    internal fun parseStream(events: Flow<JsonElement>, config: ProviderConfig? = null): Flow<StreamEvent> = flow {
        // content block index -> (id, name, accumulated input json)
        val toolBlocks = TreeMap<Int, Triple<String, String, StringBuilder>>()
        val nativeBlocks = TreeMap<Int, MutableMap<String, JsonElement>>()
        val nativeInputs = mutableMapOf<Int, StringBuilder>()
        var uncachedTokens = 0
        var outputTokens = 0
        var pendingUsage: StreamEvent.Usage? = null
        var cachedTokens = 0
        var cacheReported = false
        var cacheWriteTokens = 0
        var stopReason: String? = null

        fun updateUsage(usage: JsonObject?) {
            if (usage == null) return
            usage["input_tokens"]?.jsonPrimitive?.intOrNull?.let { uncachedTokens = it }
            usage["output_tokens"]?.jsonPrimitive?.intOrNull?.let { outputTokens = it }
            usage["cache_read_input_tokens"]?.jsonPrimitive?.intOrNull?.let {
                cachedTokens = it
                cacheReported = true
            }
            val creation = usage["cache_creation_input_tokens"]?.jsonPrimitive?.intOrNull
                ?: usage["cache_creation"]?.jsonObjectOrAbsent()?.let { cc ->
                    (cc["ephemeral_5m_input_tokens"]?.jsonPrimitive?.intOrNull ?: 0) +
                        (cc["ephemeral_1h_input_tokens"]?.jsonPrimitive?.intOrNull ?: 0)
                }
            creation?.let { cacheWriteTokens = it; cacheReported = true }
            pendingUsage = StreamEvent.Usage(uncachedTokens + cachedTokens + cacheWriteTokens,
                outputTokens, cachedTokens, cacheWriteTokens, cacheReported)
        }

        events.mapNotNull { el ->
            val event = el as? JsonObject ?: return@mapNotNull null
            val type = event["type"]?.jsonPrimitive?.contentOrNull
            val blockIndex = event["index"]?.jsonPrimitive?.intOrNull
            if (blockIndex != null) {
                when (type) {
                    "content_block_start" -> event["content_block"]?.jsonObjectOrAbsent()?.let { nativeBlocks[blockIndex] = it.toMutableMap() }
                    "content_block_delta" -> {
                        val delta = event["delta"]?.jsonObjectOrAbsent()
                        val block = nativeBlocks[blockIndex]
                        if (delta != null && block != null) {
                            listOf("text", "thinking", "signature").forEach { key ->
                                delta[key]?.jsonPrimitive?.contentOrNull?.let { fragment ->
                                    block[key] = JsonPrimitive((block[key] as? JsonPrimitive)?.content.orEmpty() + fragment)
                                }
                            }
                            delta["partial_json"]?.jsonPrimitive?.contentOrNull?.let {
                                nativeInputs.getOrPut(blockIndex) { StringBuilder() }.append(it)
                            }
                        }
                    }
                    "content_block_stop" -> nativeInputs.remove(blockIndex)?.let { input ->
                        runCatching { json.parseToJsonElement(input.toString()) }.getOrNull()?.let {
                            nativeBlocks[blockIndex]?.set("input", it)
                        }
                    }
                }
            }
            when (type) {
                "message_start" -> {
                    updateUsage(event["message"]?.jsonObjectOrAbsent()?.get("usage")?.jsonObjectOrAbsent())
                    null
                }

                "content_block_start" -> {
                    val index = event["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val block = event["content_block"]?.jsonObjectOrAbsent() ?: return@mapNotNull null
                    if (block["type"]?.jsonPrimitive?.contentOrNull == "tool_use") {
                        val id = block["id"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: "toolu_${System.nanoTime()}"
                        val name = block["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        toolBlocks[index] = Triple(id, name, StringBuilder())
                        return@mapNotNull StreamEvent.ToolCallDelta(id, name, "")
                    }
                    null
                }

                "content_block_delta" -> {
                    val index = event["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val delta = event["delta"]?.jsonObjectOrAbsent() ?: return@mapNotNull null
                    when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                        "text_delta" -> delta["text"]?.jsonPrimitive?.contentOrNull
                            ?.let { StreamEvent.TextDelta(it) }

                        "thinking_delta" -> delta["thinking"]?.jsonPrimitive?.contentOrNull
                            ?.let { StreamEvent.ThinkingDelta(it) }

                        "input_json_delta" -> {
                            val fragment = delta["partial_json"]?.jsonPrimitive?.contentOrNull
                            val block = toolBlocks[index]
                            if (fragment == null || block == null) null else {
                                block.third.append(fragment)
                                StreamEvent.ToolCallDelta(block.first, block.second, fragment)
                            }
                        }

                        else -> null
                    }
                }

                "content_block_stop" -> {
                    val index = event["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val block = toolBlocks.remove(index) ?: return@mapNotNull null
                    val (id, name, args) = block
                    if (name.isBlank()) null
                    else StreamEvent.ToolCallReady(
                        ToolCallData(
                            id = id.ifBlank { "toolu_${System.nanoTime()}" },
                            name = name,
                            argumentsJson = args.toString().ifBlank { "{}" },
                        )
                    )
                }

                "message_delta" -> {
                    event["delta"]?.jsonObjectOrAbsent()?.get("stop_reason")
                        ?.jsonPrimitive?.contentOrNull?.let { stopReason = it }
                    // Counts are cumulative; keep the final snapshot, never add deltas.
                    updateUsage(event["usage"]?.jsonObjectOrAbsent())
                    null
                }

                "message_stop" -> StreamEvent.Done(stopReason)

                "error" -> StreamEvent.Failure(
                    event["error"]?.jsonObjectOrAbsent()?.get("message")?.jsonPrimitive?.contentOrNull
                        ?: "Anthropic stream error",
                    code = providerErrorStatus(event["error"]?.jsonObjectOrAbsent()),
                    errorCode = providerErrorCode(event["error"]?.jsonObjectOrAbsent()),
                )

                else -> null
            }
        }.collect { event ->
            if (event is StreamEvent.Done) {
                pendingUsage?.let { emit(it) }
                pendingUsage = null
                if (config != null && nativeBlocks.isNotEmpty()) emit(StreamEvent.ResponseState(
                    com.androidharness.app.core.ProviderMessageState.of(config, "anthropic", nativeBlocks.values.map(::JsonObject))))
            }
            emit(event)
        }
        // Some gateways close cleanly without a message_stop event.
        pendingUsage?.let { emit(it) }
    }

    // ------------------------------------------------------------------
    // Prompt caching
    // ------------------------------------------------------------------

    /**
     * Places the conversation cache breakpoints (Anthropic allows 4 in total;
     * system prompt and tool schemas already carry two).
     *
     * 1. A ROLLING breakpoint on the final message. Every request writes the
     *    whole conversation-so-far into the cache; the next request appends
     *    new messages and reads that entry back for the entire prefix. This is
     *    what keeps hit rates in the high 90s on long sessions.
     * 2. A STABLE breakpoint on the first user message. If the rolling entry
     *    expires (~5 min idle), the prefix up to the first user message stays
     *    cached, so a stale session degrades to a partial hit instead of a
     *    full miss.
     */
    internal fun applyCacheBreakpoints(
        messages: List<JsonObject>,
        ephemeralTailCount: Int = 0,
        tailMergedLastBlocks: Int = 0,
        anchorTtl1h: Boolean = false,
        explicitTtl5m: Boolean = false,
        minPrefixTokens: Int = 0,
        prefixTokensBeforeMessages: Int = 0,
    ): List<JsonObject> {
        if (messages.isEmpty()) return messages
        val last = (messages.lastIndex - ephemeralTailCount).coerceAtLeast(0)
        // Rolling breakpoint walks back past thinking-only trailing messages.
        val rolling = (last downTo 0).firstOrNull { hasCacheableBlock(messages[it]) } ?: -1
        if (rolling < 0) return messages
        // Stable anchor: first real user message, never a compaction note.
        val firstUser = messages.indices.firstOrNull { i ->
            i < rolling &&
                messages[i]["role"]?.jsonPrimitive?.contentOrNull == "user" &&
                !isCompactionNote(messages[i]) && hasCacheableBlock(messages[i])
        } ?: -1
        fun prefixTokensThrough(index: Int): Int =
            prefixTokensBeforeMessages + messages.take(index + 1).sumOf { estimateTokens(it.toString()) }
        return messages.mapIndexed { index, msg ->
            when {
                index == rolling && prefixTokensThrough(index) >= minPrefixTokens ->
                    withCacheBreakpoint(msg, skipLastBlocks = if (index == last) tailMergedLastBlocks else 0,
                        explicitTtl5m = explicitTtl5m)
                index == firstUser && prefixTokensThrough(index) >= minPrefixTokens ->
                    withCacheBreakpoint(msg, ttl1h = anchorTtl1h, explicitTtl5m = explicitTtl5m)
                else -> msg
            }
        }
    }

    internal fun hasCacheableBlock(msg: JsonObject): Boolean =
        when (val content = msg["content"]) {
            is JsonPrimitive -> content.content.isNotBlank()
            is JsonArray -> content.any { el ->
                el is JsonObject &&
                    el["type"]?.jsonPrimitive?.contentOrNull !in setOf("thinking", "redacted_thinking") &&
                    !(el["type"]?.jsonPrimitive?.contentOrNull == "text" &&
                        el["text"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
            }
            else -> false
        }

    internal fun isCompactionNote(msg: JsonObject): Boolean {
        val text = when (val content = msg["content"]) {
            is JsonPrimitive -> content.content
            is JsonArray -> content.filterIsInstance<JsonObject>()
                .firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "text" }
                ?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            else -> ""
        }
        return text.startsWith("[Auto-compacted context:") ||
            text.startsWith("[Context compacted:") ||
            text.startsWith("[Note recorded by the app")
    }

    internal fun estimateTokens(text: String): Int = (text.length + 3) / 4

    /** Minimum cacheable prompt length by model, Anthropic docs 2026-12-19. */
    internal fun minCacheableTokens(model: String): Int {
        val m = model.lowercase()
        return when {
            listOf("fable-5", "mythos-5", "opus-5", "sonnet-5-5", "sonnet-5.5",
                "haiku-5-5", "haiku-5.5").any { m.contains(it) } -> 512
            m.contains("mythos-preview") || m.contains("opus-4-7") || m.contains("opus-4.7") -> 2048
            m.contains("opus-4-6") || m.contains("opus-4.6") || m.contains("opus-4-5") ||
                m.contains("opus-4.5") || m.contains("haiku-4-5") || m.contains("haiku-4.5") -> 4096
            m.contains("opus-4-8") || m.contains("opus-4.8") || m.contains("opus-4-1") ||
                m.contains("opus-4.1") || m.contains("sonnet-5") || m.contains("sonnet-4-6") ||
                m.contains("sonnet-4.6") -> 1024
            else -> 4096
        }
    }

    /** 1h TTL only to the exact Anthropic HTTPS host (root base) with a Claude model. */
    internal fun supportsOneHourTtl(config: ProviderConfig): Boolean =
        config.model.lowercase().startsWith("claude-") &&
            PromptCachePolicy.isExactHttpsHost(config.baseUrl, "api.anthropic.com") &&
            runCatching {
                java.net.URI(config.baseUrl.trim()).path.orEmpty().trimEnd('/').isEmpty()
            }.getOrDefault(false)

    internal fun cacheControl(ttl1h: Boolean, explicitTtl5m: Boolean = false): JsonObject = buildJsonObject {
        put("type", "ephemeral")
        // Meta Messages supports only ttl="5m"; 1h is Anthropic-host only
        // and the two must never combine. Non-Meta gateways keep the
        // omitted-ttl form they already accept.
        if (ttl1h) put("ttl", "1h") else if (explicitTtl5m) put("ttl", "5m")
    }

    /** Returns [msg] with `cache_control: ephemeral` on its last cacheable block. */
    internal fun withCacheBreakpoint(msg: JsonObject, skipLastBlocks: Int = 0, ttl1h: Boolean = false,
        explicitTtl5m: Boolean = false): JsonObject {
        val content = msg["content"] ?: return msg
        val marked: JsonElement = when (content) {
            is JsonPrimitive -> if (skipLastBlocks > 0 || content.content.isBlank()) return msg else buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", content.content)
                    put("cache_control", cacheControl(ttl1h, explicitTtl5m))
                })
            }

            is JsonArray -> {
                // Anthropic rejects cache_control on thinking blocks; anchor on
                // the last ordinary block (text / tool_use / tool_result / image).
                val eligibleUntil = content.size - skipLastBlocks
                val anchor = (eligibleUntil - 1 downTo 0).firstOrNull { i ->
                    val el = content[i]
                    el is JsonObject &&
                        el["type"]?.jsonPrimitive?.contentOrNull !in setOf("thinking", "redacted_thinking") &&
                        !(el["type"]?.jsonPrimitive?.contentOrNull == "text" &&
                            el["text"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
                } ?: -1
                if (anchor < 0) return msg
                JsonArray(content.mapIndexed { i, el ->
                    if (i == anchor && el is JsonObject && !el.containsKey("cache_control")) {
                        JsonObject(
                            el.toMutableMap() +
                                ("cache_control" to cacheControl(ttl1h, explicitTtl5m))
                        )
                    } else el
                })
            }

            else -> return msg
        }
        return JsonObject(msg.toMutableMap() + ("content" to marked))
    }

    internal fun serializeMessages(messages: List<ChatMessage>, config: ProviderConfig? = null): List<JsonObject> {
        val out = ArrayList<JsonObject>(messages.size)
        var i = 0
        while (i < messages.size) {
            when (messages[i].role) {
                Role.USER -> {
                    val m = messages[i]
                    // Ephemeral volatile tail must not create a second
                    // consecutive user turn; merge as an extra text block
                    // into the preceding user/tool-result message.
                    if (m.ephemeral && m.text.isBlank() && m.imageData.isEmpty()) { i++; continue }
                    if (m.ephemeral && out.isNotEmpty() &&
                        out.last()["role"]?.jsonPrimitive?.contentOrNull == "user") {
                        val prev = out.removeLast()
                        val tailBlock = buildJsonObject {
                            put("type", "text")
                            put("text", m.text)
                        }
                        val merged = when (val prevContent = prev["content"]) {
                            is JsonPrimitive -> buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", prevContent.content)
                                })
                                add(tailBlock)
                            }
                            is JsonArray -> JsonArray(prevContent.toMutableList() + tailBlock)
                            else -> buildJsonArray { add(tailBlock) }
                        }
                        out += buildJsonObject {
                            put("role", "user")
                            put("content", merged)
                        }
                        i++
                        continue
                    }
                    if (m.imageData.isEmpty() && m.text.isBlank()) { i++; continue }
                    out += if (m.imageData.isEmpty()) {
                        // Always a content array, never a bare string: the
                        // ephemeral tail merges by appending a block, and
                        // the cache breakpoint marks a block. If a plain
                        // turn were a string, both would flip its shape
                        // for one request and flip it back the next,
                        // rewriting its bytes in the cached prefix.
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", m.text)
                                })
                            }
                        }
                    } else {
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                m.imageData.forEach { image ->
                                    add(buildJsonObject {
                                        put("type", "image")
                                        putJsonObject("source") {
                                            put("type", "base64")
                                            put("media_type", image.mime)
                                            put("data", image.base64)
                                        }
                                    })
                                }
                                if (m.text.isNotBlank()) add(buildJsonObject {
                                    put("type", "text")
                                    put("text", m.text)
                                })
                            }
                        }
                    }
                    i++
                }

                Role.ASSISTANT -> {
                    val m = messages[i]
                    // An empty assistant turn serializes to an empty content
                    // array, which this wire rejects. Native state is the
                    // only reason to keep a textless, call-less turn.
                    if (m.text.isBlank() && m.toolCalls.isEmpty() &&
                        m.generation.state?.items.isNullOrEmpty()) { i++; continue }
                    out += buildJsonObject {
                        put("role", "assistant")
                        val native = config?.let { cfg -> m.generation.state?.takeIf { it.matches(cfg, "anthropic", m) } }
                            ?.takeIf { state ->
                                // Replay native blocks only when their tool_use
                                // ids are exactly this message's tool calls.
                                // A stale or corrupt state would otherwise
                                // resurrect unpaired tool_use blocks.
                                val nativeIds = state.items
                                    .filter { it["type"]?.jsonPrimitive?.contentOrNull == "tool_use" }
                                    .map { it["id"]?.jsonPrimitive?.contentOrNull }
                                nativeIds == m.toolCalls.map { it.id } && state.items.isNotEmpty()
                            }
                        if (native != null) put("content", JsonArray(native.items))
                        else putJsonArray("content") {
                            if (m.text.isNotBlank()) {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", m.text)
                                })
                            }
                            m.toolCalls.forEach { call ->
                                add(buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", call.id)
                                    put("name", call.name)
                                    put("input", runCatching {
                                        json.parseToJsonElement(call.argumentsJson)
                                    }.getOrElse { buildJsonObject {} })
                                })
                            }
                        }
                    }
                    i++
                }

                Role.TOOL -> {
                    // Anthropic requires tool results grouped into a single user message
                    val parts = buildJsonArray {
                        while (i < messages.size && messages[i].role == Role.TOOL) {
                            val t = messages[i]
                            add(buildJsonObject {
                                put("type", "tool_result")
                                put("tool_use_id", t.toolCallId ?: "")
                                if (t.imageData.isEmpty()) {
                                    put("content", t.text)
                                } else {
                                    putJsonArray("content") {
                                        if (t.text.isNotBlank()) {
                                            add(buildJsonObject {
                                                put("type", "text")
                                                put("text", t.text)
                                            })
                                        }
                                        t.imageData.forEach { image ->
                                            add(buildJsonObject {
                                                put("type", "image")
                                                putJsonObject("source") {
                                                    put("type", "base64")
                                                    put("media_type", image.mime)
                                                    put("data", image.base64)
                                                }
                                            })
                                        }
                                    }
                                }
                                if (t.isError) put("is_error", true)
                            })
                            i++
                        }
                    }
                    out += buildJsonObject {
                        put("role", "user")
                        put("content", parts)
                    }
                }

                Role.SYSTEM -> {
                    // History system notes ride as labeled user text, never
                    // as a second system prompt. The label also lets the
                    // cache anchor skip compaction notes.
                    val m = messages[i]
                    if (m.text.isNotBlank()) out += buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", "[Note recorded by the app earlier in this conversation]\n" + m.text)
                            })
                        }
                    }
                    i++
                }
            }
        }
        return out
    }

    internal fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        body: RequestBody,
        options: RequestOptions,
    ): Request {
        val requestBuilder = Request.Builder()
            .url(MetaCacheOrigin.messagesUrl(config.baseUrl)
                ?: (canonicalBaseUrl(config.baseUrl) + "/v1/messages"))
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
        // Session header only to the exact opencode.ai HTTPS host.
        if (HarnessProvider.isOpenCode(config.baseUrl)) {
            HarnessProvider.withSession(requestBuilder, options.cacheKey)
        }
        return ProviderHeaders.apply(requestBuilder, config, options.debugAttempt, options.debugKeySlot, options.debugGroup, options.cacheKey).post(body).build()
    }
}
