package com.androidharness.app.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Web search across every provider the user has turned on and made ready (a
 * saved key, a shared key, or the keyless public engines). The agent can name
 * one with the provider parameter; "auto" tries them in [SearchSetup] order and
 * falls through to the next one when a provider fails or finds nothing.
 */
class WebSearchTool(
    private val client: OkHttpClient,
    /** User's search API config, read fresh per call (may be null = keyless). */
    private val searchApi: () -> SearchApiConfig? = { null },
    /** Turn-scoped source allowance; null means the model decides. */
    private val sourceBudget: SearchSourceBudget? = null,
    /** Chat's selected research depth; null for Code and Auto. */
    private val depth: com.androidharness.app.data.SearchDepth? = null,
    private val refreshApi: suspend () -> SearchApiConfig? = { searchApi() },
    /** Reads the top results in parallel so one call returns passages, not just snippets. */
    private val pageReader: SearchPageReader? = null,
    /** Always-images chats: list pictures from the pages read, so the answer has one without another round. */
    private val pageImages: Boolean = false,
    /** Every provider that is on and ready, read fresh per call. */
    private val setup: () -> SearchSetup = { SearchSetup.single(searchApi()) },
    private val refreshSetup: suspend () -> SearchSetup = { SearchSetup.single(refreshApi()) },
    /** Result URLs already returned this turn, for the repeat note when no budget tracks them. */
    private val seenThisTurn: MutableSet<String>? = null,
) : Tool {
    override val name = "web_search"
    /**
     * Frozen text: provider setup and the turn budget used to be baked in
     * here, so toggling a search provider or changing research depth
     * rewrote this schema and broke the cached prefix from the tool list
     * onward. That live guidance now rides the committed harness context
     * via [configurationNote]; only the page-reader sentence varies, and
     * that is fixed when the registry is built.
     */
    override val description: String = buildString {
        append(
            "Search the web and return top results (title, url, date when reported, snippet). " +
                "Set freshness to day, week, month, or year for news and latest-state questions; " +
                "check the reported date before treating a result as current. " +
                "The current provider setup is stated in the harness context; leave provider on auto unless it names a better fit. " +
                "If a saved search rule names Tavily, LangSearch and Marginalia, set retry_rule=true instead of calling once per provider: " +
                "the harness fans out 10 results each and retries failures itself (it also does this automatically on auto when all three are ready).",
        )
        if (pageReader != null) {
            append(" It also reads the top result pages at the same time and returns their passages that best match the query " +
                "(set read to choose how many pages, 0 for snippets only). Those pages count as read; answer from the passages " +
                "when they cover the question, and use web_fetch only for a page that was not read or when you need more of one.")
        }
    }
    override val parametersSchema = Schema.obj(
        mapOf(
            "query" to Schema.string("The search query."),
            "count" to Schema.integer("Maximum number of results (default 8; research depth levels request a full batch of 20). " +
                "Ignored under retry_rule, which always requests 10 from each provider."),
            "retry_rule" to Schema.boolean("Enforce the saved SEARCH RETRY RULE in code: Tavily gets the natural question, LangSearch short " +
                "keywords, Marginalia the simplest phrase, 10 results each, with same-call retries on a different provider when one fails, " +
                "returns nothing, or returns only irrelevant results. Partial fulfillment is disclosed in one line."),
            "tavily_query" to Schema.string("Optional explicit natural-question formulation for Tavily under retry_rule; derived from query when omitted."),
            "langsearch_query" to Schema.string("Optional explicit short-keyword formulation for LangSearch under retry_rule; derived from query when omitted."),
            "marginalia_query" to Schema.string("Optional explicit simplest-phrase formulation for Marginalia under retry_rule; derived from query when omitted."),
            "provider" to Schema.string("Which search provider to use: auto (default) or one of the ids listed in the description. " +
                "auto tries them in order and moves on when one fails or finds nothing."),
            "engine" to Schema.string("duckduckgo | bing | brave | google | auto (default). Only for the keyless provider. A named engine is a preference: the others still run and fill in if it is blocked or rate-limited, so one call covers the chain — do not call once per engine."),
            "freshness" to Schema.string("Optional recency filter: day, week, month, year. Omit or use any for no filter."),
            "language" to Schema.string("Optional result language code, for example en or de."),
            "country" to Schema.string("Optional country code, for example US or DE."),
            "read" to Schema.integer("How many top result pages to read in parallel and return passages from (0-6). " +
                "Defaults to ${READ_DEFAULT} in Chat; 0 returns snippets only."),
        ),
        required = listOf("query"),
    )
    override val isReadOnly = true

    private val keyless = KeylessSearchBackend()

    internal suspend fun configurationNote(): String {
        val current = refreshSetup()
        val guide = providerGuide(current).trim()
        val budgetNote = sourceBudget?.let {
            " This turn allows at most ${it.maxSources} distinct sources; the tool stops returning new sources when the budget is used."
        }.orEmpty()
        val ready = current.apis.filter { usable(it) }.mapNotNull { searchBackendFor(it)?.label }
        val missing = current.apis.filterNot { usable(it) }.map { SearchProviders.name(it.provider) ?: it.provider }
        val base = when {
            ready.isNotEmpty() -> "Search providers ready to use (a saved API key is available for each): ${ready.joinToString(", ")}" +
                (if (current.keyless) ", plus the keyless public engines" else "") + ". " +
                "Use web_search normally: the harness supplies the keys automatically. Pick a provider when one fits the query better, " +
                "otherwise leave provider on auto. Do not ask the user to paste keys. " +
                (if (current.config("tavily")?.keys?.isNotEmpty() == true) "web_fetch also uses Tavily Extract and cached full-page content automatically. " else "") +
                "Do not navigate to search-engine websites to bypass these tools. Search snippets are not full page reads. Report API failures and unavailable pages honestly."
            missing.isNotEmpty() -> "${missing.joinToString(", ")} is turned on for search, but has no saved API key. web_search reports this explicitly; the user can fix it in Web search settings."
            current.keyless -> "No search API key is saved. web_search uses public keyless engines. Use web_fetch for pages and browser_read for JavaScript pages."
            else -> "Every search provider is turned off in Web search settings, so web_search cannot run. Use web_fetch with known URLs."
        }
        val readyIds = trioReadyIds(current)
        val ruleNote = if (readyIds.containsAll(SearchRetryRule.PROVIDER_IDS)) {
            " Search retry rule is enforced in code: an auto web_search fans out to Tavily (natural question), LangSearch (short keywords) " +
                "and Marginalia (simplest phrase), 10 results each, retrying a failed, empty or irrelevant provider on a different one in the " +
                "same call and disclosing any shortfall in one line. Do not call web_search three times or set count for this; name a provider " +
                "only when you deliberately want just that one." +
                (if (tavilyKeylessServes(current)) {
                    " No Tavily key is saved, so the Tavily slot runs on its free keyless fallback (rate-limited) " +
                        "and the result disclosure says so; a saved Tavily key replaces it."
                } else "")
        } else ""
        return base + (if (guide.isBlank()) "" else " $guide") + ruleNote + budgetNote
    }

    private fun usable(config: SearchApiConfig): Boolean =
        config.keys.isNotEmpty() || SearchProviders.info(config.provider)?.sharedKey != null

    /**
     * True when Tavily's verified keyless mode serves its trio slot: no
     * usable saved Tavily key, Tavily itself not turned off, and the public
     * engines (which the keyless fallback rides) on. LangSearch has no such
     * path, so it is never added this way.
     */
    private fun tavilyKeylessServes(current: SearchSetup): Boolean =
        current.keyless && "tavily" !in current.disabled &&
            SearchProviders.info("tavily")?.keylessFallback == true &&
            current.apis.none { it.provider == "tavily" && usable(it) }

    /** Trio slots their own provider can serve, counting Tavily keyless as Tavily. */
    private fun trioReadyIds(current: SearchSetup): Set<String> =
        current.apis.filter { usable(it) }.map { it.provider }.toSet() +
            if (tavilyKeylessServes(current)) setOf("tavily") else emptySet()

    private fun providerGuide(current: SearchSetup): String = buildString {
        val ids = current.providerIds
        if (ids.isEmpty()) {
            append(" Every search provider is turned off in Settings, so this tool cannot run.")
            return@buildString
        }
        if (ids.size == 1 && current.apis.size == 1) {
            val name = SearchProviders.name(ids[0]) ?: ids[0]
            append(" Every search uses $name with the saved key. API authentication, quota and rate-limit failures " +
                "are reported explicitly; do not switch to scraping or repeat unchanged requests.")
            return@buildString
        }
        append(" Providers the user turned on (id: what it is good for):")
        current.apis.forEach { config ->
            val info = SearchProviders.info(config.provider) ?: return@forEach
            append(" ${info.id}: ${info.strength};")
        }
        if (current.keyless) append(" ${SearchProviders.KEYLESS}: ${SearchProviders.KEYLESS_STRENGTH}; choose its engine with 'engine'.")
        append(" Leave provider on auto for ordinary searches; name one when the query suits it, or to get a second, independent set of results.")
    }

    /** A run-scoped copy that spends from this turn's source and read budgets. */
    fun forDepth(depth: com.androidharness.app.data.SearchDepth, images: Boolean = false): WebSearchTool =
        WebSearchTool(
            client, searchApi,
            depth.maxSources?.let { SearchSourceBudget(it, researchReadLimit(depth), researchReadMinimum(depth)) },
            depth,
            refreshApi,
            pageReader,
            images,
            setup,
            refreshSetup,
            seenThisTurn = if (depth.maxSources == null) java.util.Collections.synchronizedSet(HashSet()) else null,
        )

    internal fun budget(): SearchSourceBudget? = sourceBudget

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val started = System.nanoTime()
        val shown = ArrayList<WebSearchResult>()
        val result = search(args, shown).let { found ->
            val note = repeatNote(shown)
            if (note.isEmpty()) found else found.copy(output = found.output + note)
        }
        val searchMs = (System.nanoTime() - started) / 1_000_000
        val query = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val wanted = (args["read"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: if (depth != null) READ_DEFAULT else 0).coerceIn(0, READ_MAX)
        val reader = pageReader
        if (!result.ok || shown.isEmpty() || reader == null || wanted == 0 || depth == com.androidharness.app.data.SearchDepth.OFF) {
            researchTiming("web_search: ${searchMs}ms, ${shown.size} results, no page reads")
            return result
        }
        val outcome = reader.read(query, shown, wanted, sourceBudget)
        researchTiming("web_search: search ${searchMs}ms, total ${(System.nanoTime() - started) / 1_000_000}ms")
        if (outcome.attempted == 0) return result
        val passages = buildString {
            append("\n\n")
            if (outcome.pages.isEmpty()) {
                append("[Read ${outcome.loaded} of ${outcome.attempted} top pages, but none had passages matching the query. " +
                    "Use web_fetch on the strongest result if the snippets are not enough.]")
            } else {
                append(SearchPassages.render(outcome.pages))
                if (outcome.unread.isNotEmpty() && outcome.loaded < wanted) {
                    append("\n[Not read in time or blocked: ${outcome.unread.joinToString(", ")}. Use web_fetch if one of them matters.]")
                }
            }
            if (pageImages) {
                val images = outcome.pages.flatMap { WebResultCache.getPageImages(it.result.url).orEmpty() }
                if (images.isNotEmpty()) append("\n").append(PageImageText.render(images, 4))
            }
            sourceBudget?.let { budget ->
                append("\n[pages read this turn: ${budget.pagesRead}")
                budget.maxReads?.let { append('/').append(it) }
                append(']')
            }
        }
        return result.copy(output = result.output + passages, research = sourceBudget?.receipt(backend = result.research?.backend) ?: result.research)
    }
    private fun prioritizeSearchChain(query: String, chain: List<Pair<SearchApiConfig, SearchBackend>>): List<Pair<SearchApiConfig, SearchBackend>> { val q = query.lowercase(); val order = when { listOf("latest", "today", "news", "price", "near me", "hours", "weather", "score", "status", "2026", "2027", "release", "version", "buy", "cost").any { q.contains(it) } -> listOf("serpapi", "serper", "brave", "tavily", "exa", "linkup", "langsearch", "jina", "firecrawl", "marginalia"); listOf("how to", "docs", "documentation", "api", "compare", "vs", "why", "paper", "research", "guide", "tutorial", "error", "fix", "code").any { q.contains(it) } -> listOf("tavily", "exa", "linkup", "jina", "brave", "serpapi", "serper", "langsearch", "firecrawl", "marginalia"); listOf("blog", "essay", "indie", "personal", "forum", "opinion", "story").any { q.contains(it) } -> listOf("marginalia", "exa", "tavily", "langsearch", "brave", "serpapi", "serper", "linkup", "jina", "firecrawl"); else -> return chain }; return chain.sortedBy { order.indexOf(it.first.provider).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } } }
    
    private suspend fun search(args: JsonObject, shown: MutableList<WebSearchResult>): ToolResult {
        val rawQuery = args["query"]?.jsonPrimitive?.content
            ?: throw ToolFailure("Missing required argument: query")
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            return ToolResult(true, "No search results for empty query.")
        }
        val rawCount = args["count"]?.jsonPrimitive?.content?.toIntOrNull()
        if (rawCount != null && rawCount <= 0) {
            throw ToolFailure("count must be greater than 0.")
        }
        val budget = sourceBudget
        if (budget != null && budget.remaining == 0) {
            return ToolResult(true, exhaustedText())
        }
        val count = searchBatchCount(depth, rawCount, budget?.remaining ?: Int.MAX_VALUE)
        val requested = args["engine"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: "auto"
        val validEngines = setOf("auto", "duckduckgo", "bing", "brave", "google")
        if (requested !in validEngines) {
            throw ToolFailure("Unknown engine '$requested'. Supported engines: auto, duckduckgo, bing, brave, google.")
        }
        val freshness = args["freshness"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?.takeIf { it.isNotBlank() && it != "any" }
        if (freshness != null && freshness !in setOf("day", "week", "month", "year")) {
            throw ToolFailure("Unknown freshness '$freshness'. Use day, week, month, year, or omit it.")
        }
        val language = args["language"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val country = args["country"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val deep = depth in setOf(
            com.androidharness.app.data.SearchDepth.DEEP,
            com.androidharness.app.data.SearchDepth.DEEP_RESEARCH,
            com.androidharness.app.data.SearchDepth.MAX_RESEARCH,
        )
        val readCount = (args["read"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: if (depth != null && pageReader != null) READ_DEFAULT else 0).coerceIn(0, READ_MAX)
            .let { if (pageReader == null || depth == com.androidharness.app.data.SearchDepth.OFF) 0 else it }
        val options = SearchOptions(requested, freshness, language, country, deep, readPages = readCount > 0)
        val searchClient = client.newBuilder()
            .readTimeout(25, TimeUnit.SECONDS)
            .build()

        val current = refreshSetup()
        val provider = args["provider"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "auto"
        // Saved SEARCH RETRY RULE, enforced here rather than by model memory:
        // explicit retry_rule / per-engine queries, or auto with the whole
        // Tavily+LangSearch+Marginalia trio ready. Count is normalized to
        // 10 each inside the rule, whatever the model asked for.
        val explicitQueries = SearchRetryRule.PROVIDER_IDS.associateWith { id ->
            args[id + "_query"]?.jsonPrimitive?.contentOrNull
        }
        val explicitRule = args["retry_rule"]?.jsonPrimitive
            ?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() } == true ||
            explicitQueries.values.any { !it.isNullOrBlank() }
        val depthBlocksRule = depth == com.androidharness.app.data.SearchDepth.OFF ||
            depth == com.androidharness.app.data.SearchDepth.INSTANT
        if (explicitRule && depthBlocksRule) {
            return ToolResult(false, "[search retry rule not applied: this research depth allows at most " +
                "${budget?.maxSources ?: 0} sources, fewer than the rule's 10 results from each of Tavily, LangSearch and Marginalia; " +
                "raise the research depth or search without retry_rule]")
        }
        val readyIds = trioReadyIds(current)
        if (explicitRule && SearchRetryRule.applies(explicitRule, provider, requested, readyIds, depthBlocksRule)) {
            return searchRetryRule(current, query, explicitQueries, options, searchClient, shown)
        }
        val available = current.providerIds
        if (provider != "auto" && provider !in available) {
            val known = provider == SearchProviders.KEYLESS || SearchProviders.info(provider) != null
            throw ToolFailure(
                (if (known) "The $provider search provider is turned off or has no saved key." else "Unknown search provider '$provider'.") +
                    (if (available.isEmpty()) " Every provider is turned off in Web search settings."
                    else " Available: auto, ${available.joinToString(", ")}."),
            )
        }
        // A specific keyless engine only makes sense on the keyless provider.
        val wantsKeyless = provider == SearchProviders.KEYLESS || (provider == "auto" && requested != "auto" && current.keyless)
        val apis = when {
            wantsKeyless -> emptyList()
            provider == "auto" -> current.apis
            else -> listOfNotNull(current.config(provider)) + current.apis.filter { it.provider != provider }
        }
        val useKeyless = current.keyless && (provider == "auto" || wantsKeyless || apis.isNotEmpty())
        val notes = StringBuilder()
        val unusable = apis.filterNot { usable(it) }
        if (unusable.isNotEmpty() && apis.size == unusable.size && !useKeyless) {
            return ToolResult(false, "${unusable.first().provider} search API is selected but it has no enabled saved key. " +
                "Add or turn on a key in Web search settings.")
        }
        if (apis.isEmpty() && !useKeyless) {
            return ToolResult(false, "Every web search provider is turned off in Web search settings. Turn one on, or use web_fetch with a known URL.")
        }
        val chain = apis.filter { usable(it) }.mapNotNull { config -> searchBackendFor(config)?.let { config to it } }
        val rankedChain = if (provider == "auto" && chain.size > 1) {
            prioritizeSearchChain(query, chain)
        } else chain    
        val cacheKey = listOf(
            provider, chain.joinToString(",") { it.second.label }, useKeyless, query, count, options.engine,
            options.freshness, options.language, options.country, options.deep, options.readPages,
            chain.joinToString(",") { it.first.credentialIdentity() },
        ).joinToString("|")
        WebResultCache.getSearch(cacheKey)?.let { cached ->
            val suffix = (cached.via?.let { "\n[via $it]" } ?: "") + "\n[cached search; no new API request]"
            val diag = "[search diagnostics: cache hit via ${cached.via ?: "unknown"}, " +
                "${minOf(cached.results.size, count)} shown; no provider attempted]\n"
            return render(cached.results, count, diag, suffix, shown)
        }
        val failures = ArrayList<String>()
        val empty = ArrayList<String>()
        val attempted = ArrayList<String>()
        fun providerName(entry: Pair<SearchApiConfig, SearchBackend>) =
            SearchProviders.name(entry.first.provider) ?: entry.second.label
        fun diagnostics(skipped: List<String>): String {
            val skippedText = if (skipped.isEmpty()) "none" else skipped.joinToString(", ")
            return "[search diagnostics: attempted ${attempted.joinToString(", ").ifEmpty { "none" }}; " +
                "skipped $skippedText]\n"
        }
        for ((index, entry) in rankedChain.withIndex()) {
            val (_, backend) = entry
            val name = providerName(entry)
            try {
                val outcome = backend.fetch(searchClient, query, count, options)
                if (outcome.results.isEmpty()) {
                    empty += backend.label
                    attempted += "$name empty 0"
                    continue
                }
                if (provider == "auto" && index < rankedChain.lastIndex && SearchRetryRule.allIrrelevant(query, outcome.results)) 
                { failures += "${backend.label} returned off-topic results"
                    attempted += "$name off-topic ${outcome.results.size}"; continue }
                WebResultCache.putSearch(cacheKey, outcome)
                val suffix = buildString {
                    if (requested != "auto") {
                        // The engine selector is keyless-only; say so instead of
                        // silently returning different results than asked for.
                        append("\n[note: the engine parameter is ignored; ${backend.label} is active]")
                    }
                    append("\n[via ").append(outcome.via ?: backend.label).append(']')
                }
                attempted += "$name ok ${minOf(outcome.results.size, count)}"
                val skipped = rankedChain.drop(index + 1).map { "${providerName(it)} not tried after success" } +
                    unusable.map { "${SearchProviders.name(it.provider) ?: it.provider} no enabled key" } +
                    if (useKeyless) listOf("Public engines not tried after success") else emptyList()
                return render(outcome.results, count,
                    diagnostics(skipped) + fallThroughNote(failures, empty, backend.label), suffix, shown)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "${backend.label} failed: ${SecretRedactor.redact(e.message.orEmpty())}"
                attempted += "$name failed 0"
            }
        }
        if (!useKeyless) {
            if (failures.isEmpty()) {
                val names = empty.joinToString(" and ")
                return render(emptyList(), count,
                    diagnostics(unusable.map { "${SearchProviders.name(it.provider) ?: it.provider} no enabled key" }) +
                        "$names returned no results. Try a different query.\n",
                    "\n[via ${empty.lastOrNull().orEmpty()}]")
            }
            val list = (failures + empty.map { "$it returned no results" }).joinToString("; ")
            return ToolResult(false, diagnostics(
                unusable.map { "${SearchProviders.name(it.provider) ?: it.provider} no enabled key" }) + "$list. " +
                (if (chain.size == 1) "The selected API was not replaced with anonymous scraping. "
                else "Keyless public engines are turned off, so they were not tried. ") +
                "Check the API key, available credits, or the reported cooldown.")
        }
        notes.append(fallThroughNote(failures, empty, "the keyless engines"))

        val outcome = try {
            keyless.fetch(searchClient, query, count, options)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ToolFailure) {
            return ToolResult(
                false,
                notes.toString() + e.message,
            )
        } catch (e: Exception) {
            return plainToolErrorResult("web_search", e).let { it.copy(output = notes.toString() + it.output) }
        }
        WebResultCache.putSearch(cacheKey, outcome)
        attempted += "Public engines ok ${minOf(outcome.results.size, count)}"
        val suffix = outcome.via?.let { "\n[via $it]" } ?: ""
        return render(outcome.results, count,
            diagnostics(unusable.map { "${SearchProviders.name(it.provider) ?: it.provider} no enabled key" }) +
                notes.toString(), suffix, shown)
    }

    /**
     * One call, three providers, 10 results each (see [SearchRetryRule]).
     * Configured providers are used as-is. Without a saved Tavily key, the
     * Tavily slot's own provider is its keyless backend (public engines on,
     * Tavily not turned off), disclosed as "Tavily (keyless)" rather than as
     * a substitution. A still-missing slot provider is filled by a remaining
     * configured provider first, then keyless substitutes (Exa keyless, the
     * keyless engines, Tavily keyless) when keyless search is on. LangSearch
     * has no keyless backend, so without a saved LangSearch key its slot is
     * served by a substitute and the disclosure says so — the trio is not
     * claimed complete in that case.
     */
    private suspend fun searchRetryRule(
        current: SearchSetup,
        query: String,
        explicitQueries: Map<String, String?>,
        options: SearchOptions,
        searchClient: OkHttpClient,
        shown: MutableList<WebSearchResult>,
    ): ToolResult {
        val formulations = SearchRetryRule.formulations(query, explicitQueries)
        val configured = current.apis.filter { usable(it) }.mapNotNull { config ->
            searchBackendFor(config)?.let { config to RuleProvider(config.provider, it.label, it) }
        }
        val byId = configured.associate { it.second.id to it.second }
        // Tavily keyless is the Tavily slot's own provider, not a substitute:
        // same slot id, keyless label kept for the disclosure.
        val tavilyKeyless = if (tavilyKeylessServes(current)) {
            RuleProvider("tavily", "Tavily (keyless)", TavilyKeylessBackend())
        } else null
        val primary = SearchRetryRule.PROVIDER_IDS.associateWith { id ->
            byId[id] ?: tavilyKeyless?.takeIf { id == "tavily" }
        }
        val ruleProviders = SearchRetryRule.PROVIDER_IDS.mapNotNull { primary[it] }
        val keylessSubstitutes = if (current.keyless) listOfNotNull(
            RuleProvider("exa-keyless", "Exa (keyless)", ExaKeylessMcpBackend()),
            RuleProvider(SearchProviders.KEYLESS, keyless.label, keyless),
            // Already the Tavily slot's own provider above; retrying the same
            // rate-limited keyless backend for another slot would just 429.
            if (tavilyKeyless == null) {
                RuleProvider("tavily-keyless", "Tavily (keyless)", TavilyKeylessBackend())
            } else null,
        ) else emptyList()
        val otherProviders = configured.map { it.second }.filter { it.id !in SearchRetryRule.PROVIDER_IDS } +
            keylessSubstitutes
        val labels = SearchRetryRule.PROVIDER_IDS.associateWith { SearchProviders.name(it) ?: it }
        val cacheKey = listOf(
            "retry-rule", formulations.tavily, formulations.langsearch, formulations.marginalia,
            configured.joinToString(",") { it.second.label }, current.keyless,
            // Keyless-primary vs substituted Tavily slot must not share a cache entry.
            primary.values.joinToString(",") { it?.label.orEmpty() },
            options.freshness, options.language, options.country, options.deep, options.readPages,
            configured.joinToString(",") { it.first.credentialIdentity() },
        ).joinToString("|")
        WebResultCache.getSearch(cacheKey)?.let { cached ->
            return renderRule(cached.sections, cached.note.orEmpty(), cached.via, shown, cached = true)
        }
        val outcome = runSearchRetryRule(formulations, labels, primary, ruleProviders, otherProviders) { provider, slotQuery ->
            provider.backend.fetch(searchClient, slotQuery, SearchRetryRule.COUNT, options).results
        }
        val disclosure = outcome.disclosure()
        if (!outcome.anyFulfilled) {
            return ToolResult(false, disclosure +
                " Try a different query, or check the provider keys in Web search settings.")
        }
        val via = outcome.slots.mapNotNull { it.servedBy }.distinct().joinToString("+")
        val sections = outcome.slots.map { it.section() }
        // A partial outcome is not cached: repeating the search must retry
        // the failed slot, not replay its failure for the cache TTL.
        if (outcome.slots.all { it.fulfilled }) {
            WebResultCache.putSearch(cacheKey, SearchOutcome(outcome.merged(), via, note = disclosure, sections = sections))
        }
        return renderRule(sections, disclosure, via, shown, cached = false)
    }

    /** Grouped rule output: disclosure line first, then one section per provider slot. */
    private fun renderRule(
        sections: List<RuleSection>,
        disclosure: String,
        via: String?,
        shown: MutableList<WebSearchResult>,
        cached: Boolean,
    ): ToolResult {
        val merged = RuleOutcome(sections.map {
            RuleSlotResult(it.providerId, it.label, it.query, it.servedBy, it.results, emptyList(), primaryLabel = it.servedBy)
        }).merged()
        val budget = sourceBudget
        val claimed = budget?.claim(merged) ?: merged
        shown += claimed
        val claimedUrls = claimed.map { canonicalResultUrl(it.url) }.toSet()
        val out = StringBuilder(disclosure)
        if (cached) out.append("\n[cached search; no new API request]")
        if (claimed.isNotEmpty() && claimed.size < merged.size) {
            out.append("\n[budget: ").append(claimed.size).append(" of ").append(merged.size)
                .append(" distinct results shown; the rest exceeded this turn's source budget]")
        }
        if (claimed.isEmpty() && merged.isNotEmpty()) {
            out.append("\n").append(
                if (budget != null && budget.remaining == 0) exhaustedText()
                else "[No new sources found; ${budget?.remaining} of ${budget?.maxSources} sources remain this turn. Try a different query angle.]"
            )
        }
        for (section in sections) {
            val kept = section.results.filter { canonicalResultUrl(it.url) in claimedUrls }
            out.append("\n\n[")
            out.append(section.label)
            if (section.servedBy != null && section.servedBy != section.label &&
                (!section.servedBy.startsWith(section.label) || "(keyless)" in section.servedBy)) {
                out.append(" slot served by ").append(section.servedBy)
            }
            out.append(" · ").append(kept.size).append(" results · query: \"")
                .append(section.query.replace("\n", " ")).append("\"]\n")
            out.append(
                if (kept.isEmpty()) "(no results; see the disclosure above)"
                else WebSearchText.render(kept, SearchRetryRule.COUNT)
            )
        }
        out.append("\n[via ").append(via.orEmpty()).append(']')
        if (budget != null) {
            out.append("\n[sources this turn: ${budget.used}/${budget.maxSources}, ${budget.remaining} remaining")
            if (budget.minReads > 0) out.append("; pages read: ${budget.pagesRead}/${budget.minReads} required")
            out.append(']')
        }
        return ToolResult(true, out.toString(),
            research = budget?.receipt(backend = via) ?: com.androidharness.app.core.ResearchReceipt(backend = via))
    }

    /**
     * Says how many of these results earlier searches this turn already
     * returned. Information only: the agent still decides whether to go on.
     */
    internal fun repeatNote(shown: List<WebSearchResult>): String {
        val seen = seenThisTurn ?: return ""
        if (shown.isEmpty()) return ""
        val keys = shown.map { canonicalResultUrl(it.url) }.filter { it.isNotEmpty() }.distinct()
        if (keys.isEmpty()) return ""
        val repeated = synchronized(seen) { keys.count { !seen.add(it) } }
        return when {
            repeated == keys.size -> "\n[All ${keys.size} results were already returned by earlier searches this turn; this query found nothing new.]"
            repeated * 2 >= keys.size -> "\n[$repeated of ${keys.size} results were already returned by earlier searches this turn.]"
            else -> ""
        }
    }

    /** Tells the agent which providers were skipped on the way to the one that answered. */
    private fun fallThroughNote(failures: List<String>, empty: List<String>, used: String): String {
        if (failures.isEmpty() && empty.isEmpty()) return ""
        val parts = failures + empty.map { "$it returned no results" }
        return "[${parts.joinToString("; ")}; used $used instead]\n"
    }

    private fun render(
        results: List<WebSearchResult>,
        count: Int,
        prefix: String,
        suffix: String,
        shown: MutableList<WebSearchResult> = ArrayList(),
    ): ToolResult {
        val varied = diversifyResults(results)
        val budget = sourceBudget
        if (budget == null) {
            shown += varied.take(count)
            return ToolResult(true, prefix + WebSearchText.render(varied, count) + suffix,
                research = com.androidharness.app.core.ResearchReceipt(backend = suffix.substringAfter("[via ", "").substringBefore(']')))
        }
        val claimed = budget.claim(varied.take(count))
        shown += claimed
        if (claimed.isEmpty()) {
            val message = if (budget.remaining == 0) exhaustedText()
            else "[No new sources found; ${budget.remaining} of ${budget.maxSources} sources remain this turn. Try a different query angle.]"
            return ToolResult(true, prefix + message + suffix, research = budget.receipt(backend = suffix.substringAfter("[via ", "").substringBefore(']')))
        }
        val push = when (depth) {
            com.androidharness.app.data.SearchDepth.DEEP ->
                if (pageReader != null) ". Pages read below count; use web_fetch for other strong results before answering."
                else ". Read the strongest pages with web_fetch before answering."
            com.androidharness.app.data.SearchDepth.DEEP_RESEARCH,
            com.androidharness.app.data.SearchDepth.MAX_RESEARCH ->
                ". Keep searching different angles and read the strongest pages with web_fetch until the budget is used."
            else -> ""
        }
        val note = buildString {
            append("\n[sources this turn: ${budget.used}/${budget.maxSources}, ${budget.remaining} remaining")
            if (budget.minReads > 0) {
                append("; pages read: ${budget.pagesRead}/${budget.minReads} required")
            }
            append(push)
            append(']')
        }
        return ToolResult(true, prefix + WebSearchText.render(claimed, claimed.size) + suffix + note,
            research = budget.receipt(backend = suffix.substringAfter("[via ", "").substringBefore(']')))
    }

    private companion object {
        const val READ_DEFAULT = 4
        const val READ_MAX = 6
    }

    private fun exhaustedText(): String {
        val budget = sourceBudget ?: return ""
        return "[Search source limit reached: ${budget.used}/${budget.maxSources} sources this turn. " +
            "Do not search again; read the strongest pages already found with web_fetch, then answer from what you have.]"
    }
}

/**
 * Decides when http_request attaches the stored GitHub token. API hosts
 * (api.github.com, uploads.github.com) get it AUTOMATICALLY, anonymous API
 * calls from the main agent were a standing footgun (60 req/h rate limit,
 * private repos 404). Explicit true widens to other github.com /
 * githubusercontent.com hosts; explicit false never attaches. The token is
 * NEVER attached for any other host, whatever the arguments say.
 */
internal val HTTP_TOOL_USER_AGENT: String =
    "AndroidHarness/${com.androidharness.app.BuildConfig.VERSION_NAME} (+https://github.com/Sanuu7/AndroidHarness)"

internal fun httpReason(code: Int): String? = when (code) {
    200 -> "OK"; 201 -> "Created"; 202 -> "Accepted"; 204 -> "No Content"
    301 -> "Moved Permanently"; 302 -> "Found"; 304 -> "Not Modified"; 307 -> "Temporary Redirect"; 308 -> "Permanent Redirect"
    400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
    408 -> "Request Timeout"; 409 -> "Conflict"; 410 -> "Gone"; 413 -> "Content Too Large"; 415 -> "Unsupported Media Type"
    418 -> "I'm a teapot"; 422 -> "Unprocessable Content"; 429 -> "Too Many Requests"
    500 -> "Internal Server Error"; 501 -> "Not Implemented"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"; 504 -> "Gateway Timeout"
    else -> null
}

internal object GithubAuthPolicy {
    fun shouldAttach(host: String?, explicit: Boolean?): Boolean {
        val h = host?.lowercase()?.trimEnd('.') ?: return false
        return when (explicit) {
            false -> false
            true -> h == "github.com" || h.endsWith(".github.com") ||
                h == "githubusercontent.com" || h.endsWith(".githubusercontent.com")
            null -> h == "api.github.com" || h == "uploads.github.com"
        }
    }
}

internal object HttpBinaryDetector {
    fun isBinaryMediaType(mediaType: MediaType?): Boolean {
        if (mediaType == null) return false
        val type = mediaType.type.lowercase()
        val subtype = mediaType.subtype.lowercase()
        if (type == "text") return false
        if (subtype == "svg+xml") return false
        if (type in setOf("image", "audio", "video", "font")) return true
        if (subtype == "json" || subtype.endsWith("+json")) return false
        if (subtype == "xml" || subtype.endsWith("+xml")) return false
        if (subtype == "yaml" || subtype == "x-yaml" || subtype.endsWith("+yaml")) return false
        if (subtype == "javascript" || subtype == "x-javascript" || subtype == "ecmascript") return false
        if (subtype == "graphql" || subtype == "x-www-form-urlencoded") return false
        if (subtype == "sql" || subtype == "csv") return false
        return true
    }
}

/** Generic HTTP client for testing APIs. */
class HttpRequestTool(
    private val client: OkHttpClient,
    /** Stored GitHub token from the app's encrypted settings (lazy, may be null). */
    private val githubToken: () -> String? = { null },
    /**
     * Resolver for the public-address validation/pinning below. Null uses
     * the client's resolver (the system resolver in production); tests
     * inject a fake so fake hosts never hit real DNS. Validation and
     * pinning run the same either way.
     */
    dnsResolver: okhttp3.Dns? = null,
) : Tool {
    private val dnsResolver: okhttp3.Dns = dnsResolver ?: client.dns
    override val name = "http_request"
    override val description =
        "Send an HTTP request (GET/POST/PUT/PATCH/DELETE) with optional headers and body. " +
        "Public addresses only; localhost/private destinations are blocked and redirects are not followed. " +
        "Returns status, headers and the truncated response body. Requests to api.github.com " +
        "and uploads.github.com are authenticated with the configured GitHub token automatically " +
        "(set github_auth=false to go anonymous); github_auth=true extends auth to other " +
        "github.com/githubusercontent.com hosts."
    override val parametersSchema = Schema.obj(
        mapOf(
            "method" to Schema.string("HTTP method. Defaults to GET."),
            "url" to Schema.string("The request URL."),
            "headers" to kotlinx.serialization.json.buildJsonObject {
                put("type", "object")
                put("description", "Request headers as key/value pairs.")
                putJsonObject("additionalProperties") { put("type", "string") }
            },
            "body" to Schema.string("Request body (for POST/PUT/PATCH)."),
            "content_type" to Schema.string("Body content type. Defaults to application/json."),
            "github_auth" to Schema.boolean(
                "GitHub token handling. Omitted: attach automatically for api.github.com and " +
                    "uploads.github.com. true: also attach for other github.com / " +
                    "githubusercontent.com hosts. false: never attach (anonymous request).",
            ),
        ),
        required = listOf("url"),
    )
    // Tool-level flag only keeps plain GETs available to read-only agents;
    // approval is per call (see NetCallPolicy). A mutating or authenticated
    // request is never read-only.
    override val isReadOnly = true
    override fun isReadOnlyCall(args: JsonObject): Boolean = NetCallPolicy.httpRequestIsReadOnly(args)
    override fun grantKeyFor(args: JsonObject): String = NetCallPolicy.exactCallGrantKey(name, args)

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val url = args["url"]?.jsonPrimitive?.content
                ?: throw ToolFailure("Missing required argument: url")
            val method = (args["method"]?.jsonPrimitive?.content ?: "GET").uppercase()
            val body = args["body"]?.jsonPrimitive?.content
            val contentType = args["content_type"]?.jsonPrimitive?.content ?: "application/json"
            val githubAuth = args["github_auth"]
                ?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
            val host = runCatching { url.toHttpUrlOrNull()?.host }.getOrNull()
            val attachAuth = GithubAuthPolicy.shouldAttach(host, githubAuth)
            val token = if (attachAuth) githubToken() else null

            // OkHttp's bare "okhttp/x" agent is refused by sites that ask clients to identify
            // themselves (Wikipedia, for one). A headers argument can still replace it.
            val builder = Request.Builder().url(url).header("User-Agent", HTTP_TOOL_USER_AGENT)
            // Attached first so an explicit user Authorization header wins.
            if (attachAuth && token != null) {
                builder.header("Authorization", "Bearer $token")
            }
            args["headers"]?.jsonObject?.forEach { (key, value) ->
                builder.header(key, value.jsonPrimitive.content)
            }
            val requestBody = body?.toRequestBody(contentType.toMediaTypeOrNull())
            when (method) {
                "GET" -> builder.get()
                "DELETE" -> if (body == null) builder.delete() else builder.delete(requestBody)
                "HEAD" -> builder.head()
                else -> builder.method(method, requestBody ?: "".toRequestBody(contentType.toMediaTypeOrNull()))
            }

            try {
                val request = builder.build()
                val addresses = PublicHttpAddresses.resolvePublic(dnsResolver, request.url.host)
                val reqClient = client.newBuilder()
                    .proxy(java.net.Proxy.NO_PROXY)
                    .dns(PublicHttpAddresses.pinnedDns(dnsResolver, request.url.host, addresses))
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectionPool(okhttp3.ConnectionPool())
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
                reqClient.newCall(request).execute().use { resp ->
                    val sb = StringBuilder()
                    sb.append("HTTP ").append(resp.code)
                    // HTTP/2 has no reason phrase; fall back to the standard one instead of a trailing space.
                    (resp.message.trim().ifEmpty { httpReason(resp.code) })?.let { sb.append(' ').append(it) }
                    sb.append('\n')
                    val headers = (0 until minOf(resp.headers.size, 12))
                        .map { resp.headers.name(it) to resp.headers.value(it) }
                    headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append('\n') }
                    sb.append('\n')
                    val body = resp.body
                    val mediaType = body?.contentType()
                    if (HttpBinaryDetector.isBinaryMediaType(mediaType)) {
                        val mime = mediaType?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream"
                        val len = if ((body?.contentLength() ?: -1L) >= 0L) {
                            body!!.contentLength()
                        } else {
                            body?.bytes()?.size?.toLong() ?: 0L
                        }
                        sb.append("[binary content: $mime, $len bytes]")
                    } else {
                        val bytes = body?.bytes() ?: ByteArray(0)
                        if (mediaType == null && bytes.isNotEmpty() && com.androidharness.app.workspace.isBinaryStream(java.io.ByteArrayInputStream(bytes))) {
                            sb.append("[binary content: application/octet-stream, ${bytes.size} bytes]")
                        } else {
                            val respBody = bytes.toString(mediaType?.charset() ?: Charsets.UTF_8)
                            sb.append(respBody.take(20_000))
                            if (respBody.length > 20_000) sb.append("\n[truncated]")
                        }
                    }
                    if (attachAuth && token == null) {
                        sb.append("\n[note: no GitHub token configured; request sent anonymously; " +
                            "set one in Settings → GitHub for private repos and the 5000 req/h limit]")
                    }
                    if (attachAuth && token != null && (resp.code == 401 || resp.code == 403)) {
                        sb.append("\n[note: GitHub refused an AUTHENTICATED request (" + resp.code + "): " +
                            "check the token's validity/scopes with doctor --github]")
                    }
                    ToolResult(true, sb.toString())
                }
            } catch (e: Exception) {
                plainToolErrorResult("http_request", e)
            }
        }
}
