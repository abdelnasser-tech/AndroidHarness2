package com.androidharness.app.data

import com.androidharness.app.agent.ThinkingLevel
import com.androidharness.app.llm.ProviderConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Functional model configuration (issue #157): one optional provider/model
 * override per app function. Unset means inherit, which is exactly the
 * behavior before this feature existed, so the default config changes
 * nothing. Stored in Settings (DataStore) and optionally in harness.json
 * under "functional_models" / "functional_fallbacks"; harness.json wins
 * per function when both are present.
 */
@Serializable
enum class FunctionalFunction(
    val key: String,
    val label: String,
    /**
     * True when setting this function changes no behavior yet because the
     * app has no separate call site for it. Single source for the
     * Settings disclosure; keep honest, never silently pretend wiring.
     */
    val configOnly: Boolean = false,
    /** One-line explanation shown under the function in Settings. */
    val wiringNote: String? = null,
) {
    CHAT("chat", "Chat"),
    CODE("code", "Code"),
    AUDIO("audio", "Audio (speech)"),
    VISION("vision", "Vision", wiringNote =
        "Describes attached images and assistant screenshots when the " +
            "answering model cannot see them. A model that sees images " +
            "receives them directly."),
    // web_search is a non-LLM search-API tool: the main model writes the
    // query and reads the results in its own request. There is no search
    // model call to reroute, and inventing a rewrite/synthesis subcall
    // would add cost and latency to every search without a clear win.
    WEB_SEARCH("web_search", "Web search", configOnly = true, wiringNote =
        "Configuration-only: search runs through search APIs, not a model, " +
            "so this does not change behavior yet."),
    PLANNING("planning", "Planning"),
    EXECUTION("execution", "Execution"),
    // Tool calls are emitted by the main model inside its own request.
    // Splitting tool selection onto another model would break the shared
    // prefix cache and the reasoning that produced the calls.
    TOOL_CALLS("tool_calls", "Tool calls", configOnly = true, wiringNote =
        "Configuration-only: the main model emits tool calls in its own " +
            "request, so this does not change behavior yet."),
    MEMORY("memory", "Memory / compaction"),
    ASSISTANT("assistant", "Assistant"),
    ;

    companion object {
        fun fromKey(key: String): FunctionalFunction? =
            entries.firstOrNull { it.key == key.trim().lowercase() }
    }
}

/** One function's override. Every field is optional; null inherits. */
@Serializable
data class FunctionalModelConfig(
    /** ProviderConfig.id, or a voice preset id for AUDIO. Null inherits. */
    val providerId: String? = null,
    val model: String? = null,
    /** ThinkingLevel name, case-insensitive. Null inherits. */
    val thinkingLevel: String? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    /** Function-specific options, free-form strings (e.g. voice, language). */
    val options: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean
        get() = providerId.isNullOrBlank() && model.isNullOrBlank() &&
            thinkingLevel.isNullOrBlank() && temperature == null &&
            maxTokens == null && options.isEmpty()

    fun thinking(): ThinkingLevel? = thinkingLevel?.trim()?.uppercase()
        ?.let { name -> ThinkingLevel.entries.firstOrNull { it.name == name } }

    fun sanitized(): FunctionalModelConfig = copy(
        providerId = providerId?.trim()?.takeIf { it.isNotEmpty() }?.take(500),
        model = model?.trim()?.takeIf { it.isNotEmpty() }?.take(500),
        thinkingLevel = thinking()?.name,
        temperature = temperature?.takeIf { it.isFinite() }?.coerceIn(0.0, 2.0),
        maxTokens = maxTokens?.takeIf { it > 0 }?.coerceAtMost(1_000_000),
        options = options.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .take(32)
            .associate { it.key.trim().take(100) to it.value.trim().take(500) },
    )
}

@Serializable
data class FunctionalModelsConfig(
    /** Keyed by [FunctionalFunction.key]. */
    val models: Map<String, FunctionalModelConfig> = emptyMap(),
    /** Keyed by [FunctionalFunction.key]; tried in order when the primary is unusable. */
    val fallbacks: Map<String, List<FunctionalModelConfig>> = emptyMap(),
) {
    fun forFunction(function: FunctionalFunction): FunctionalModelConfig? =
        models[function.key]?.sanitized()?.takeUnless { it.isEmpty }

    fun fallbacksFor(function: FunctionalFunction): List<FunctionalModelConfig> =
        fallbacks[function.key].orEmpty().map { it.sanitized() }
            .filter { !it.providerId.isNullOrBlank() }.take(MAX_FALLBACKS)

    val isEmpty: Boolean get() = models.values.all { it.isEmpty } && fallbacks.values.all { it.isEmpty() }

    /** Functions with no override; they follow the main model exactly. */
    val followingMainCount: Int
        get() = FunctionalFunction.entries.count { forFunction(it) == null }

    val overriddenCount: Int
        get() = FunctionalFunction.entries.size - followingMainCount

    /** [other] wins per function; used to layer harness.json over Settings. */
    fun mergedWith(other: FunctionalModelsConfig): FunctionalModelsConfig = FunctionalModelsConfig(
        models = models + other.models.filterValues { !it.isEmpty },
        fallbacks = fallbacks + other.fallbacks.filterValues { it.isNotEmpty() },
    )

    fun withFunction(function: FunctionalFunction, config: FunctionalModelConfig?): FunctionalModelsConfig {
        val next = models.toMutableMap()
        val clean = config?.sanitized()
        if (clean == null || clean.isEmpty) next.remove(function.key) else next[function.key] = clean
        return copy(models = next)
    }

    companion object {
        const val MAX_FALLBACKS = 4
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(raw: String?): FunctionalModelsConfig = raw?.let {
            runCatching { json.decodeFromString(serializer(), it) }.getOrNull()
        } ?: FunctionalModelsConfig()

        fun encode(config: FunctionalModelsConfig): String =
            json.encodeToString(serializer(), config)

        /**
         * Parses the harness.json shape:
         * "functional_models": { "chat": {"provider_id": "...", "model": "...",
         *   "thinking_level": "low", "temperature": 0.2, "max_tokens": 4096,
         *   "options": {"voice": "alloy"}} },
         * "functional_fallbacks": { "chat": [ {...}, {...} ] }
         * Unknown functions and malformed entries are ignored here; shape
         * errors are reported by ConfigValidation before this runs.
         */
        fun fromHarnessJson(root: JsonObject?): FunctionalModelsConfig {
            if (root == null) return FunctionalModelsConfig()
            fun entry(value: kotlinx.serialization.json.JsonElement?): FunctionalModelConfig? {
                val obj = (value as? JsonObject) ?: return null
                fun str(key: String): String? =
                    (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                val options = (obj["options"] as? JsonObject)?.entries
                    ?.mapNotNull { (k, v) ->
                        val prim = v as? JsonPrimitive ?: return@mapNotNull null
                        val text = when {
                            prim.isString -> prim.contentOrNull
                            prim.booleanOrNull != null -> prim.booleanOrNull.toString()
                            prim.doubleOrNull != null -> prim.doubleOrNull.toString()
                            else -> null
                        } ?: return@mapNotNull null
                        k to text
                    }?.toMap().orEmpty()
                return FunctionalModelConfig(
                    providerId = str("provider_id") ?: str("providerId"),
                    model = str("model"),
                    thinkingLevel = str("thinking_level") ?: str("thinkingLevel"),
                    temperature = (obj["temperature"] as? JsonPrimitive)?.doubleOrNull,
                    maxTokens = (obj["max_tokens"] as? JsonPrimitive)?.intOrNull
                        ?: (obj["maxTokens"] as? JsonPrimitive)?.intOrNull,
                    options = options,
                ).sanitized().takeUnless { it.isEmpty }
            }
            val models = (root["functional_models"] as? JsonObject)?.entries
                ?.mapNotNull { (key, value) ->
                    val function = FunctionalFunction.fromKey(key) ?: return@mapNotNull null
                    entry(value)?.let { function.key to it }
                }?.toMap().orEmpty()
            val fallbacks = (root["functional_fallbacks"] as? JsonObject)?.entries
                ?.mapNotNull { (key, value) ->
                    val function = FunctionalFunction.fromKey(key) ?: return@mapNotNull null
                    val list = (value as? JsonArray)?.mapNotNull { entry(it) }
                        ?.filter { !it.providerId.isNullOrBlank() }?.take(MAX_FALLBACKS).orEmpty()
                    if (list.isEmpty()) null else function.key to list
                }?.toMap().orEmpty()
            return FunctionalModelsConfig(models, fallbacks)
        }
    }
}

enum class FunctionalSource { INHERITED, FUNCTIONAL, FALLBACK }

/** A function resolved to a concrete provider config plus request options. */
data class ResolvedFunctionalModel(
    val function: FunctionalFunction,
    val config: ProviderConfig,
    val thinking: ThinkingLevel,
    val temperature: Double?,
    val maxTokens: Int,
    val options: Map<String, String>,
    val source: FunctionalSource,
    /** Resolvable functional fallbacks, in order, excluding the primary. */
    val fallbackChain: List<ProviderConfig>,
)

object FunctionalModelResolver {
    /**
     * Resolves [function] against [providers]. When the function is unset,
     * or its provider no longer exists and no fallback resolves, the
     * inherited config/options come back untouched (zero behavior change).
     * A model-only override keeps the inherited provider.
     */
    fun resolve(
        function: FunctionalFunction,
        config: FunctionalModelsConfig,
        providers: List<ProviderConfig>,
        inherited: ProviderConfig,
        inheritedThinking: ThinkingLevel,
        inheritedMaxTokens: Int,
    ): ResolvedFunctionalModel {
        val entry = config.forFunction(function)
        val chain = config.fallbacksFor(function).mapNotNull { fb ->
            providers.firstOrNull { it.id == fb.providerId }
                ?.let { provider -> fb.model?.let { provider.copy(model = it) } ?: provider }
        }
        if (entry == null) {
            return ResolvedFunctionalModel(
                function, inherited, inheritedThinking, null, inheritedMaxTokens,
                emptyMap(), FunctionalSource.INHERITED, chain,
            )
        }
        val provider = when {
            entry.providerId.isNullOrBlank() -> inherited
            else -> providers.firstOrNull { it.id == entry.providerId }
        }
        if (provider == null) {
            val fallback = chain.firstOrNull()
            if (fallback == null) {
                return ResolvedFunctionalModel(
                    function, inherited, inheritedThinking, null, inheritedMaxTokens,
                    emptyMap(), FunctionalSource.INHERITED, emptyList(),
                )
            }
            return ResolvedFunctionalModel(
                function, fallback, entry.thinking() ?: inheritedThinking,
                entry.temperature, entry.maxTokens ?: inheritedMaxTokens,
                entry.options, FunctionalSource.FALLBACK, chain.drop(1),
            )
        }
        val resolved = entry.model?.let { provider.copy(model = it) } ?: provider
        return ResolvedFunctionalModel(
            function, resolved, entry.thinking() ?: inheritedThinking,
            entry.temperature, entry.maxTokens ?: inheritedMaxTokens,
            entry.options, FunctionalSource.FUNCTIONAL,
            chain.filterNot { it.id == resolved.id && it.model == resolved.model },
        )
    }
}

/**
 * Capability warnings for a function assignment: shown in Settings when
 * the selected model cannot do the job, instead of failing silently at
 * call time. Pure logic; catalog facts are passed in so an unreported
 * capability (null) never produces a false warning.
 */
object FunctionalCapabilityWarnings {
    fun warning(
        function: FunctionalFunction,
        entry: FunctionalModelConfig?,
        providers: List<ProviderConfig>,
        catalogImageInput: Boolean? = null,
        catalogTools: Boolean? = null,
    ): String? {
        val clean = entry?.sanitized()?.takeUnless { it.isEmpty } ?: return null
        val providerId = clean.providerId
        val isVoicePreset = function == FunctionalFunction.AUDIO &&
            com.androidharness.app.data.audio.VoicePresets.byId(providerId) != null
        if (!providerId.isNullOrBlank() && !isVoicePreset &&
            providers.none { it.id == providerId }) {
            return "The selected provider no longer exists; this " +
                "function follows the main model."
        }
        if (function.configOnly) {
            return "The selected model is not used yet: this function " +
                "is configuration-only."
        }
        return when (function) {
            FunctionalFunction.VISION -> if (catalogImageInput == false)
                "The selected model is listed as not supporting image input."
            else null
            FunctionalFunction.AUDIO -> if (!isVoicePreset)
                "The selected model does not support speech here: pick a " +
                    "voice preset provider to change transcription or speech."
            else null
            FunctionalFunction.TOOL_CALLS -> if (catalogTools == false)
                "The selected model is listed as not supporting tool calls."
            else null
            else -> null
        }
    }
}

/**
 * Explicit, opt-in Meta aux defaults. This never runs automatically and
 * never touches Chat, Code, Planning, or Execution: the main model is the
 * user's explicit choice and is never silently downgraded. When the user
 * taps the Settings action, only unset auxiliary functions (Memory /
 * compaction and Assistant) are pointed at muse-ember-1.1 on an existing
 * exact-origin Meta provider, reusing that provider's key. Ember 1.1 is
 * $0.07/$0.002/$0.35 per 1M tokens versus Spark $1.25/$0.15/$4.25
 * (dev.meta.ai, Dec 2026), and unlike Ember 1.0 it has no long-context
 * tier. Existing explicit overrides are preserved.
 */
object MetaAuxEmberDefaults {
    const val MODEL = "muse-ember-1.1"
    val AUX_FUNCTIONS: List<FunctionalFunction> =
        listOf(FunctionalFunction.MEMORY, FunctionalFunction.ASSISTANT)

    /** Exact-origin Meta provider, enabled first, Ember-model first. */
    fun findMetaProvider(providers: List<ProviderConfig>): ProviderConfig? =
        providers
            .filter {
                it.type in setOf(
                    com.androidharness.app.llm.ProviderType.OPENAI_COMPAT,
                    com.androidharness.app.llm.ProviderType.OPENAI_RESPONSES,
                ) && com.androidharness.app.llm.PromptCachePolicy.isMeta(it.baseUrl)
            }
            .sortedWith(
                compareByDescending<ProviderConfig> { it.enabled }
                    .thenByDescending { it.model == MODEL },
            )
            .firstOrNull()

    /**
     * Returns the config with unset aux functions defaulted to Ember, or
     * null when there is no Meta provider or nothing left to default.
     * Main functions and explicit aux overrides are returned untouched.
     */
    fun apply(
        config: FunctionalModelsConfig,
        providers: List<ProviderConfig>,
    ): FunctionalModelsConfig? {
        val meta = findMetaProvider(providers) ?: return null
        var next = config
        var changed = false
        for (function in AUX_FUNCTIONS) {
            if (next.forFunction(function) == null) {
                next = next.withFunction(
                    function,
                    FunctionalModelConfig(providerId = meta.id, model = MODEL),
                )
                changed = true
            }
        }
        return if (changed) next else null
    }
}
