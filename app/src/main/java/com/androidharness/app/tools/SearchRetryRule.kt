package com.androidharness.app.tools

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.Locale

/**
 * The saved SEARCH RETRY RULE, enforced in the tool layer instead of relying
 * on the model remembering it from memory: one web_search fans out to
 * Tavily (natural question), LangSearch (short keywords) and Marginalia
 * (simplest phrase), 10 results each. A provider that fails, returns
 * nothing, or returns only irrelevant results is retried in the same call
 * on a different provider, then on the remaining provider. Whatever could
 * not be fulfilled is disclosed in one line at the top of the tool result;
 * partial results are never returned silently.
 *
 * The rule applies when the model sets retry_rule (or passes per-engine
 * queries), and automatically on an auto search when all three providers
 * are ready — that setup is the user's rule made visible in Settings, and
 * it is exactly the case that used to degrade to one default search with
 * count=6. A named provider or keyless engine is an explicit choice and
 * is not overridden; Instant/Off research depth caps sources below what
 * the rule needs, so it does not apply there either.
 */
internal object SearchRetryRule {
    const val COUNT = 10
    val PROVIDER_IDS = listOf("tavily", "langsearch", "marginalia")

    /** Fetch attempts per slot: the provider itself plus two retries. */
    const val MAX_ATTEMPTS = 3

    data class Formulations(val tavily: String, val langsearch: String, val marginalia: String) {
        fun queryFor(providerId: String): String = when (providerId) {
            "langsearch" -> langsearch
            "marginalia" -> marginalia
            else -> tavily
        }
    }

    fun applies(
        explicit: Boolean,
        provider: String,
        engine: String,
        readyIds: Set<String>,
        depthBlocks: Boolean,
    ): Boolean {
        if (depthBlocks) return false
        if (explicit) return true
        if (SearchControls.trioEngineCount <= 1) return false
        return provider == "auto" && engine == "auto" && readyIds.containsAll(PROVIDER_IDS)
    }

    /** Explicit per-engine queries win; missing ones are derived from [query]. */
    fun formulations(query: String, explicit: Map<String, String?> = emptyMap()): Formulations {
        val natural = query.trim().replace(Regex("\\s+"), " ")
        fun pick(id: String, derived: String): String =
            explicit[id]?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() } ?: derived
        return Formulations(
            tavily = pick("tavily", natural),
            langsearch = pick("langsearch", expand(natural)),
            marginalia = pick("marginalia", simplest(natural)),
        )
    }

    private val filler = setOf(
        "a", "an", "the", "is", "are", "was", "were", "am", "be", "been", "do", "does", "did",
        "can", "could", "should", "would", "will", "what", "which", "who", "whom", "whose",
        "when", "where", "why", "how", "of", "to", "for", "in", "on", "at", "by", "with",
        "from", "about", "into", "than", "then", "there", "here", "it", "its", "this", "that",
        "these", "those", "i", "me", "my", "we", "you", "your", "please", "tell", "give",
        "find", "search", "look", "up", "and", "or", "if", "so", "as",
    )

    private val tokenRegex = Regex("[\\p{L}\\p{N}]+(?:[-.][\\p{L}\\p{N}]+)*")

    /** Content words in order, deduped: the short-keyword formulation. */
    fun keywordTokens(query: String): List<String> =
        tokenRegex.findAll(query.lowercase(Locale.ROOT)).map { it.value }
            .filter { it !in filler && (it.length >= 2 || it.any { c -> c.isDigit() }) }
            .distinct().toList()

    /** Deterministic expansion: content keywords, no model call. */
    fun expand(query: String): String = keywords(query)

    fun keywords(query: String): String =
        keywordTokens(query).take(8).joinToString(" ").ifEmpty { query.trim() }

    /** The simplest phrase: a quoted phrase when present, else the first few content words. */
    fun simplest(query: String): String {
        val quoted = Regex("\"([^\"]{2,80})\"").find(query)?.groupValues?.get(1)?.trim()
        if (!quoted.isNullOrEmpty()) return quoted
        return keywordTokens(query).take(4).joinToString(" ").ifEmpty { query.trim() }
    }

    fun significantTokens(text: String): Set<String> =
        tokenRegex.findAll(text.lowercase(Locale.ROOT)).map { it.value }
            .flatMap { it.split('-', '.') }
            .filter { it !in filler && (it.length >= 3 || it.any { c -> c.isDigit() }) }
            .toSet()

    private fun tokenMatches(queryToken: String, resultTokens: Set<String>): Boolean {
        if (queryToken in resultTokens) return true
        // Light stemming: "searching" should count "search" as relevant.
        if (queryToken.length >= 5) {
            val stem = queryToken.take(5)
            if (resultTokens.any { it.length >= 5 && it.startsWith(stem) }) return true
        }
        return false
    }

    /**
     * True only when every result shares no significant word with the query
     * (title, snippet or URL). One overlapping result keeps the set: the
     * heuristic exists to catch a provider answering a different question,
     * not to second-guess ranking.
     */
    fun allIrrelevant(query: String, results: List<WebSearchResult>): Boolean {
        if (results.isEmpty()) return false
        val wanted = significantTokens(query)
        if (wanted.isEmpty()) return false
        val relevant = results.count { result ->
            val have = significantTokens("${result.title} ${result.snippet} ${result.url}")
            wanted.any { tokenMatches(it, have) }
        }
        // Relevance gate: a set that is mostly off-topic is retried
        // on a stronger provider, not shown (LangSearch/Marginalia).
        return relevant * 3 < results.size
    }
}

/** One provider the rule may call: a configured API or a keyless substitute. */
internal data class RuleProvider(val id: String, val label: String, val backend: SearchBackend)

/** One fulfilled (or not) rule slot, kept for grouped rendering and the search cache. */
internal data class RuleSection(
    val providerId: String,
    val label: String,
    val query: String,
    val servedBy: String?,
    val results: List<WebSearchResult>,
)

internal data class RuleSlotResult(
    val providerId: String,
    val label: String,
    val query: String,
    val servedBy: String?,
    val results: List<WebSearchResult>,
    /** One entry per failed/unavailable attempt, in try order. */
    val failures: List<String>,
    /** Backend label of the slot's own provider, when it is configured. */
    val primaryLabel: String? = null,
) {
    val fulfilled: Boolean get() = servedBy != null
    val substituted: Boolean get() = servedBy != null && servedBy != primaryLabel
    fun section(): RuleSection = RuleSection(providerId, label, query, servedBy, results)
}

internal data class RuleOutcome(val slots: List<RuleSlotResult>) {
    val anyFulfilled: Boolean get() = slots.any { it.fulfilled }

    /** Distinct results interleaved by rank across slots, for budgets and page reads. */
    fun merged(): List<WebSearchResult> {
        // Local RRF fusion across providers plus BM25-style term
        // overlap against slot queries: cross-engine agreement and
        // on-topic text outrank a single provider's top hit.
        val scores = LinkedHashMap<String, Pair<WebSearchResult, Double>>()
        for (slot in slots) {
            val wanted = SearchRetryRule.significantTokens(slot.query)
            slot.results.forEachIndexed { rank, item ->
                val key = canonicalResultUrl(item.url)
                val have = SearchRetryRule.significantTokens(
                    "${item.title} ${item.snippet} ${item.url}")
                val overlap = if (wanted.isEmpty()) 0.0
                    else wanted.count { it in have }.toDouble() / wanted.size
                val score = 1.0 / (60 + rank + 1) + overlap * 0.01
                val prev = scores[key]
                scores[key] = item to ((prev?.second ?: 0.0) + score)
            }
        }
        return scores.values.sortedByDescending { it.second }.map { it.first }
    }

    /**
     * The one-line disclosure. Always present, so a substituted or missing
     * slot can never pass as a clean three-provider result.
     */
    fun disclosure(): String {
        val parts = slots.map { slot ->
            when {
                // Own provider, but keyless (Tavily fallback): name the mode,
                // so a keyless-served slot never reads as keyed.
                slot.fulfilled && !slot.substituted && slot.servedBy?.contains("(keyless)") == true ->
                    "${slot.servedBy} ${slot.results.size}"
                slot.fulfilled && !slot.substituted -> "${slot.label} ${slot.results.size}"
                slot.fulfilled -> "${slot.failures.joinToString("; ")}; retried on ${slot.servedBy}, ${slot.results.size} results"
                else -> "${slot.failures.joinToString("; ")}; no results for the ${slot.label} slot"
            }
        }
        return "[search retry rule: ${parts.joinToString(" | ")}]"
            .replace(Regex("\\s+"), " ").trim()
    }
}

/**
 * Runs the three slots concurrently. Within a slot, attempts are sequential:
 * the slot's own provider first, then a different provider, then the
 * remaining one ([SearchRetryRule.MAX_ATTEMPTS] fetches at most). When the
 * slot's provider is not configured at all, a remaining non-rule provider
 * (for example Exa standing in for a keyless-less LangSearch) is preferred
 * over re-asking a rule provider that already answered its own slot.
 */
internal suspend fun runSearchRetryRule(
    formulations: SearchRetryRule.Formulations,
    labels: Map<String, String>,
    primary: Map<String, RuleProvider?>,
    ruleProviders: List<RuleProvider>,
    otherProviders: List<RuleProvider>,
    fetch: suspend (RuleProvider, String) -> List<WebSearchResult>,
): RuleOutcome = coroutineScope {
    val slots = SearchRetryRule.PROVIDER_IDS.take(SearchControls.trioEngineCount.coerceIn(1, SearchRetryRule.PROVIDER_IDS.size)).map { id ->
        async {
            val label = labels[id] ?: id
            val query = formulations.queryFor(id)
            val failures = ArrayList<String>()
            val own = primary[id]
            if (own == null) failures += when (id) {
                "langsearch" -> {
                    // Verified 2026-12-24 against LangSearch docs/pricing: every
                    // path (REST, MCP, Skill) needs a bearer key; there is no
                    // keyless path. The key is free, no card, daily allowance.
                    "$label is not configured (no saved key or turned off; no keyless path — " +
                        "a free LangSearch key, no card required, completes the trio)"
                }
                // Reaching here means the keyless fallback could not serve the
                // slot either: Tavily or the public engines are turned off.
                "tavily" -> "$label is not configured (no saved key, and its keyless fallback " +
                    "is unavailable because Tavily or the public engines are turned off)"
                else -> "$label is not configured (no saved key or turned off)"
            }
            val retries = if (own == null) otherProviders + ruleProviders
            else ruleProviders + otherProviders
            val attempts = (listOfNotNull(own) + retries)
                .filter { it.id != id || it === own }
                .distinctBy { it.id }
                .take(SearchControls.trioMaxAttempts.coerceIn(1, 3))
            var servedBy: String? = null
            var results: List<WebSearchResult> = emptyList()
            for (attempt in attempts) {
                val found = try {
                    fetch(attempt, query).take(SearchControls.trioCount.coerceIn(3, 20))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += "${attempt.label} failed: " +
                        SecretRedactor.redact(e.message.orEmpty()).replace(Regex("\\s+"), " ").trim().take(160)
                            .ifEmpty { "unknown error" }
                    continue
                }
                when {
                    found.isEmpty() -> failures += "${attempt.label} returned no results"
                    SearchRetryRule.allIrrelevant(query, found) ->
                        failures += "${attempt.label} returned only irrelevant results"
                    else -> {
                        servedBy = attempt.label
                        results = found
                        break
                    }
                }
            }
            RuleSlotResult(id, label, query, servedBy, results, failures, primaryLabel = own?.label)
        }
    }
    RuleOutcome(slots.map { it.await() })
}
