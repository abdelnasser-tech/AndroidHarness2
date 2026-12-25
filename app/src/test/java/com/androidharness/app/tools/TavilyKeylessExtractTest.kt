package com.androidharness.app.tools

import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Tavily keyless /extract as the web_fetch fallback when no Tavily key is
 * saved: after the direct page fails, before the browser render, under
 * the same cooldown identity as keyless search.
 */
class TavilyKeylessExtractTest {
    private val ctx = ToolContext(FileFs(File("/tmp")))
    private fun url() = "https://${UUID.randomUUID()}.com/page"
    private fun args(url: String) = buildJsonObject { put("url", url) }
    private fun response(request: Request, body: String, code: Int = 200, retryAfter: String? = null) =
        Response.Builder().request(request).code(code).message("fixture").protocol(Protocol.HTTP_1_1)
            .apply { retryAfter?.let { header("Retry-After", it) } }
            .body(body.toResponseBody("application/json".toMediaType())).build()
    private fun client(block: (Request) -> Response) =
        OkHttpClient.Builder().addInterceptor { block(it.request()) }.build()
    private fun extracted(source: String, text: String) =
        """{"results":[{"url":"$source","raw_content":"$text","images":[]}],"failed_results":[]}"""

    @Before fun clear() { WebResultCache.clear(); ResearchHttp.policy.clearForTest() }
    @After fun clearAfter() { WebResultCache.clear(); ResearchHttp.policy.clearForTest() }

    @Test fun keylessRequestCarriesAccessModeAndNoKey() {
        val source = url()
        val request = TavilyPageReader.keylessRequest(source, images = true)
        assertEquals("https://api.tavily.com/extract", request.url.toString())
        assertEquals("keyless", request.header("X-Tavily-Access-Mode"))
        assertNull(request.header("Authorization"))
        val body = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals(source, body["urls"]!!.jsonPrimitive.content)
        // Basic only: advanced depth must not draw on the shared budget.
        assertEquals("basic", body["extract_depth"]!!.jsonPrimitive.content)
        assertEquals("true", body["include_images"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("api_key"))
    }

    @Test fun blockedDirectPageIsReadThroughKeylessExtract() = runBlocking {
        val source = url()
        val order = mutableListOf<String>()
        var mode: String? = null
        val budget = SearchSourceBudget(20, 5, 1)
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") {
                order += "extract"; mode = request.header("X-Tavily-Access-Mode")
                assertNull(request.header("Authorization"))
                response(request, extracted(source, "The extracted article text the direct page refused to serve."))
            } else { order += "direct"; response(request, "Blocked", 403) }
        }, budget, dnsResolver = fakePublicDns)
        val result = reader.execute(args(source), ctx)
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("extracted article text"))
        assertTrue(result.output, result.output.contains("[via Tavily Extract (keyless)]"))
        assertEquals("Tavily Extract (keyless)", result.research?.backend)
        assertEquals(listOf("direct", "extract"), order)
        assertEquals("keyless", mode)
        assertEquals(1, budget.pagesRead)
        assertNotNull(WebResultCache.getPage(source))
    }

    @Test fun javascriptShellTriesKeylessExtractBeforeTheBrowser() = runBlocking {
        val source = url()
        var rendered = false
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com")
                response(request, extracted(source, "Extracted text from the JavaScript-only page."))
            else response(request, "<html><body>Please enable JavaScript to continue.</body></html>")
        }, renderedReader = { rendered = true; error("Browser must not run when extraction succeeds") },
            dnsResolver = fakePublicDns)
        val result = reader.execute(args(source), ctx)
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("Extracted text"))
        assertFalse(rendered)
    }

    @Test fun failedKeylessExtractStillFallsThroughToTheBrowser() = runBlocking {
        val source = url()
        val order = mutableListOf<String>()
        val budget = SearchSourceBudget(20, 5, 1)
        val text = "Browser-rendered detail after extraction also failed. " + "More detail. ".repeat(50)
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") {
                order += "extract"
                response(request, """{"results":[],"failed_results":[{"url":"$source","error":"could not fetch"}]}""")
            } else { order += "direct"; response(request, "<html><body>Please enable JavaScript to continue.</body></html>") }
        }, budget, renderedReader = { supplied ->
            object : Tool {
                override val name = "browser_read"
                override val description = "Fixture"
                override val parametersSchema = Schema.obj(emptyMap())
                override val isReadOnly = true
                override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
                    order += "browser"
                    WebResultCache.putPage(source, text, "browser_read")
                    WebResultCache.putPageImages(source, emptyList())
                    assertTrue(supplied!!.claimRead(source))
                    return ToolResult(true, "rendered", research = supplied.receipt(source, "browser_read"))
                }
            }
        }, dnsResolver = fakePublicDns)
        val result = reader.execute(args(source), ctx)
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("Browser-rendered detail"))
        assertEquals(listOf("direct", "extract", "browser"), order)
        assertEquals("browser_read", result.research?.backend)
    }

    @Test fun inBodyRateLimitCoolsDownKeylessIdentityOnly() = runBlocking {
        var extractCalls = 0
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") {
                extractCalls++
                response(request, """{"results":[],"failed_results":[{"url":"x","error":"Rate limit exceeded for keyless access"}]}""")
            } else response(request, "Blocked", 403)
        }, dnsResolver = fakePublicDns)
        val first = reader.execute(args(url()), ctx)
        assertFalse(first.output, first.ok)
        assertTrue(first.output, first.output.contains("HTTP 429"))
        assertTrue(first.output, first.output.contains("Tavily keyless extract also failed"))
        // The cooldown fails the next keyless attempt fast: no second
        // extraction request is spent rediscovering the limit.
        val second = reader.execute(args(url()), ctx)
        assertFalse(second.output, second.ok)
        assertEquals(1, extractCalls)
        assertTrue(second.output, second.output.contains("cooldown"))
        // A saved Tavily key keeps its own identity and is not blocked.
        val extractUrl = "https://api.tavily.com/extract".toHttpUrl()
        assertEquals("ran", ResearchHttp.policy.access(
            extractUrl, ResearchHttp.credentialIdentity("Bearer fixture-key")) { "ran" })
    }

    @Test fun httpRateLimitIsOneAttemptAndThenCoolsDown() = runBlocking {
        var extractCalls = 0
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") {
                extractCalls++; response(request, "Too many requests", 429, retryAfter = "60")
            } else response(request, "Blocked", 403)
        }, dnsResolver = fakePublicDns)
        val first = reader.execute(args(url()), ctx)
        assertFalse(first.output, first.ok)
        assertTrue(first.output, first.output.contains("HTTP 429"))
        val second = reader.execute(args(url()), ctx)
        assertFalse(second.output, second.ok)
        // Exactly one extraction request across both fetches: no resend on
        // 429, and the cooldown blocks the second fetch before transport.
        assertEquals(1, extractCalls)
    }

    @Test fun savedTavilyKeyIsPreferredAndKeylessNeverBypassesIt() = runBlocking {
        val key = "tvly-${UUID.randomUUID()}"
        val apiCalls = mutableListOf<String?>()
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") {
                apiCalls += request.header("Authorization")
                assertNull(request.header("X-Tavily-Access-Mode"))
                response(request, "Unauthorized", 401)
            } else response(request, "Blocked", 403)
        }, searchApi = { SearchApiConfig("tavily", key) }, dnsResolver = fakePublicDns)
        val result = reader.execute(args(url()), ctx)
        assertFalse(result.output, result.ok)
        // One keyed attempt, then the direct page; no anonymous retry.
        assertEquals(listOf("Bearer $key"), apiCalls)
        assertFalse(result.output.contains("keyless"))
    }

    @Test fun directSuccessAndGonePagesSpendNoKeylessBudget() = runBlocking {
        var extractCalls = 0
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") { extractCalls++; response(request, "{}") }
            else if (request.url.encodedPath == "/gone") response(request, "Gone", 404)
            else response(request, "<article>Directly readable article content.</article>")
        }, dnsResolver = fakePublicDns)
        assertTrue(reader.execute(args(url()), ctx).ok)
        val gone = reader.execute(args(url().replace("/page", "/gone")), ctx)
        // 404 recovery is a structured success now; it still spends
        // no keyless extraction budget.
        assertTrue(gone.output, gone.ok)
        assertEquals(0, extractCalls)
    }

    @Test fun disabledKeylessToggleAndSensitiveUrlsAreNeverSentToTavily() = runBlocking {
        var extractCalls = 0
        val transport = client { request ->
            if (request.url.host == "api.tavily.com") { extractCalls++; response(request, "{}") }
            else response(request, "Blocked", 403)
        }
        val disabled = WebFetchTool(transport, dnsResolver = fakePublicDns,
            keylessExtractEnabled = { false })
        assertFalse(disabled.execute(args(url()), ctx).ok)
        val enabled = WebFetchTool(transport, dnsResolver = fakePublicDns)
        assertFalse(enabled.execute(args(url() + "?token=fixture-secret"), ctx).ok)
        assertEquals(0, extractCalls)
    }

    @Test fun searchPageReadsDoNotSpendTheKeylessBudget() = runBlocking {
        val source = url()
        var extractCalls = 0
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") {
                extractCalls++; response(request, extracted(source, "Extracted text."))
            } else response(request, "Blocked", 403)
        }, dnsResolver = fakePublicDns)
        assertNull(reader.readText(source))
        assertEquals(0, extractCalls)
    }

    @Test fun extractedTextIsCappedLikeKeyedExtraction() = runBlocking {
        val source = url()
        val long = "word ".repeat(100_000)
        val body = buildJsonObject {
            put("results", buildJsonArray {
                add(buildJsonObject { put("url", source); put("raw_content", long) })
            })
            put("failed_results", buildJsonArray {})
        }.toString()
        val reader = WebFetchTool(client { request ->
            if (request.url.host == "api.tavily.com") response(request, body)
            else response(request, "Blocked", 403)
        }, dnsResolver = fakePublicDns)
        val result = reader.execute(args(source), ctx)
        assertTrue(result.output, result.ok)
        assertEquals(400_000, WebResultCache.getPage(source)?.length)
    }
}
