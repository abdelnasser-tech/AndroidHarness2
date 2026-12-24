package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ToolCallData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.EventListener
import okhttp3.Protocol
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
enum class ProviderType(val label: String, val defaultBaseUrl: String) {
    OPENAI_COMPAT("OpenAI-compatible", "https://api.openai.com/v1"),
    OPENAI_RESPONSES("OpenAI Responses", "https://api.openai.com/v1"),
    ANTHROPIC("Anthropic", "https://api.anthropic.com"),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta"),
}

/**
 * Local servers (Ollama, LM Studio, llama.cpp) need no key, and an empty
 * `Authorization` header makes some of them reject the request. A key the user
 * typed still rides out, so a reverse proxy in front of one keeps working.
 */
fun ProviderConfig.effectiveApiKey(stored: String?): String =
    stored?.takeIf { it.isNotBlank() }
        ?: if (OpenAiCompatProvider.isLocalHost(baseUrl)) OpenAiCompatProvider.LOCAL_KEY else ""

/** Wire-endpoint naming for the protocol picker (what the API actually speaks). */
val ProviderType.endpointPath: String
    get() = when (this) {
        ProviderType.OPENAI_COMPAT -> "/chat/completions"
        ProviderType.OPENAI_RESPONSES -> "/v1/responses"
        ProviderType.ANTHROPIC -> "/v1/messages"
        ProviderType.GEMINI -> ":streamGenerateContent"
    }

@Serializable
data class ProviderConfig(
    val id: String,
    val name: String,
    val type: ProviderType,
    val baseUrl: String,
    val model: String,
    /** Picker visibility; saved chats and running work keep their selected connection. */
    @kotlinx.serialization.Transient
    val enabled: Boolean = true,
    /** Loaded from encrypted credentials; excluded from provider/task JSON and chat exports. */
    @kotlinx.serialization.Transient
    val headers: List<ProviderHeader> = emptyList(),
)

/**
 * Base URL spelling used to build request URLs: surrounding whitespace
 * trimmed and trailing slashes removed, so a saved " https://host/v1/ "
 * builds the same URL as "https://host/v1" instead of failing URL parsing
 * or doubling a slash. Origin checks trim the same way.
 */
internal fun canonicalBaseUrl(baseUrl: String): String = baseUrl.trim().trimEnd('/')

/**
 * Anthropic Messages endpoint for any base spelling. Meta canonicalizes
 * through [MetaCacheOrigin.messagesUrl]; every other base has a trailing
 * "/v1" (or a full "/v1/messages") stripped before the path is appended,
 * so a saved "https://api.anthropic.com/v1" or gateway ".../anthropic/v1"
 * base can never produce /v1/v1/messages. Callers must use this instead
 * of concatenating "/v1/messages" themselves.
 */
internal fun anthropicMessagesUrl(baseUrl: String): String =
    MetaCacheOrigin.messagesUrl(baseUrl)
        ?: (canonicalBaseUrl(baseUrl).removeSuffix("/v1/messages").removeSuffix("/v1") + "/v1/messages")

/** Anthropic model-list endpoint; same base-spelling rules as [anthropicMessagesUrl]. */
internal fun anthropicModelsUrl(baseUrl: String): String =
    MetaCacheOrigin.messagesModelsUrl(baseUrl)
        ?: (canonicalBaseUrl(baseUrl).removeSuffix("/v1/models").removeSuffix("/v1") + "/v1/models")

/**
 * Endpoint spelling for identity hashes and routing registries: scheme
 * and host lowercased, default port removed, trailing slashes removed,
 * path case preserved. Equivalent spellings of one endpoint
 * ("HTTPS://API.Example.com:443/v1/" vs "https://api.example.com/v1")
 * must hash identically, or reasoning-state replay, downgrade records,
 * and cache identity all treat one warm endpoint as two cold ones.
 * Unparseable values fall back to the trimmed, slash-stripped form.
 */
internal fun canonicalEndpoint(baseUrl: String): String {
    val trimmed = baseUrl.trim()
    val url = trimmed.toHttpUrlOrNull() ?: return trimmed.trimEnd('/')
    val defaultPort = if (url.scheme == "https") 443 else 80
    val port = if (url.port == defaultPort) "" else ":${url.port}"
    val path = url.encodedPath.trimEnd('/')
    return "${url.scheme}://${url.host}$port$path"
}

/**
 * Canonical top-level JSON field order for every provider wire:
 * model, cache key, system or instructions, tools, messages, then
 * generation and cache scalars last in alphabetical order. Some
 * gateways hash or prefix-match the raw request body, and field order
 * that drifts with option combinations (a scalar present one turn,
 * absent the next) shifts every byte after it. One fixed order makes
 * the serialized prefix a function of the prefix content only.
 * Tool parameter schemas are deep-sorted by key for the same reason:
 * schema construction order must not change the wire bytes.
 */
internal object CanonicalRequestOrder {
    private val HEAD = listOf(
        "model", "prompt_cache_key", "session_id",
        "system", "instructions", "systemInstruction",
        "tools", "messages", "input", "contents",
    )

    // Every map rebuilt here is an explicit LinkedHashMap. The wire
    // bytes are the map iteration order (JsonStreamingBody walks the
    // tree), and the order-preserving behavior of stdlib helpers such
    // as toMap()/associate()/mapValues() is an implementation detail
    // (toMap even special-cases 0/1 entries) that a stdlib or
    // serializer upgrade could change under an identical logical
    // request, silently reordering the cached prefix across an app
    // update. Explicit insertion order makes byte stability a
    // property of this code, not of the library version.
    private fun orderedObject(entries: Iterable<Pair<String, JsonElement>>): JsonObject {
        val map = LinkedHashMap<String, JsonElement>()
        for ((key, value) in entries) map[key] = value
        return JsonObject(map)
    }

    fun apply(body: JsonObject): JsonObject {
        val sortedTools = (body["tools"] as? JsonArray)?.let { tools ->
            JsonArray(tools.map { tool ->
                val obj = tool as? JsonObject ?: return@map tool
                orderedObject(obj.entries.map { (key, value) ->
                    key to when {
                        key == "parameters" || key == "input_schema" || key == "parametersJsonSchema" ->
                            deepSort(value)
                        key == "function" && value is JsonObject -> orderedObject(
                            value.entries.map { (fnKey, fnValue) ->
                                fnKey to if (fnKey == "parameters") deepSort(fnValue) else fnValue
                            },
                        )
                        key == "functionDeclarations" && value is JsonArray -> JsonArray(
                            value.map { decl ->
                                val declObj = decl as? JsonObject ?: return@map decl
                                orderedObject(declObj.entries.map { (declKey, declValue) ->
                                    declKey to if (declKey == "parametersJsonSchema" || declKey == "parameters") {
                                        deepSort(declValue)
                                    } else declValue
                                })
                            },
                        )
                        else -> value
                    }
                })
            })
        }
        val entries = body.entries.map { (key, value) ->
            key to if (key == "tools" && sortedTools != null) sortedTools else value
        }
        val head = HEAD.mapNotNull { key -> entries.firstOrNull { it.first == key } }
        val tail = entries.filter { it.first !in HEAD }.sortedBy { it.first }
        return orderedObject(head + tail)
    }

    /** Top-level keys in canonical wire order: head list, then alphabetical. */
    fun orderedKeys(keys: Collection<String>): List<String> {
        val present = keys.toSet()
        return HEAD.filter { it in present } +
            present.filter { it !in HEAD }.sorted()
    }

    /**
     * Field-order signature of a request body: every object's keys
     * in order, recursively, values excluded. Array elements
     * contribute each distinct shape once, in first-appearance
     * order, so appending another message of an already-seen shape
     * does not move the signature while a new nested shape or any
     * key reorder does. Diagnostics only; the signature itself is
     * hashed before it persists, and no value ever enters it.
     */
    fun orderSignature(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.joinToString(",", "{", "}") { (key, value) ->
            key + ":" + orderSignature(value)
        }
        is JsonArray -> element.map { orderSignature(it) }.distinct()
            .joinToString(",", "[", "]")
        else -> "."
    }

    /** Recursive key sort for schema objects; array order is preserved. */
    fun deepSort(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> orderedObject(
            element.entries.sortedBy { it.key }.map { it.key to deepSort(it.value) },
        )
        is JsonArray -> JsonArray(element.map(::deepSort))
        else -> element
    }
}

data class ToolSchema(
    val name: String,
    val description: String,
    val parametersJson: JsonObject,
) {
    /** Approximate serialized size on the wire: name, description, parameters, and JSON wrapper keys. */
    val wireChars: Int get() = name.length + description.length + parametersJson.toString().length + WIRE_WRAPPER_CHARS

    companion object { const val WIRE_WRAPPER_CHARS = 48 }
}

/**
 * Per-request generation options derived from user settings.
 *
 * [cacheKey] is the session id. It is sent only where session routing is
 * the documented contract and the origin is exact: prompt_cache_key and
 * the legacy user field on the exact OpenAI and OpenRouter HTTPS hosts,
 * and the x-opencode-session header on the exact opencode.ai HTTPS host.
 * Meta never receives it on any wire: Chat Completions and Responses get
 * a prefix-class prompt_cache_key with no session data plus a per-install
 * safety_identifier, and Messages gets that safety value as
 * metadata.user_id. Anthropic-wire providers also get the per-install
 * safety value as metadata.user_id, never the session id.
 */
data class RequestOptions(
    val maxOutputTokens: Int = 32_768,
    val thinking: com.androidharness.app.agent.ThinkingLevel =
        com.androidharness.app.agent.ThinkingLevel.OFF,
    val cacheKey: String? = null,
    /** Prompt-cache function class: main, compaction, live, aside, title, improve, automation. */
    val cacheClass: String = "main",
    /**
     * Wire routing class for the Meta prompt_cache_key. Null uses cacheClass.
     * Keepalive sets this to main so its key matches the main turn exactly,
     * while usage diagnostics still record cacheClass keepalive.
     */
    val cacheRoutingClass: String? = null,
    /** Exact Meta Responses reasoning summary detail; ignored elsewhere. */
    val metaReasoningSummary: com.androidharness.app.data.MetaReasoningSummary =
        com.androidharness.app.data.MetaReasoningSummary.DETAILED,
    /**
     * Cache-field strip level after a 400 fallback: 1 no cache-lifetime
     * field (prompt_cache_retention, or prompt_cache_options on
     * GPT-5.6 and later), 2 also no prompt_cache_key or
     * safety_identifier / legacy user field, 3 also no reasoning
     * summary (Meta only).
     */
    val cacheStrip: Int = 0,
    /**
     * Request extended cache retention where documented: Meta
     * prompt_cache_retention 24h, OpenAI prompt_cache_retention 24h on
     * listed pre-5.6 models, prompt_cache_options ttl on 5.6 and later.
     * False omits the field for sensitive or incognito-style chats while
     * keeping the cache key and default in-memory caching. Driven by
     * the user setting for main runs; any caller handling sensitive
     * content can force false.
     */
    val metaCacheRetention24h: Boolean = true,
    /** Debug console only: links every retry and failover attempt of one turn. Never sent to a provider. */
    val debugGroup: String? = null,
    val debugAttempt: Int = 1,
    val debugKeySlot: Int = 0,
    /** Exact saved-key id for a stall retry; never sent to the provider. */
    val pinnedKeyId: String? = null,
    /** Stall retry only: do not fail over to another saved key/model route. */
    val disableKeyFailover: Boolean = false,
    /** The same provider catalog snapshot used by the chat controls, also available to model overrides. */
    val modelCatalogs: Map<String, List<ModelEntry>> = emptyMap(),
    val customReasoning: Map<String, com.androidharness.app.agent.CustomReasoningConfig> = emptyMap(),
    val customThinkingLevels: Map<String, String> = emptyMap(),
    /**
     * Compaction only: send an explicit thinking-off dial even when the model's
     * spec has none, so a local engine cannot spend the summary's reply budget
     * on reasoning the caller asked to skip.
     */
    val forceThinkingOff: Boolean = false,
    /** Functional model override temperature (issue #157); null sends nothing, as before. */
    val temperature: Double? = null,
) {
    fun resolveThinking(config: ProviderConfig, entry: ModelEntry? = null) =
        com.androidharness.app.agent.CustomReasoning.resolve(config, thinking, maxOutputTokens,
            entry ?: modelCatalogs[config.id]?.firstOrNull { it.id == config.model },
            customReasoning[com.androidharness.app.agent.CustomReasoning.key(config)],
            customThinkingLevels[com.androidharness.app.agent.CustomReasoning.key(config)])

    /** Carry the original connection's overrides across an internal transport-only redirect. */
    fun forTransportRoute(from: ProviderConfig, to: ProviderConfig): RequestOptions {
        require(from.id == to.id && from.model == to.model && canonicalBaseUrl(from.baseUrl) == canonicalBaseUrl(to.baseUrl))
        val source = com.androidharness.app.agent.CustomReasoning.key(from)
        val target = com.androidharness.app.agent.CustomReasoning.key(to)
        if (source == target) return this
        val custom = customReasoning[source]
        val selection = customThinkingLevels[source]
        if (custom == null && selection == null) return this
        return copy(customReasoning = if (custom == null) customReasoning else customReasoning + (target to custom),
            customThinkingLevels = if (selection == null) customThinkingLevels else customThinkingLevels + (target to selection))
    }

    fun applyReasoningMapping(config: ProviderConfig, body: JsonObject): JsonObject {
        val resolved = resolveThinking(config)
        val custom = resolved.customConfig
            ?: return CanonicalRequestOrder.apply(withoutProviderOrder(config, body))
        ReasoningMapping.validate(custom, config, com.androidharness.app.agent.ThinkingSpecs.forProvider(config,
            modelCatalogs[config.id]?.firstOrNull { it.id == config.model }))
        val expression = requireNotNull(resolved.requestMapping) { "No inherited reasoning mapping is available. Add a CEL mapping." }
        val patch = ReasoningMapping.evaluate(expression, requireNotNull(resolved.customLevel))
        // A CEL mapping must never rewrite cache routing, the safety
        // identity, the model, or the cached prefix itself (system,
        // tools, messages), and must not resurrect fields a 400 strip
        // removed. Reasoning and generation fields stay fully mappable.
        val merged = ReasoningMapping.mergeProtected(body, patch, stripReasoningSummary = cacheStrip >= 3)
        return CanonicalRequestOrder.apply(withoutProviderOrder(config, merged))
    }

    /**
     * OpenRouter provider.order pins an upstream order and disables the
     * sticky routing session_id provides, splitting the prompt cache
     * across upstreams. It is never sent, even if a CEL mapping adds it.
     */
    private fun withoutProviderOrder(config: ProviderConfig, body: JsonObject): JsonObject {
        if (!PromptCachePolicy.isOpenRouter(config.baseUrl)) return body
        val provider = body["provider"] as? JsonObject ?: return body
        if (!provider.containsKey("order")) return body
        val trimmed = provider - "order"
        return JsonObject(body.toMutableMap().apply {
            if (trimmed.isEmpty()) remove("provider") else put("provider", JsonObject(trimmed))
        })
    }
}

sealed interface StreamEvent {
    data class TextDelta(val text: String) : StreamEvent
    data class ThinkingDelta(val text: String) : StreamEvent
    data class ResponseState(val state: com.androidharness.app.core.ProviderMessageState) : StreamEvent
    /** Request configuration, not model output. A retry can replace it before any output arrives. */
    data class ThinkingConfigured(val label: String) : StreamEvent
    /** Display-only argument fragments. These never authorize or execute a tool. */
    data class ToolCallDelta(val id: String, val name: String, val arguments: String, val replace: Boolean = false) : StreamEvent
    data class ToolCallReady(val call: ToolCallData) : StreamEvent
    data class ToolCallBatch(val calls: List<ToolCallData>) : StreamEvent
    data class Batch(val events: List<StreamEvent>) : StreamEvent

    /**
     * One per request, emitted once the final counts are known.
     *
     * [inputTokens] is the TOTAL prompt size, uncached input + tokens served
     * from the cache + tokens written to the cache, so the cache hit rate is
     * simply `cachedInputTokens / inputTokens` for every provider.
     * [cachedInputTokens] counts cache reads only; [cacheWriteTokens]
     * (Anthropic) are billed at the 1.25x write premium and are reported
     * separately for honest cost math.
     */
    data class Usage(
        val inputTokens: Int,
        val outputTokens: Int,
        val cachedInputTokens: Int = 0,
        val cacheWriteTokens: Int = 0,
        val cacheReported: Boolean = false,
        val reasoningTokens: Int? = null,
        /** Saved-key identity that actually served this request, stamped by
         * key rotation after failover. Id and enabled slot only, never the
         * key value; null when no pool was involved. */
        val keyId: String? = null,
        val keySlot: Int? = null,
    ) : StreamEvent
    /** [code] is the provider's error status, even when the SSE HTTP response is 200. */
    data class Failure(val message: String, val code: Int? = null, val errorCode: String? = null,
        val retryable: Boolean? = null, val retryAfterSeconds: Long? = null) : StreamEvent
    /** A consented account/model change before any response output. */
    data class ProviderChanged(val config: ProviderConfig, val reason: String, val persistSelection: Boolean = true) : StreamEvent
    data class Retrying(val attempt: Int, val delayMs: Long, val reason: String) : StreamEvent
    /** Local notice: saved key selected for this attempt. Id/slot only, never key value. */
    data class KeySelected(val keyId: String?, val keySlot: Int?) : StreamEvent
    /** Local notice from OkHttp EventListener: dns/tcp/tls/headers phase. Host only. */
    data class NetworkPhase(val phase: String, val host: String?) : StreamEvent

    /**
     * Emitted once per request when the stream terminates. [finishReason] is
     * the provider's raw termination code, "stop", "length", "tool_calls",
     * Anthropic's "max_tokens"/"end_turn"/"tool_use", Gemini's "STOP"/
     * "MAX_TOKENS", or null when the server never reported one.
     */
    data class Done(val finishReason: String? = null) : StreamEvent
}

/** Batch events unwrapped recursively; every other event as a singleton. */
internal fun StreamEvent.flattened(): List<StreamEvent> =
    if (this is StreamEvent.Batch) events.flatMap { it.flattened() } else listOf(this)

class ApiException(val code: Int, message: String, retryAfterSecondsHeader: Long? = null) :
    IOException("HTTP $code: ${ServerContext.overflowMessage(message) ?: ProviderErrorText.missingModel(code, message, namesModel = true) ?: ProviderErrorText.nestedReasonBody(message) ?: message}") {
    val retryAfterSeconds: Long? = retryAfterSecondsHeader ?: runCatching {
        providerRetryAfterSeconds(Json.parseToJsonElement(message))
    }.getOrNull()
    val errorCode: String? = runCatching {
        providerErrorCode((Json.parseToJsonElement(message) as? JsonObject)?.get("error") as? JsonObject)
    }.getOrNull()
}

/** Keep machine-readable quota/rate-limit categories separate from human error text. */
internal fun providerErrorCode(error: JsonObject?): String? = listOf("code", "type", "status")
    .mapNotNull { (error?.get(it) as? kotlinx.serialization.json.JsonPrimitive)?.content }
    .firstOrNull { it.isNotBlank() && it != "null" && it.toIntOrNull() == null }

internal fun providerErrorStatus(error: JsonObject?): Int? =
    listOf("code", "status").mapNotNull { (error?.get(it) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() }
        .firstOrNull { it in 400..599 }

/**
 * [JsonObject] accessor that treats an explicit JSON `null` exactly like an
 * absent field. Several gateways emit `"usage": null`, `"delta": null`, etc.;
 * the strict `.jsonObject` throws on those and kills the stream.
 */
fun JsonElement?.jsonObjectOrAbsent(): JsonObject? = this as? JsonObject

/** [JsonArray] accessor treating an explicit JSON `null` like an absent field. */
fun JsonElement?.jsonArrayOrAbsent(): JsonArray? = this as? JsonArray

/** Sink installed by ProviderFactory.sseJson for OkHttp network phase notices. */
class NetworkPhaseSink(val emit: (StreamEvent.NetworkPhase) -> Unit)

interface LlmProvider {
    fun streamChat(
        config: ProviderConfig,
        apiKey: String,
        systemPrompt: String,
        messages: List<ChatMessage>,
        tools: List<ToolSchema>,
        options: RequestOptions,
    ): Flow<StreamEvent>
}

object ProviderFactory {
    val json: Json = Json { ignoreUnknownKeys = true }

    /** HTTP/2 ping cadence for streaming clients: a dead NAT/firewall
     *  mapping otherwise looks like a silent-but-open socket until the
     *  stall guard fires minutes later; pings surface it in ~2 intervals. */
    internal const val STREAM_PING_INTERVAL_SECONDS = 25L

    internal val client = OkHttpClient.Builder()
        .pingInterval(STREAM_PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        // Network interceptor, not application interceptor: only here does the
        // request already carry Host, Content-Length, Content-Type, User-Agent and
        // Accept-Encoding, which is exactly where compatibility bugs live.
        .addNetworkInterceptor(com.androidharness.app.llm.debug.DebugInterceptor())
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // SSE streams are long-lived
        .eventListenerFactory { call ->
            val sink = call.request().tag(NetworkPhaseSink::class.java)
            val host = call.request().url.host
            object : EventListener() {
                override fun dnsStart(call: Call, domainName: String) {
                    sink?.emit(StreamEvent.NetworkPhase("dnsStart", host))
                }
                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                    sink?.emit(StreamEvent.NetworkPhase("dnsEnd", host))
                }
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    sink?.emit(StreamEvent.NetworkPhase("tcpConnectStart", host))
                }
                override fun secureConnectStart(call: Call) {
                    sink?.emit(StreamEvent.NetworkPhase("tlsStart", host))
                }
                override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) {
                    sink?.emit(StreamEvent.NetworkPhase("tlsEnd", host))
                }
                override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                    sink?.emit(StreamEvent.NetworkPhase("tcpConnectEnd", host))
                }
                override fun responseHeadersStart(call: Call) {
                    sink?.emit(StreamEvent.NetworkPhase("headersStart", host))
                }
                override fun responseHeadersEnd(call: Call, response: Response) {
                    sink?.emit(StreamEvent.NetworkPhase("headersEnd", host))
                }
                override fun callFailed(call: Call, ioe: IOException) {
                    sink?.emit(StreamEvent.NetworkPhase("callFailed:${ioe.javaClass.simpleName}", host))
                }
            }
        }
        .build()

    @Volatile var localProvider: LlmProvider? = null
    @Volatile var chatGptProvider: LlmProvider? = null

    fun create(config: ProviderConfig): LlmProvider = when {
        com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(config.id) ->
            checkNotNull(chatGptProvider) { "ChatGPT connection is not initialized." }
        com.androidharness.app.local.LocalModelCatalog.isLocal(config.id) || config.baseUrl.startsWith("local://") ->
            checkNotNull(localProvider) { "Local inference is not initialized." }
        config.id == HarnessProvider.ID -> HarnessProvider.create()
        else -> {
            val base = create(config.type)
            // Cache-field strip retry only where the fields are documented:
            // exact Meta origin and exact OpenAI host, Chat/Responses wires.
            // Strict gateways get neither the fields nor a retry.
            val guarded = if (PromptCachePolicy.supportsMetaCacheFields(config.type, config.baseUrl) ||
                ((config.type == ProviderType.OPENAI_COMPAT || config.type == ProviderType.OPENAI_RESPONSES) &&
                    PromptCachePolicy.isOpenAi(config.baseUrl))) CacheFieldFallbackProvider(base) else base
            RotatingKeyProvider.wrap(config, guarded)
        }
    }

    fun create(type: ProviderType): LlmProvider = when (type) {
        ProviderType.OPENAI_COMPAT -> OpenAiCompatProvider(client, json)
        ProviderType.OPENAI_RESPONSES -> OpenAiResponsesProvider(client, json)
        ProviderType.ANTHROPIC -> AnthropicProvider(client, json)
        ProviderType.GEMINI -> GeminiProvider(client, json)
    }

    /**
     * POSTs [request] and parses the response body as server-sent events,
     * emitting the JSON payload of each `data:` line. Cancellation of the
     * collector cancels the underlying HTTP call.
     */
    fun sseJson(request: Request, httpClient: OkHttpClient = client, onDone: () -> Unit = {}): Flow<JsonElement> = callbackFlow {
        // Every line counts as proof of life, keep-alive comments included.
        val activity = coroutineContext[com.androidharness.app.agent.StreamActivity]
        val taggedRequest = request.newBuilder()
            .tag(NetworkPhaseSink::class.java, NetworkPhaseSink { phase -> activity?.networkPhase(phase) })
            .build()
        val call = httpClient.newCall(taggedRequest)
        val reader = launch(Dispatchers.IO) {
            try {
                val response = kotlinx.coroutines.suspendCancellableCoroutine<Response> { continuation ->
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (continuation.isActive) continuation.resumeWith(Result.failure(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (continuation.isActive) continuation.resumeWith(Result.success(response))
                            else response.close()
                        }
                    })
                }
                response.use {
                    if (!it.isSuccessful) {
                        val errBody = try { it.body?.string()?.take(2000) } catch (_: Exception) { null }
                        throw ApiException(it.code, errBody ?: it.message, retryAfterHeaderSeconds(it.header("Retry-After")))
                    }
                    val source = it.body!!.source()
                    // Debug console tap. Reads the same lines the parser just read, so it
                    // cannot reorder or drop a chunk, and it stops appending at the cap.
                    val tap = com.androidharness.app.llm.debug.DebugCapture
                        .streamTap(request.tag(com.androidharness.app.llm.debug.DebugStreamKey::class.java)?.value)
                    try {
                        while (true) {
                            val line = readSseLine(source) ?: break
                            activity?.touch()
                            tap?.line(line)
                            if (!line.startsWith("data:")) continue
                            val payload = line.removePrefix("data:").trim()
                            if (payload == "[DONE]") { onDone(); break }
                            if (payload.isEmpty()) continue
                            try {
                                send(json.parseToJsonElement(payload))
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: kotlinx.serialization.SerializationException) {
                                // Skip malformed keep-alive lines, never drop valid stream chunks.
                            }
                        }
                    } finally {
                        tap?.finish()
                    }
                }
                close()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Cancelling the collector cancels the call, which makes a
                // blocked socket read throw SocketException/IOException.
                // That is our own cancellation surfacing, not a stream
                // failure: closing with it races the collector's
                // CancellationException and can fail the parent scope.
                if (call.isCanceled()) close() else close(e)
            }
        }
        awaitClose {
            call.cancel()
            reader.cancel()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Reads one SSE line from [source]. Lines terminate at '\n' with one
     * immediately-preceding '\r' stripped (the CRLF form). Interior CR
     * bytes anywhere else in the body are PRESERVED, unlike
     * BufferedReader.readLine() / okio's readUtf8Line(), which treat every
     * lone CR as a line break too. Some remote hosts emit unescaped CR
     * characters inside streamed JSON strings (tool-argument content among
     * them); with a standard reader those vanish silently and files
     * written through write_file come back with their carriage returns
     * stripped (CRLF corrupted into LF).
     */
    fun readSseLine(source: okio.BufferedSource): String? {
        if (source.exhausted()) return null
        val lf = source.indexOf('\n'.code.toByte())
        return if (lf >= 0) {
            val line = source.readUtf8(lf)
            source.skip(1) // the '\n'
            if (line.endsWith("\r")) line.dropLast(1) else line
        } else {
            val tail = source.readUtf8()
            if (tail.endsWith("\r")) tail.dropLast(1) else tail
        }
    }
}
