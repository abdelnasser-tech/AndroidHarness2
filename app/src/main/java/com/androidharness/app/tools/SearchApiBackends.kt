package com.androidharness.app.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.LocalDate

/**
 * A search API that takes one key per request. Each call walks the saved keys
 * in order and moves on when one is refused, out of credit or rate limited,
 * the same way the Brave and Tavily backends do.
 */
internal abstract class KeyedSearchBackend(private val apiKeys: List<String>) : SearchBackend {
    internal abstract fun request(key: String, query: String, count: Int, options: SearchOptions): Request
    protected abstract fun parse(body: String): List<WebSearchResult>

    /** Some APIs answer HTTP 200 and put the real status in the body. */
    internal open fun bodyStatus(body: String): Int? = null

    /** Full page text that came with the results, keyed by URL. */
    protected open fun pages(body: String): Map<String, String> = emptyMap()

    /** Maps a provider's own way of saying "this key is out of credit" onto the status key failover understands. */
    internal open fun keyStatus(status: Int): Int = status

    /** False for shared/keyless credentials: one attempt, a 429 moves on instead of resending. */
    internal open val retryTransient: Boolean = true

    override suspend fun fetch(
        client: OkHttpClient,
        query: String,
        count: Int,
        options: SearchOptions,
    ): SearchOutcome = withContext(Dispatchers.IO) {
        val body = withKeyFailover(apiKeys) { key ->
            val request = request(key, query, count, options)
            val text = try {
                ResearchHttp.read(client, request, retryTransient) { ResearchHttp.bodyText(it) }
            } catch (e: ResearchHttpFailure) {
                val mapped = keyStatus(e.status)
                if (mapped == e.status) throw e
                // A provider-specific rate-limit signal (Marginalia's shared-key 503) only
                // earned the generic 1s cooldown in ResearchHttp; give the mapped 429 the
                // real one, scoped to this key, so later searches fail fast instead of
                // re-hammering a drained shared budget.
                val wait = if (mapped == 429)
                    ResearchHttp.policy.cooldown(request.url, 429, identity = ResearchHttp.credentialIdentity(key))
                else e.retryAfterMs
                throw ResearchHttpFailure(mapped, wait, e.host)
            }
            bodyStatus(text)?.let { throw ResearchHttpFailure(it, 0, request.url.host) }
            text
        }
        pages(body).forEach { (url, text) ->
            if (ReadableWebPage.problem(text) == null) WebResultCache.putPage(url, text.take(400_000), label)
        }
        SearchOutcome(parse(body).filter { it.url.startsWith("http") }.take(count), via = label)
    }
}

private val searchJson = Json { ignoreUnknownKeys = true; isLenient = true }
private val JSON_TYPE = "application/json".toMediaType()

private fun JsonObject.toBody(): RequestBody = toString().toRequestBody(JSON_TYPE)

private fun parseObject(body: String): JsonObject? =
    runCatching { searchJson.parseToJsonElement(body) as? JsonObject }.getOrNull()

private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
private fun JsonObject.text(vararg names: String): String? =
    names.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { v -> v.isNotEmpty() } }

/** Builds a result from the common title, url and snippet field names a provider uses. */
private fun JsonObject.result(title: String, url: String, vararg snippet: String, date: String? = null): WebSearchResult? {
    val link = text(url) ?: return null
    val heading = text(title) ?: return null
    return WebSearchResult(heading, link, text(*snippet)?.let(::shortSnippet).orEmpty(), date?.let { text(it) }?.take(10))
}

/** Some APIs return page extracts where a snippet goes; keep the result list readable. */
private fun shortSnippet(text: String): String {
    val flat = text.replace(Regex("\\s+"), " ").trim()
    if (flat.length <= 420) return flat
    val cut = flat.lastIndexOf(' ', 400).takeIf { it > 200 } ?: 400
    return flat.take(cut) + "…"
}

private fun lowerOption(value: String?) = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

private fun googleRange(freshness: String?): String? = when (freshness) {
    "day" -> "qdr:d"; "week" -> "qdr:w"; "month" -> "qdr:m"; "year" -> "qdr:y"; else -> null
}

/** Serper (google.serper.dev): Google results, key in X-API-KEY. */
internal class SerperApiBackend(keys: List<String>) : KeyedSearchBackend(keys) {
    override val label = "Serper"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request =
        Request.Builder()
            .url("https://google.serper.dev/search")
            .header("X-API-KEY", key)
            .post(buildJsonObject {
                put("q", query)
                put("num", count.coerceIn(1, 100))
                lowerOption(options.country)?.let { put("gl", it) }
                lowerOption(options.language)?.let { put("hl", it) }
                googleRange(options.freshness)?.let { put("tbs", it) }
            }.toBody())
            .build()

    override fun parse(body: String) = SerperSearchParser.parse(body)

    // Serper answers an empty balance with HTTP 400 "Not enough credits". The request body is
    // always well formed here, so a 400 means this key is spent and the next one should run.
    override fun keyStatus(status: Int) = if (status == 400) 402 else status
}

internal object SerperSearchParser {
    fun parse(body: String): List<WebSearchResult> =
        parseObject(body)?.get("organic").arr()?.mapNotNull { it.obj()?.result("title", "link", "snippet", date = "date") }.orEmpty()
}

/** SerpApi (serpapi.com): Google results, key as the api_key query parameter. */
internal class SerpApiBackend(keys: List<String>) : KeyedSearchBackend(keys) {
    override val label = "SerpApi"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request {
        val useAiMode = SearchControls.useSerpApiAiMode(query, googleRange(options.freshness) != null)
        researchTiming(serpEngineDiagnostic(useAiMode, SearchControls.serpApiAutoMode, options.freshness))
        val url = "https://serpapi.com/search.json".toHttpUrl().newBuilder()
            .addQueryParameter("engine", serpEngineName(useAiMode))
            .addQueryParameter("q", query)
            .addQueryParameter("api_key", key)
        lowerOption(options.country)?.let { url.addQueryParameter("gl", it) }
        lowerOption(options.language)?.let { url.addQueryParameter("hl", it) }
        if (!useAiMode) googleRange(options.freshness)?.let { url.addQueryParameter("tbs", it) }
        return Request.Builder().url(url.build()).header("Accept", "application/json").build()
    }

    override fun parse(body: String) = SerpApiSearchParser.parse(body)
}

/** Engine actually sent to SerpApi; diagnostic carries no query and no key. */
internal fun serpEngineName(useAiMode: Boolean): String = if (useAiMode) "google_ai_mode" else "google"

internal fun serpEngineDiagnostic(useAiMode: Boolean, autoMode: Boolean, freshness: String?): String =
    "serpapi engine=${serpEngineName(useAiMode)} aiMode=$useAiMode auto=$autoMode freshness=${freshness ?: "none"}"

internal object SerpApiSearchParser {
    fun parse(body: String): List<WebSearchResult> {
        val root = parseObject(body) ?: return emptyList()
        val organic = root["organic_results"].arr()
            ?.mapNotNull { it.obj()?.result("title", "link", "snippet", date = "date") }
            .orEmpty()
        val aiOverview = parseAiOverview(root["ai_overview"].obj() ?: root.takeIf { it["text_blocks"] != null })
        return if (aiOverview != null) listOf(aiOverview) + organic else organic
    }

    private fun parseAiOverview(obj: JsonObject?): WebSearchResult? {
        if (obj == null) return null
        val parts = mutableListOf<String>()
        fun collectBlocks(blocks: JsonArray?) {
            blocks?.forEach { elem ->
                val block = elem.obj() ?: return@forEach
                (block["snippet"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { parts += it }
                block["list"].arr()?.forEach { item ->
                    val entry = item.obj() ?: return@forEach
                    val title = (entry["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val snippet = (entry["snippet"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val line = listOf(title, snippet).filter { it.isNotEmpty() }.joinToString(" ")
                    if (line.isNotEmpty()) parts += "- $line"
                }
            }
        }
        collectBlocks(obj["text_blocks"].arr())
        val text = parts.joinToString("\n").trim()
        if (text.isEmpty()) return null
        val firstRef = obj["references"].arr()?.firstOrNull()?.obj()
        val url = (firstRef?.get("link") as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: "https://www.google.com/search"
        return WebSearchResult(title = "Google AI Overview", url = url, snippet = text.take(1_500))
    }
}

/** Gemini API with Google Search grounding: returns a synthesized summary plus cited web chunks. */
internal class GeminiGroundingBackend(keys: List<String>) : KeyedSearchBackend(keys) {
    override val label = "Gemini Grounding"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-helium:generateContent".toHttpUrl().newBuilder()
            .addQueryParameter("key", key)
            .build()
        val body = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", query) })
                    })
                })
            })
            put("tools", buildJsonArray {
                add(buildJsonObject { put("google_search", buildJsonObject {}) })
            })
        }.toString().toRequestBody("application/json".toMediaType())
        return Request.Builder().url(url).post(body).header("Accept", "application/json").build()
    }

    override fun parse(body: String) = GeminiGroundingParser.parse(body)
}

internal object GeminiGroundingParser {
    fun parse(body: String): List<WebSearchResult> {
        val candidate = parseObject(body)?.get("candidates").arr()?.firstOrNull()?.obj() ?: return emptyList()
        val text = candidate["content"].obj()?.get("parts").arr()
            ?.mapNotNull { (it.obj()?.get("text") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            ?.joinToString("\n")
            .orEmpty()
        val sources = candidate["groundingMetadata"].obj()?.get("groundingChunks").arr()
            ?.mapNotNull { chunk ->
                val web = chunk.obj()?.get("web").obj() ?: return@mapNotNull null
                val uri = (web["uri"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?: return@mapNotNull null
                val title = (web["title"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: uri
                WebSearchResult(title = title, url = uri, snippet = "")
            }
            .orEmpty()
        val summary = text.takeIf { it.isNotEmpty() }?.let {
            val url = sources.firstOrNull()?.url ?: "https://www.google.com/search"
            WebSearchResult(title = "Gemini Search Summary", url = url, snippet = it.take(2_000))
        }
        return if (summary != null) listOf(summary) + sources else sources
    }
}

/** Linkup (api.linkup.so): search built for agents, bearer key. */
internal class LinkupApiBackend(keys: List<String>, private val today: () -> LocalDate = LocalDate::now) : KeyedSearchBackend(keys) {
    override val label = "Linkup"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request =
        Request.Builder()
            .url("https://api.linkup.so/v1/search")
            .header("Authorization", "Bearer $key")
            .post(buildJsonObject {
                put("q", query)
                // "deep" runs several search rounds and costs ten times more; "standard" is the step up.
                put("depth", if (options.deep) "standard" else "fast")
                put("outputType", "searchResults")
                put("maxResults", count.coerceIn(1, 50))
                sinceDate(options.freshness, today())?.let { put("fromDate", it.toString()) }
            }.toBody())
            .build()

    override fun parse(body: String) = LinkupSearchParser.parse(body)
}

internal object LinkupSearchParser {
    fun parse(body: String): List<WebSearchResult> =
        parseObject(body)?.get("results").arr()?.mapNotNull { element ->
            val o = element.obj() ?: return@mapNotNull null
            if (o.text("type")?.equals("image", ignoreCase = true) == true) return@mapNotNull null
            o.result("name", "url", "content", date = "publishedAt")
        }.orEmpty()
}

/**
 * Exa (api.exa.ai): searches by meaning rather than keywords, key in x-api-key.
 * Highlights become the snippet. When the caller will read pages, each result
 * also brings its page text, so those reads need no extra requests.
 */
internal class ExaApiBackend(keys: List<String>, private val today: () -> LocalDate = LocalDate::now) : KeyedSearchBackend(keys) {
    override val label = "Exa"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request =
        Request.Builder()
            .url("https://api.exa.ai/search")
            .header("x-api-key", key)
            .post(buildJsonObject {
                put("query", query)
                put("type", "auto")
                put("numResults", count.coerceIn(1, 100))
                put("contents", buildJsonObject {
                    put("highlights", buildJsonObject { put("numSentences", 3); put("highlightsPerUrl", 1) })
                    if (options.readPages || options.deep) put("text", buildJsonObject { put("maxCharacters", 60_000) })
                })
                sinceDate(options.freshness, today())?.let { put("startPublishedDate", "${it}T00:00:00.000Z") }
                options.country?.trim()?.uppercase()?.takeIf { it.length == 2 }?.let { put("userLocation", it) }
            }.toBody())
            .build()

    override fun parse(body: String) = ExaSearchParser.parse(body)
    override fun pages(body: String) = ExaSearchParser.pages(body)
}

internal object ExaSearchParser {
    private fun entries(body: String): List<JsonObject> =
        parseObject(body)?.get("results").arr()?.mapNotNull { it.obj() }.orEmpty()

    fun parse(body: String): List<WebSearchResult> = entries(body).mapNotNull { o ->
        val url = o.text("url") ?: return@mapNotNull null
        // Exa leaves the title empty for some pages; the address still says what the result is.
        val title = o.text("title") ?: url
        val highlight = o["highlights"].arr()?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            ?.joinToString(" ")?.takeIf { it.isNotEmpty() }
        val snippet = highlight ?: o.text("summary", "text")
        WebSearchResult(title, url, snippet?.let(::shortSnippet).orEmpty(), o.text("publishedDate")?.take(10))
    }

    fun pages(body: String): Map<String, String> = entries(body).mapNotNull { o ->
        val url = o.text("url") ?: return@mapNotNull null
        val content = o.text("text")?.takeIf { it.length > 400 } ?: return@mapNotNull null
        url to content
    }.toMap()
}

/**
 * Exa's hosted MCP server (mcp.exa.ai/mcp) without a key: search and fetch
 * run at a free rate limit, keyless over a direct IPv4 connection (Exa
 * docs, verified 2026-12-24). One initialize + one tools/call, each sent
 * exactly once — a 429 is terminal for this source, never resent; the
 * shared cooldown then fails later calls fast. Freshness/language/country
 * have no keyless equivalent here and are ignored, as with Marginalia.
 */
internal class ExaKeylessMcpBackend : SearchBackend {
    override val label = "Exa (keyless)"

    internal fun initializeRequest(): Request = rpcRequest(
        buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "initialize")
            put("params", buildJsonObject {
                put("protocolVersion", "2025-03-26")
                put("capabilities", buildJsonObject {})
                put("clientInfo", buildJsonObject { put("name", "AndroidHarness2"); put("version", "4.1") })
            })
        },
        sessionId = null,
    )

    internal fun searchRequest(query: String, count: Int, sessionId: String?): Request = rpcRequest(
        buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 2); put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", "web_search_exa")
                put("arguments", buildJsonObject {
                    put("query", query)
                    put("numResults", count.coerceIn(1, 20))
                })
            })
        },
        sessionId,
    )

    private fun rpcRequest(body: JsonObject, sessionId: String?): Request =
        Request.Builder()
            .url(ENDPOINT)
            .header("Accept", "application/json, text/event-stream")
            .apply { sessionId?.let { header("Mcp-Session-Id", it) } }
            .post(body.toBody())
            .build()

    override suspend fun fetch(
        client: OkHttpClient,
        query: String,
        count: Int,
        options: SearchOptions,
    ): SearchOutcome = withContext(Dispatchers.IO) {
        val (sessionId, initBody) = ResearchHttp.read(client, initializeRequest(), retryTransient = false, identity = IDENTITY) { resp ->
            resp.header("Mcp-Session-Id") to ResearchHttp.bodyText(resp)
        }
        if (ExaMcpSearchParser.isError(initBody)) {
            throw ToolFailure("Exa keyless search refused the MCP handshake.")
        }
        val body = ResearchHttp.read(client, searchRequest(query, count, sessionId), retryTransient = false, identity = IDENTITY) {
            ResearchHttp.bodyText(it)
        }
        // Exhaustion also arrives as HTTP 200 (isError text, or _meta rateLimited with no
        // results): without a cooldown every later search would spend two more requests
        // rediscovering it. Record the 429 under the keyless identity and move on.
        if (ExaMcpSearchParser.isRateLimited(body)) {
            val wait = ResearchHttp.policy.cooldown(ENDPOINT.toHttpUrl(), 429, identity = IDENTITY)
            throw ResearchHttpFailure(429, wait, "mcp.exa.ai")
        }
        val results = ExaMcpSearchParser.parse(body).filter { it.url.startsWith("http") }.take(count)
        if (results.isEmpty() && ExaMcpSearchParser.isError(body)) {
            throw ToolFailure("Exa keyless search returned an error instead of results.")
        }
        SearchOutcome(results, via = label)
    }

    companion object { const val ENDPOINT = "https://mcp.exa.ai/mcp"; const val IDENTITY = "exa-keyless" }
}

internal object ExaMcpSearchParser {
    /** The JSON-RPC envelope, whether it arrived as plain JSON or SSE `data:` lines. */
    private fun envelope(body: String): JsonObject? {
        parseObject(body)?.let { return it }
        return body.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("data:") }
            .mapNotNull { parseObject(it.removePrefix("data:").trim()) }
            .lastOrNull { it["result"] != null || it["error"] != null }
    }

    /** Free-tier exhaustion reported inside a 200: _meta flag, or isError rate-limit text. */
    fun isRateLimited(body: String): Boolean {
        val root = envelope(body) ?: return false
        val result = root["result"].obj()
        if ((result?.get("_meta").obj()?.get("ai.exa/rateLimited") as? JsonPrimitive)?.booleanOrNull == true) return true
        if ((result?.get("isError") as? JsonPrimitive)?.booleanOrNull != true) return false
        val text = result["content"].arr()?.mapNotNull { it.obj()?.text("text") }?.joinToString(" ").orEmpty()
        return Regex("(?i)rate.?limit|quota|too many requests|\\b429\\b").containsMatchIn(text)
    }

    fun isError(body: String): Boolean {
        val root = envelope(body) ?: return true
        if (root["error"] != null) return true
        return (root["result"].obj()?.get("isError") as? JsonPrimitive)?.booleanOrNull == true
    }

    /**
     * web_search_exa answers with one text block per result:
     * Title:/URL:/Published:/Author: lines, then Highlights: or Text:,
     * blocks separated by `---` (exa-mcp-server formatting).
     */
    fun parse(body: String): List<WebSearchResult> {
        val text = envelope(body)?.get("result").obj()?.get("content").arr()
            ?.mapNotNull { it.obj()?.text("text") }
            ?.joinToString("\n")
            ?: return emptyList()
        return text.split(Regex("(?m)^---\\s*$")).mapNotNull { block ->
            val lines = block.lines()
            fun field(name: String) = lines.firstOrNull { it.startsWith("$name:") }
                ?.removePrefix("$name:")?.trim()?.takeIf { it.isNotEmpty() && it != "N/A" }
            val url = field("URL") ?: return@mapNotNull null
            val title = field("Title") ?: url
            val snippetStart = lines.indexOfFirst { it.startsWith("Highlights:") || it.startsWith("Text:") }
            val snippet = if (snippetStart < 0) "" else lines.drop(snippetStart)
                .joinToString(" ") { it.removePrefix("Highlights:").removePrefix("Text:").trim() }
                .trim()
            WebSearchResult(title, url, shortSnippet(snippet), field("Published")?.take(10))
        }
    }
}

/** LangSearch (api.langsearch.com): free web search, bearer key. */
internal class LangSearchApiBackend(keys: List<String>) : KeyedSearchBackend(keys) {
    override val label = "LangSearch"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request =
        Request.Builder()
            .url("https://api.langsearch.com/v1/web-search")
            .header("Authorization", "Bearer $key")
            .post(buildJsonObject {
                put("query", query)
                put("count", count.coerceIn(1, 50))
                put("freshness", when (options.freshness) {
                    "day" -> "oneDay"; "week" -> "oneWeek"; "month" -> "oneMonth"; "year" -> "oneYear"; else -> "noLimit"
                })
            }.toBody())
            .build()

    override fun bodyStatus(body: String) = LangSearchParser.status(body)
    override fun parse(body: String) = LangSearchParser.parse(body)
}

internal object LangSearchParser {
    /** LangSearch can report a refused key inside a 200 response. */
    fun status(body: String): Int? {
        val code = (parseObject(body)?.get("code") as? JsonPrimitive)?.intOrNull ?: return null
        return code.takeIf { it in 400..599 }
    }

    fun parse(body: String): List<WebSearchResult> =
        parseObject(body)?.get("data").obj()?.get("webPages").obj()?.get("value").arr()
            ?.mapNotNull { it.obj()?.result("name", "url", "snippet", "summary", date = "datePublished") }.orEmpty()
}

/**
 * Jina Search (s.jina.ai), bearer key. When the caller will read pages, each
 * result comes back with its page text, so those reads need no extra requests.
 */
internal class JinaApiBackend(keys: List<String>) : KeyedSearchBackend(keys) {
    override val label = "Jina Search"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request =
        Request.Builder()
            .url("https://s.jina.ai/")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .apply { if (!options.readPages && !options.deep) header("X-Respond-With", "no-content") }
            .post(buildJsonObject {
                put("q", query)
                put("num", count.coerceIn(1, 20))
                lowerOption(options.country)?.let { put("gl", it) }
                lowerOption(options.language)?.let { put("hl", it) }
            }.toBody())
            .build()

    override fun bodyStatus(body: String) = JinaSearchParser.status(body)
    override fun parse(body: String) = JinaSearchParser.parse(body)
    override fun pages(body: String) = JinaSearchParser.pages(body)
}

internal object JinaSearchParser {
    private fun entries(body: String): List<JsonObject> =
        parseObject(body)?.get("data").arr()?.mapNotNull { it.obj() }.orEmpty()

    fun status(body: String): Int? {
        val code = (parseObject(body)?.get("code") as? JsonPrimitive)?.intOrNull ?: return null
        return code.takeIf { it in 400..599 }
    }

    fun parse(body: String): List<WebSearchResult> = entries(body).mapNotNull { it.result("title", "url", "description", "content", date = "date") }

    fun pages(body: String): Map<String, String> = entries(body).mapNotNull { o ->
        val url = o.text("url") ?: return@mapNotNull null
        val content = o.text("content")?.takeIf { it.length > 400 } ?: return@mapNotNull null
        url to content
    }.toMap()
}

/** Firecrawl (api.firecrawl.dev v2), bearer key. Page scraping is left off to save credits. */
internal class FirecrawlApiBackend(keys: List<String>) : KeyedSearchBackend(keys) {
    override val label = "Firecrawl"

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request =
        Request.Builder()
            .url("https://api.firecrawl.dev/v2/search")
            .header("Authorization", "Bearer $key")
            .post(buildJsonObject {
                put("query", query.take(500))
                put("limit", count.coerceIn(1, 100))
                put("sources", buildJsonArray { add(JsonPrimitive("web")) })
                googleRange(options.freshness)?.let { put("tbs", it) }
                options.country?.trim()?.uppercase()?.takeIf { it.length == 2 }?.let { put("country", it) }
            }.toBody())
            .build()

    override fun parse(body: String) = FirecrawlSearchParser.parse(body)
}

internal object FirecrawlSearchParser {
    fun parse(body: String): List<WebSearchResult> {
        val data = parseObject(body)?.get("data")
        // v2 nests web results under data.web; v1 returned a bare array.
        val list = data.obj()?.get("web").arr() ?: data.arr() ?: return emptyList()
        return list.mapNotNull { it.obj()?.result("title", "url", "description", "snippet") }
    }
}

/**
 * Marginalia (api2.marginalia-search.com): an independent index that favours
 * small, non-commercial sites. Works with the shared "public" key, which is
 * often rate limited; a free personal key avoids that.
 */
internal class MarginaliaApiBackend(private val savedKeys: List<String>) :
    KeyedSearchBackend(savedKeys.ifEmpty { listOf(SHARED_KEY) }) {
    override val label = "Marginalia"

    // The shared "public" key is rate limited for everyone; never resend on
    // its 429. A personal key keeps the normal transient retry.
    override val retryTransient: Boolean get() = savedKeys.any { it.isNotBlank() }

    override fun request(key: String, query: String, count: Int, options: SearchOptions): Request {
        val url = "https://api2.marginalia-search.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("count", count.coerceIn(1, 100).toString())
            .build()
        return Request.Builder().url(url).header("API-Key", key).header("Accept", "application/json").build()
    }

    override fun parse(body: String) = MarginaliaSearchParser.parse(body)

    // The shared "public" key reports its drained global budget as 503 (Marginalia API
    // docs), not 429. Map it so the caller treats it as a rate limit with a real
    // cooldown; a personal key's 503 stays a plain server error.
    override fun keyStatus(status: Int) =
        if (status == 503 && savedKeys.none { it.isNotBlank() }) 429 else status

    companion object { const val SHARED_KEY = "public" }
}

internal object MarginaliaSearchParser {
    fun parse(body: String): List<WebSearchResult> =
        parseObject(body)?.get("results").arr()?.mapNotNull { it.obj()?.result("title", "url", "description") }.orEmpty()
}

/** The first day a freshness window covers, for APIs that take a start date. */
internal fun sinceDate(freshness: String?, today: LocalDate): LocalDate? = when (freshness) {
    "day" -> today.minusDays(1)
    "week" -> today.minusWeeks(1)
    "month" -> today.minusMonths(1)
    "year" -> today.minusYears(1)
    else -> null
}
