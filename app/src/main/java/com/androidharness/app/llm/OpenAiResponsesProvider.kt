package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImagePayloadValidator
import com.androidharness.app.core.ResponsesImageSlot
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody

/**
 * OpenAI's Responses API (`POST /v1/responses`), the newer gpt-5/o-series
 * API where reasoning is a first-class object (`reasoning.effort` + streamed
 * summary), tools are flattened function items, and the whole request can be
 * serverless (`store: false`). Some newer OpenAI models are only available
 * here, not on /chat/completions. For all OpenAI-compatible gateways nothing
 * changes, they keep using [OpenAiCompatProvider].
 */
class OpenAiResponsesProvider(
    @Suppress("unused") private val client: OkHttpClient,
    @Suppress("unused") private val json: Json,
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
            body.toStreamingRequestBody(),
            options.copy(cacheKey = PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model)),
        )

        // Function-call fragments accumulate by item id: (call id, name, args)
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()

        return flow {
            // Usage lands once on response.completed, hold it and emit after
            // the stream so each request tallies exactly once.
            var pendingUsage: StreamEvent.Usage? = null
            var failed = false
            val reasoningItems = linkedMapOf<String, JsonObject>()
            // Readable summary text already streamed, per reasoning item part,
            // so done/item payloads can fill gaps without duplicating deltas.
            val reasoningStreamed = mutableMapOf<String, StringBuilder>()
            val textStreamed = mutableMapOf<String, StringBuilder>()
            emit(StreamEvent.ThinkingConfigured(thinking.detail))
            ProviderFactory.sseJson(request, ProviderHeaders.client(config, client)).collect { el ->
                val event = el as? JsonObject
                val item = event?.get("item") as? JsonObject
                if (event?.get("type")?.jsonPrimitive?.contentOrNull == "response.output_item.done" &&
                    item?.get("type")?.jsonPrimitive?.contentOrNull == "reasoning") {
                    reasoningItems[item["id"]?.jsonPrimitive?.contentOrNull ?: reasoningItems.size.toString()] = item
                }
                (event?.get("response") as? JsonObject)?.get("output")?.jsonArrayOrAbsent()?.forEach { output ->
                    val obj = output as? JsonObject ?: return@forEach
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "reasoning")
                        reasoningItems[obj["id"]?.jsonPrimitive?.contentOrNull ?: reasoningItems.size.toString()] = obj
                }
                parseEvent(el, acc, reasoningStreamed, textStreamed).forEach { event ->
                    // A Failure is final for this attempt: a trailing
                    // response.completed must not revive it with Done,
                    // text, or tool calls. Usage still counts for cost.
                    if (failed && event !is StreamEvent.Usage) return@forEach
                    if (event is StreamEvent.Failure) failed = true
                    if (event is StreamEvent.Usage) pendingUsage = event else emit(event)
                }
            }
            pendingUsage?.let { usage ->
                if (PromptCachePolicy.isMeta(config.baseUrl)) {
                    val ratio = if (usage.inputTokens > 0) usage.cachedInputTokens * 100.0 / usage.inputTokens else 0.0
                    runCatching {
                        android.util.Log.i(
                            "HarnessCache",
                            "meta usage model=${config.model} api=responses class=${options.cacheClass} " +
                                "burst60s=${PromptCachePolicy.recordBurst(config.model + ':' + options.cacheClass)} " +
                                "input=${usage.inputTokens} cached=${usage.cachedInputTokens} ratio=${"%.1f".format(ratio)}%",
                        )
                    }
                }
                emit(usage)
            }
            if (!failed && reasoningItems.isNotEmpty()) emit(StreamEvent.ResponseState(
                com.androidharness.app.core.ProviderMessageState.of(config, "responses", reasoningItems.values.toList())))
            // Defensive flush: a stream that ends without output_item.done.
            // Never after a failure: partial calls from a filtered or
            // failed response must not execute.
            if (!failed) drainAccumulated(acc)?.let { emit(it) }
        }
    }

    // ------------------------------------------------------------------
    // Request building (pure, unit-tested)

    internal fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        body: RequestBody,
        options: RequestOptions,
    ): Request {
        val requestBuilder = Request.Builder()
            .url((MetaCacheOrigin.normalize(config.baseUrl) ?: canonicalBaseUrl(config.baseUrl)) + "/responses")
            .header("Authorization", "Bearer $apiKey")
        // Session header only to the exact opencode.ai HTTPS host.
        if (HarnessProvider.isOpenCode(config.baseUrl)) {
            HarnessProvider.withSession(requestBuilder, options.cacheKey)
        }
        return ProviderHeaders.apply(requestBuilder, config, options.debugAttempt, options.debugKeySlot, options.debugGroup, options.cacheKey).post(body).build()
    }

    internal fun buildRequestBody(
        config: ProviderConfig,
        systemPrompt: String,
        messages: List<ChatMessage>,
        tools: List<ToolSchema>,
        options: RequestOptions,
        thinking: com.androidharness.app.agent.ThinkingSpecs.ResolvedThinking = options.resolveThinking(config),
    ): JsonObject = options.applyReasoningMapping(config, buildJsonObject {
        put("model", config.model)
        put("stream", true)
        // Stateless: we resend full history every request, so nothing is kept server-side.
        put("store", false)
        put("max_output_tokens", thinking.maxOutputTokens)
        options.temperature?.let { put("temperature", it) }
        put("instructions", systemPrompt)
        if (PromptCachePolicy.isMeta(config.baseUrl)) {
            // Constant app+model key, sent even without a session key so
            // auxiliary calls share the same sticky routing. No legacy
            // "user" field; retention is documented on this wire.
            if (options.cacheStrip < 2) {
                put("prompt_cache_key", PromptCachePolicy.metaKey(
                    config.model, "responses", options.cacheRoutingClass ?: options.cacheClass,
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
                // Stable derived identity when no session id was supplied;
                // cold one-offs get a distinct suffix from the main slot.
                val cleanKey = PromptCachePolicy.effectiveSessionKey(options, systemPrompt, config.model)
                put("prompt_cache_key", cleanKey)
                if (PromptCachePolicy.supportsLegacyUserField(config.baseUrl)) {
                    put("user", "pc_$cleanKey")
                }
            }
            // Cache lifetime, exact OpenAI host only: documented pre-5.6
            // models get prompt_cache_retention 24h, GPT-5.6 and later
            // get prompt_cache_options ttl instead and never the legacy
            // field. OpenRouter and every other gateway get neither.
            // Strip level 1 removes it.
            if (options.cacheStrip < 1 && PromptCachePolicy.wantsRetention(options)) {
                if (PromptCachePolicy.supportsOpenAiRetention(
                        ProviderType.OPENAI_RESPONSES, config.baseUrl, config.model)) {
                    put("prompt_cache_retention", "24h")
                } else {
                    PromptCachePolicy.openAiCacheOptionsTtl(
                        ProviderType.OPENAI_RESPONSES, config.baseUrl, config.model,
                    )?.let { ttl -> putJsonObject("prompt_cache_options") { put("ttl", ttl) } }
                }
            }
        }
        // Meta reasoning is private: raw chain of thought is never returned
        // as text, and Chat Completions redacts reasoning_content to empty
        // for external callers. The only readable form is a Responses
        // reasoning summary, so request one on Meta even when effort is
        // left at the model default (Ember/Wonder default to max).
        val metaSummary = PromptCachePolicy.isMeta(config.baseUrl) && thinking.effort != "none"
        // Strip level 3 removes the reasoning summary field. With no
        // explicit effort there is then no reasoning object at all, rather
        // than an empty one, and no encrypted-content include either.
        val summaryStripped = PromptCachePolicy.isMeta(config.baseUrl) && options.cacheStrip >= 3
        if (thinking.effort != null || (metaSummary && !summaryStripped)) {
            putJsonObject("reasoning") {
                thinking.effort?.let { put("effort", it) }
                if (thinking.effort != "none" && !summaryStripped) put(
                    "summary",
                    if (metaSummary) options.metaReasoningSummary.wireValue else "auto",
                )
            }
            if (thinking.effort != "none") putJsonArray("include") { add(kotlinx.serialization.json.JsonPrimitive("reasoning.encrypted_content")) }
        }
        putJsonArray("input") {
            serializeMessages(CompatHistory.normalize(messages), config).forEach { add(it) }
        }
        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                tools.forEach { schema ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("name", schema.name)
                        put("description", schema.description)
                        put("parameters", schema.parametersJson)
                        put("strict", false)
                    })
                }
            }
        }
    })

    /**
     * Whole-history serialization. Tool result images are deferred until
     * after every function_call_output of the exchange: a user image item
     * interleaved between parallel outputs breaks strict pairing checks
     * and returns a generic HTTP 400. The deferred item labels each image
     * with its tool_call_id in attachment order.
     */
    internal fun serializeMessages(messages: List<ChatMessage>, config: ProviderConfig): List<JsonObject> =
        Companion.serializeMessages(messages, config)

    // ------------------------------------------------------------------
    // Stream parsing (pure given the accumulator, unit-tested)

    /**
     * Parses one SSE payload (Responses event types ride in the `type` field)
     * against the function-call accumulator; returns every event it carries.
     */
    internal fun parseEvent(
        el: kotlinx.serialization.json.JsonElement,
        acc: LinkedHashMap<String, Triple<String, String, StringBuilder>>,
        reasoningStreamed: MutableMap<String, StringBuilder> = mutableMapOf(),
        textStreamed: MutableMap<String, StringBuilder> = mutableMapOf(),
    ): List<StreamEvent> {
        val event = el as? JsonObject ?: return emptyList()

        event["error"]?.jsonObjectOrAbsent()?.let { err ->
            val message = err["message"]?.jsonPrimitive?.contentOrNull ?: "Upstream server error"
            return listOf(StreamEvent.Failure(message, code = providerErrorStatus(err), errorCode = providerErrorCode(err)))
        }

        val type = event["type"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val events = mutableListOf<StreamEvent>()
        when {
            type == "response.failed" -> {
                val response = event["response"]?.jsonObjectOrAbsent()
                // Failed attempts can still bill input/cache; surface usage before failure.
                response?.get("usage")?.jsonObjectOrAbsent()?.let { usage -> events += responsesUsage(usage) }
                val message = response?.get("error")?.jsonObjectOrAbsent()
                    ?.get("message")?.jsonPrimitive?.contentOrNull ?: "Request failed"
                val error = response?.get("error")?.jsonObjectOrAbsent()
                events += StreamEvent.Failure(message, code = providerErrorStatus(error), errorCode = providerErrorCode(error))
            }

            // Streamed refusal part: terminal policy failure, emitted
            // once (marker in textStreamed). Dropping it would leave an
            // empty answer, and the engine's empty-answer nudge would
            // resend the identical filtered payload.
            type == "response.refusal.delta" || type == "response.refusal.done" -> {
                val marker = textStreamed.getOrPut("refusal") { StringBuilder() }
                if (marker.isEmpty()) {
                    marker.append("seen")
                    acc.clear()
                    events += PolicyBlock.streamedFailure(
                        signal = "streamed refusal",
                        detail = event["delta"]?.jsonPrimitive?.contentOrNull
                            ?: event["refusal"]?.jsonPrimitive?.contentOrNull,
                    )
                }
            }

            type == "response.output_text.delta" ->
                event["delta"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { fragment ->
                        textStreamed.getOrPut(textPartKey(event)) { StringBuilder() }.append(fragment)
                        events += StreamEvent.TextDelta(fragment)
                    }

            // Final answer text can arrive only in the done event or the
            // completed output item when deltas are absent; emit the part
            // not already streamed so compaction never sees an empty summary
            // for a reply that actually contained text. Reasoning summary
            // text is never counted as answer text.
            type == "response.output_text.done" ->
                event["text"]?.jsonPrimitive?.contentOrNull
                    ?.let { full -> reasoningRemainder(textStreamed, textPartKey(event), full) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { events += StreamEvent.TextDelta(it) }

            // Reasoning summaries stream as their own item type. This is the
            // only readable reasoning Meta returns; the raw chain of thought
            // stays private and travels only as encrypted_content.
            type == "response.reasoning_summary_text.delta" || type == "response.reasoning_text.delta" ->
                event["delta"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { fragment ->
                        reasoningStreamed.getOrPut(reasoningPartKey(event, type)) { StringBuilder() }.append(fragment)
                        events += StreamEvent.ThinkingDelta(fragment)
                    }

            // Some servers send no deltas and deliver the summary only in the
            // done event. Emit whatever part of the full text has not already
            // streamed, never a duplicate of it.
            type == "response.reasoning_summary_text.done" || type == "response.reasoning_text.done" ->
                event["text"]?.jsonPrimitive?.contentOrNull
                    ?.let { full -> reasoningRemainder(reasoningStreamed, reasoningPartKey(event, type), full, dedupeAcrossKeys = true) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { events += StreamEvent.ThinkingDelta(it) }

            // Part-done events carry the finished summary part in part.text
            // with no separate text.done on some servers.
            type == "response.reasoning_summary_part.done" || type == "response.reasoning_text_part.done" ->
                event["part"]?.jsonObjectOrAbsent()?.get("text")?.jsonPrimitive?.contentOrNull
                    ?.let { full -> reasoningRemainder(reasoningStreamed, reasoningPartKey(event, type), full, dedupeAcrossKeys = true) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { events += StreamEvent.ThinkingDelta(it) }

            type == "response.output_item.added" -> {
                val item = event["item"]?.jsonObjectOrAbsent()
                if (item?.get("type")?.jsonPrimitive?.contentOrNull == "function_call") {
                    val itemId = item["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val callId = item["call_id"]?.jsonPrimitive?.contentOrNull ?: itemId
                    val name = item["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    acc[itemId] = Triple(callId, name, StringBuilder())
                    events += StreamEvent.ToolCallDelta(callId, name, "")
                }
            }

            type == "response.function_call_arguments.delta" -> {
                val itemId = event["item_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                event["delta"]?.jsonPrimitive?.contentOrNull
                    ?.let { fragment ->
                        acc[itemId]?.let { entry ->
                            entry.third.append(fragment)
                            events += StreamEvent.ToolCallDelta(entry.first, entry.second, fragment)
                        }
                    }
            }

            type == "response.output_item.done" -> {
                val item = event["item"]?.jsonObjectOrAbsent()
                if (item?.get("type")?.jsonPrimitive?.contentOrNull == "message") {
                    events += messageItemText(item, textStreamed)
                }
                if (item?.get("type")?.jsonPrimitive?.contentOrNull == "reasoning") {
                    // Finished reasoning item carries summary[] (readable) and
                    // encrypted_content (opaque, never displayed). Fill any
                    // summary text the delta stream missed.
                    events += reasoningItemText(item, reasoningStreamed)
                }
                if (item?.get("type")?.jsonPrimitive?.contentOrNull == "function_call") {
                    val itemId = item["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val entry = acc[itemId]
                    if (entry != null && entry.third.isEmpty()) {
                        // Some servers never stream argument deltas; the
                        // finished item carries the full body.
                        item["arguments"]?.jsonPrimitive?.contentOrNull
                            ?.let { entry.third.append(it) }
                    }
                }
            }

            type == "response.completed" || type == "response.incomplete" -> {
                val response = event["response"]?.jsonObjectOrAbsent()
                response?.get("output")?.jsonArrayOrAbsent()?.forEach { output ->
                    val obj = output as? JsonObject ?: return@forEach
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "reasoning")
                        events += reasoningItemText(obj, reasoningStreamed)
                    if (obj["type"]?.jsonPrimitive?.contentOrNull == "message")
                        events += messageItemText(obj, textStreamed)
                }
                response?.get("usage")?.jsonObjectOrAbsent()?.let { usage -> events += responsesUsage(usage) }
                val reason = if (type == "response.incomplete") {
                    response?.get("incomplete_details")?.jsonObjectOrAbsent()
                        ?.get("reason")?.jsonPrimitive?.contentOrNull ?: "incomplete"
                } else {
                    "stop"
                }
                // A refusal part above, or an incomplete reason of
                // content_filter, is a policy block: partial tool calls
                // are discarded and no Done follows the failure.
                val filtered = reason.lowercase() == "content_filter"
                if (filtered && events.none { it is StreamEvent.Failure }) {
                    events += PolicyBlock.streamedFailure(signal = "incomplete: content_filter")
                }
                if (events.any { it is StreamEvent.Failure }) {
                    acc.clear()
                } else {
                    drainAccumulated(acc)?.let { events += it }
                    events += StreamEvent.Done(reason)
                }
            }
        }
        return events
    }


    private fun textPartKey(event: JsonObject): String {
        val itemId = event["item_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val index = event["content_index"]?.jsonPrimitive?.intOrNull ?: 0
        return "$itemId:text:$index"
    }

    /** Answer text from a finished message item, minus what already streamed. */
    private fun messageItemText(
        item: JsonObject,
        textStreamed: MutableMap<String, StringBuilder>,
    ): List<StreamEvent> {
        val itemId = item["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val events = mutableListOf<StreamEvent>()
        item["content"]?.jsonArrayOrAbsent()?.forEachIndexed { index, part ->
            val obj = part as? JsonObject ?: return@forEachIndexed
            val partType = obj["type"]?.jsonPrimitive?.contentOrNull
            if (partType == "refusal") {
                // Finished refusal part with no refusal delta seen:
                // same terminal failure, once.
                val marker = textStreamed.getOrPut("refusal") { StringBuilder() }
                if (marker.isEmpty()) {
                    marker.append("seen")
                    events += PolicyBlock.streamedFailure(
                        signal = "streamed refusal",
                        detail = obj["refusal"]?.jsonPrimitive?.contentOrNull,
                    )
                }
                return@forEachIndexed
            }
            if (partType != "output_text" && partType != "text") return@forEachIndexed
            val full = obj["text"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
            val remainder = reasoningRemainder(textStreamed, "$itemId:text:$index", full)
            if (remainder.isNotEmpty()) events += StreamEvent.TextDelta(remainder)
        }
        return events
    }

    /** Identity of one streamed reasoning part: item plus summary/content index. */
    private fun reasoningPartKey(event: JsonObject, type: String): String {
        val itemId = event["item_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val kind = if ("summary" in type) "summary" else "content"
        val index = event["summary_index"]?.jsonPrimitive?.intOrNull
            ?: event["content_index"]?.jsonPrimitive?.intOrNull ?: 0
        return "$itemId:$kind:$index"
    }

    /**
     * The part of [full] not already streamed under [key]. Records [full] as
     * streamed either way, so a later item/completed payload cannot repeat it.
     */
    private fun reasoningRemainder(
        streamed: MutableMap<String, StringBuilder>,
        key: String,
        full: String,
        dedupeAcrossKeys: Boolean = false,
    ): String {
        val seen = streamed.getOrPut(key) { StringBuilder() }
        // Detailed summaries repeat cumulative text under new part keys and
        // item ids between delta, done, item and completed events. Suppress
        // text another part already streamed; emit only a true suffix.
        val cross = if (dedupeAcrossKeys) streamed.entries
            .filter { it.key != key && it.value.isNotEmpty() }
            .map { it.value.toString() }
            .maxByOrNull { it.length } else null
        val remainder = when {
            cross != null && cross.contains(full.trim()) && full.isNotBlank() -> ""
            seen.isEmpty() && cross != null && full.startsWith(cross) -> full.substring(cross.length)
            seen.isEmpty() -> full
            full.startsWith(seen.toString()) -> full.substring(seen.length)
            else -> ""
        }
        if (full.length > seen.length) {
            seen.setLength(0)
            seen.append(full)
        }
        return remainder
    }

    /**
     * Readable text from a finished reasoning item: summary parts first,
     * reasoning_text content parts when no summary exists. Encrypted content
     * is opaque replay state and is never surfaced as thoughts.
     */
    private fun reasoningItemText(
        item: JsonObject,
        streamed: MutableMap<String, StringBuilder>,
    ): List<StreamEvent> {
        val itemId = item["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val summary = item["summary"]?.jsonArrayOrAbsent().orEmpty()
        val parts = if (summary.isNotEmpty()) summary.mapIndexed { index, part ->
            "$itemId:summary:$index" to (part as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
        } else item["content"]?.jsonArrayOrAbsent().orEmpty().mapIndexed { index, part ->
            val obj = part as? JsonObject
            val text = obj?.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "reasoning_text" }
                ?.get("text")?.jsonPrimitive?.contentOrNull
            "$itemId:content:$index" to text
        }
        return parts.mapNotNull { (key, text) ->
            text?.let { reasoningRemainder(streamed, key, it, dedupeAcrossKeys = true) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { StreamEvent.ThinkingDelta(it) }
        }
    }

    private fun responsesUsage(usage: JsonObject): StreamEvent.Usage {
        val input = usage["input_tokens"]?.jsonPrimitive?.intOrNull
            ?: usage["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val output = usage["output_tokens"]?.jsonPrimitive?.intOrNull
            ?: usage["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val details = usage["input_tokens_details"]?.jsonObjectOrAbsent()
            ?: usage["prompt_tokens_details"]?.jsonObjectOrAbsent()
        val cached = details?.get("cached_tokens")?.jsonPrimitive?.intOrNull
            ?: details?.get("cache_read_input_tokens")?.jsonPrimitive?.intOrNull
            ?: usage["cached_tokens"]?.jsonPrimitive?.intOrNull
            ?: usage["cache_read_input_tokens"]?.jsonPrimitive?.intOrNull
            ?: usage["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
        val cacheWrite = details?.get("cache_creation_input_tokens")?.jsonPrimitive?.intOrNull
            ?: usage["cache_creation_input_tokens"]?.jsonPrimitive?.intOrNull
        return StreamEvent.Usage(input, output, cached ?: 0, cacheWrite ?: 0,
            cacheReported = cached != null || cacheWrite != null,
            reasoningTokens = usage["output_tokens_details"]?.jsonObjectOrAbsent()?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull)
    }

    /** Materializes accumulated function calls into tool-call events and clears [acc]. */
    private fun drainAccumulated(
        acc: LinkedHashMap<String, Triple<String, String, StringBuilder>>,
    ): StreamEvent? {
        val calls = acc.values.mapNotNull { (callId, name, args) ->
            if (name.isBlank()) null
            else ToolCallData(
                id = callId.ifBlank { "call_${System.nanoTime()}" },
                name = name,
                argumentsJson = args.toString().ifBlank { "{}" },
            )
        }
        acc.clear()
        return when {
            calls.size == 1 -> StreamEvent.ToolCallReady(calls.first())
            calls.size > 1 -> StreamEvent.ToolCallBatch(calls)
            else -> null
        }
    }

    companion object {
        private data class SerializedEntry(
            val item: JsonObject,
            val imageSlots: List<Pair<Int, ImageData>> = emptyList(),
        )

        internal fun serializeMessages(messages: List<ChatMessage>, config: ProviderConfig): List<JsonObject> =
            serializeEntries(messages, config).second.items

        /**
         * Exact Responses input/content slots for invalid-image 400
         * recovery. Static and pure: callers must not allocate an
         * OkHttpClient (or a provider) just to map slots.
         */
        internal fun serializeImageSlots(
            messages: List<ChatMessage>, config: ProviderConfig,
        ): List<ResponsesImageSlot> {
            val (entries, deduped) = serializeEntries(CompatHistory.normalize(messages), config)
            val occurrences = mutableMapOf<String, Int>()
            return deduped.keptIndexes.flatMapIndexed { inputIndex, entryIndex ->
                entries[entryIndex].imageSlots.map { (contentIndex, image) ->
                    val hash = ImagePayloadValidator.payloadHash(image)
                    val occurrence = occurrences.getOrDefault(hash, 0)
                    occurrences[hash] = occurrence + 1
                    ResponsesImageSlot(inputIndex, contentIndex, hash, occurrence, image.mime)
                }
            }
        }

        private fun serializeEntries(
            messages: List<ChatMessage>, config: ProviderConfig,
        ): Pair<List<SerializedEntry>, ResponsesInputDedupe.Result> {
            val out = mutableListOf<SerializedEntry>()
            var i = 0
            while (i < messages.size) {
                if (messages[i].role != Role.TOOL) {
                    out += serializeMessage(messages[i], config).map { SerializedEntry(it) }
                        .let { entries ->
                            if (messages[i].role == Role.USER && messages[i].imageData.isNotEmpty()) {
                                val offset = if (messages[i].text.isNotBlank()) 1 else 0
                                entries.mapIndexed { index, entry ->
                                    if (index == 0) entry.copy(imageSlots =
                                        messages[i].imageData.mapIndexed { imageIndex, image ->
                                            offset + imageIndex to image
                                        }) else entry
                                }
                            } else entries
                        }
                    i++
                    continue
                }
                val results = mutableListOf<ChatMessage>()
                while (i < messages.size && messages[i].role == Role.TOOL) results += messages[i++]
                results.forEach { result ->
                    out += SerializedEntry(buildJsonObject {
                        put("type", "function_call_output")
                        put("call_id", result.toolCallId ?: "")
                        put("output", result.text)
                    })
                }
                val images = results.flatMap { result ->
                    result.imageData.mapIndexed { index, image ->
                        Triple(result, index, image)
                    }
                }
                if (images.isNotEmpty()) {
                    out += SerializedEntry(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "input_text")
                                put("text", "Images actually attached by the preceding tools, in this exact attachment order. " +
                                    images.mapIndexed { position, (result, index, _) ->
                                        "Image ${position + 1}: tool_call_id=${result.toolCallId}, tool=${result.toolName}, attachment_index=${index + 1}"
                                    }.joinToString("; "))
                            })
                            images.forEach { (_, _, image) ->
                                add(buildJsonObject {
                                    put("type", "input_image")
                                    put("image_url", "data:${image.mime};base64,${image.base64}")
                                })
                            }
                        }
                    }, images.mapIndexed { position, (_, _, image) -> position + 1 to image })
                }
            }
            // Every Responses path funnels here: main, keepalive,
            // compaction warm replay, and stall retry. Duplicate item ids
            // are dropped after the first occurrence so an invalid stored
            // prefix can never 400 the whole request again.
            val deduped = ResponsesInputDedupe.dedupe(out.map { it.item })
            if (deduped.duplicateCount > 0) runCatching {
                android.util.Log.i("HarnessCache",
                    "responses dedupe count=${deduped.duplicateCount} " +
                        "firstIndex=${deduped.firstDuplicateIndex} " +
                        "types=${deduped.duplicateTypes.joinToString(",")} " +
                        "differing=${deduped.differingCount}")
            }
            return out to deduped
        }

        /**
         * One chat message to zero or more Responses input items. Tool calls and
         * their results are standalone items (`function_call` / `function_call_output`),
         * which is also the replay shape the API expects back.
         */
        private fun serializeMessage(m: ChatMessage, config: ProviderConfig): List<JsonObject> = when (m.role) {
            Role.USER -> listOf(buildJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    if (m.text.isNotBlank() || m.imageData.isEmpty()) {
                        add(buildJsonObject {
                            put("type", "input_text")
                            put("text", m.text)
                        })
                    }
                    m.imageData.forEach { image ->
                        add(buildJsonObject {
                            put("type", "input_image")
                            put("image_url", "data:${image.mime};base64,${image.base64}")
                        })
                    }
                }
            })

            Role.ASSISTANT -> buildList {
                // Replay reasoning items only. A legacy or corrupt state that
                // also carries function_call items would duplicate the calls
                // serialized below and break pairing.
                m.generation.state?.takeIf { it.matches(config, "responses", m) }?.items
                    ?.filter { it["type"]?.jsonPrimitive?.contentOrNull == "reasoning" }
                    ?.let { addAll(it) }
                if (m.text.isNotBlank()) {
                    add(buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "output_text")
                                put("text", m.text)
                            })
                        }
                    })
                }
                m.toolCalls.forEach { call ->
                    add(buildJsonObject {
                        put("type", "function_call")
                        put("call_id", call.id)
                        put("name", call.name)
                        put("arguments", call.argumentsJson)
                    })
                }
            }

            Role.TOOL -> listOf(buildJsonObject {
                put("type", "function_call_output")
                put("call_id", m.toolCallId ?: "")
                put("output", m.text)
            })

            // History system notes ride as labeled user items, never as a
            // second instructions field and never as raw user instructions.
            Role.SYSTEM -> listOf(buildJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    add(buildJsonObject {
                        put("type", "input_text")
                        put("text", "[Note recorded by the app earlier in this conversation]\n" + m.text)
                    })
                }
            })
        }
    }
}
