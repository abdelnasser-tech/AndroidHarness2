package com.androidharness.app.tools

import java.io.IOException
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal class TavilyPageUnavailable(message: String) : IOException(message)
internal data class ExtractedPage(val text: String, val images: List<PageImage>)

internal object TavilyPageReader {
    private const val EXTRACT_URL = "https://api.tavily.com/extract"
    private val json = Json { ignoreUnknownKeys = true }
    private val failures = object : LinkedHashMap<String, Pair<Long, String>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, String>>) = size > 64
    }

    /** Never send local device/private network addresses to an external extraction service. */
    fun publicUrl(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (url.queryParameterNames.any { it.lowercase() in setOf("token", "access_token", "api_key", "apikey", "password", "signature", "sig", "auth") || it.startsWith("X-Amz-", true) }) return false
        val host = url.host.lowercase()
        if (host in setOf("localhost", "appassets.androidplatform.net") || listOf(".localhost", ".local", ".internal", ".test", ".lan").any(host::endsWith)) return false
        if (':' in host) return false
        val octets = host.split('.').mapNotNull { it.toIntOrNull() }
        if (octets.size == 4) return octets[0] !in setOf(0, 10, 127, 169, 192) &&
            !(octets[0] == 172 && octets[1] in 16..31) && octets[0] < 224
        return host.contains('.')
    }

    /** Keyed extraction: the user's saved Tavily key, tried before the direct page. */
    suspend fun extract(client: OkHttpClient, config: SearchApiConfig, url: String,
        advanced: Boolean, images: Boolean): ExtractedPage =
        runExtract(url, advanced, images,
            cacheIdentity = config.credentialIdentity(), keyless = false) { payload ->
            withKeyFailover(config.keys) { apiKey ->
                ResearchHttp.read(client, request(payload, apiKey)) { ResearchHttp.bodyText(it) }
            }
        }

    /**
     * Tavily without a key (docs.tavily.com/documentation/keyless, verified
     * 2026-12-24): /extract answers free and rate-limited when the request
     * carries X-Tavily-Access-Mode: keyless and no Authorization, the same
     * mode [TavilyKeylessBackend] uses for /search. Basic depth only — the
     * shared budget is unpublished, and a saved key is the way to buy
     * advanced extraction. One attempt only, under the same cooldown
     * identity as keyless search: a 429 there (HTTP, or reported inside a
     * 200) fails later keyless calls fast and never blocks a saved key.
     */
    suspend fun extractKeyless(client: OkHttpClient, url: String, images: Boolean): ExtractedPage =
        runExtract(url, advanced = false, images,
            cacheIdentity = TavilyKeylessBackend.IDENTITY, keyless = true) { payload ->
            ResearchHttp.read(client, request(payload, apiKey = null),
                retryTransient = false, identity = TavilyKeylessBackend.IDENTITY) {
                ResearchHttp.bodyText(it)
            }
        }

    internal fun keylessRequest(url: String, images: Boolean): Request =
        request(payload(url, advanced = false, images), apiKey = null)

    private fun payload(url: String, advanced: Boolean, images: Boolean): String = buildJsonObject {
        put("urls", url)
        put("extract_depth", if (advanced) "advanced" else "basic")
        put("format", "text")
        put("include_images", images)
        put("timeout", 20)
    }.toString()

    private fun request(payload: String, apiKey: String?): Request =
        Request.Builder().url(EXTRACT_URL)
            .apply {
                if (apiKey != null) header("Authorization", "Bearer $apiKey")
                else header("X-Tavily-Access-Mode", "keyless")
            }
            .post(payload.toRequestBody("application/json".toMediaType())).build()

    private suspend fun runExtract(
        url: String,
        advanced: Boolean,
        images: Boolean,
        cacheIdentity: String,
        keyless: Boolean,
        send: suspend (String) -> String,
    ): ExtractedPage {
        // The failure cache is scoped to the credential identity, so a
        // keyless failure never suppresses keyed extraction (or the
        // reverse) for the same page.
        val cacheKey = cacheIdentity + ":" + canonicalResultUrl(url)
        synchronized(failures) { failures[cacheKey] }?.takeIf { System.currentTimeMillis() - it.first < 60000 }?.let {
            throw TavilyPageUnavailable(it.second + " (recent extraction failure cached; no new API request)")
        }
        val body = send(payload(url, advanced, images))
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw TavilyPageUnavailable("Tavily Extract returned an invalid response.")
        val rows = (obj["results"] as? JsonArray).orEmpty()
        val row = rows.firstOrNull { entry ->
            canonicalResultUrl(entry.jsonObject["url"]?.jsonPrimitive?.contentOrNull.orEmpty()) == canonicalResultUrl(url)
        }?.jsonObject ?: rows.singleOrNull()?.jsonObject
        val text = row?.get("raw_content")?.jsonPrimitive?.contentOrNull?.take(400000).orEmpty()
        val issue = ReadableWebPage.problem(text)
        if (issue != null) {
            val details = detailTexts(obj)
            // Keyless exhaustion can arrive inside an HTTP 200 (a
            // failed_results / detail rate-limit message), like Exa's
            // keyless MCP. Without a cooldown every later fetch would
            // spend another request rediscovering it; record the 429
            // under the keyless identity and surface it honestly. Only
            // the error fields are scanned, never page content, so an
            // article about rate limits cannot trip this.
            if (keyless && details.any { RATE_LIMITED.containsMatchIn(it) }) {
                val wait = ResearchHttp.policy.cooldown(
                    EXTRACT_URL.toHttpUrl(), 429, identity = TavilyKeylessBackend.IDENTITY)
                throw ResearchHttpFailure(429, wait, "api.tavily.com")
            }
            val detail = details.firstOrNull()?.take(200)?.let { " ($it)" }.orEmpty()
            val message = "Tavily Extract could not read this page. $issue$detail"
            synchronized(failures) { failures[cacheKey] = System.currentTimeMillis() to message }
            throw TavilyPageUnavailable(message)
        }
        val pageHost = url.toHttpUrlOrNull()?.host.orEmpty()
        val foundImages = (row?.get("images") as? JsonArray).orEmpty().mapNotNull { entry ->
            val raw = (entry as? JsonPrimitive)?.contentOrNull ?: (entry as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
            val imageUrl = raw?.toHttpUrlOrNull() ?: return@mapNotNull null
            PageImage(pageHost, imageUrl.toString(), url, pageHost)
        }.take(8)
        return ExtractedPage(text, foundImages)
    }

    /** Error text Tavily reports alongside an empty result, for honest surfacing. */
    private fun detailTexts(obj: JsonObject): List<String> {
        val out = ArrayList<String>()
        (obj["failed_results"] as? JsonArray).orEmpty().forEach { entry ->
            (entry as? JsonObject)?.get("error")?.jsonPrimitive?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
        }
        for (name in listOf("detail", "error", "message")) {
            when (val value = obj[name]) {
                is JsonPrimitive -> value.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
                is JsonObject -> listOf("error", "message", "detail").firstNotNullOfOrNull { key ->
                    value[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }?.let(out::add)
                else -> Unit
            }
        }
        return out
    }

    private val RATE_LIMITED =
        Regex("(?i)rate.?limit|quota|too many requests|usage limit|\\b429\\b")
}
