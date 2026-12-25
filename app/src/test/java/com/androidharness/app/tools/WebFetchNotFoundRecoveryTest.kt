package com.androidharness.app.tools

import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class WebFetchNotFoundRecoveryTest {
    private val ctx = ToolContext(FileFs(File("/tmp")))
    private fun host() = "${UUID.randomUUID()}.com"
    private fun response(request: Request, body: String, code: Int = 200, type: String = "text/html") =
        Response.Builder().request(request).code(code).message("fixture")
            .protocol(Protocol.HTTP_1_1).body(body.toResponseBody(type.toMediaType())).build()

    @Test fun variantsAndSitemapAndQueryAreBoundedAndCanonical() {
        val variants = NotFoundRecovery.variants("https://example.com/docs/guide/index.html?output=1")
        assertTrue(variants.contains("https://www.example.com/docs/guide/index.html?output=1"))
        assertTrue(variants.contains("http://example.com/docs/guide/index.html?output=1"))
        assertTrue(variants.contains("https://example.com/docs/guide/?output=1"))
        assertTrue(variants.size <= 8)
        assertFalse(variants.contains("https://example.com/docs/guide/index.html?output=1"))
        val xml = """<urlset><url><loc>https://example.com/docs/other</loc></url>
            <url><loc>https://example.com/guides/setup-guide</loc></url>
            <url><loc>https://other.com/docs/guide</loc></url></urlset>"""
        assertEquals(listOf("https://example.com/guides/setup-guide"),
            NotFoundRecovery.sitemapCandidates(xml, "https://example.com/docs/setup-guide"))
        assertEquals("site:example.com docs setup guide",
            NotFoundRecovery.searchQuery("https://example.com/docs/setup-guide"))
    }

    @Test fun canonicalVariantRecovers404(): Unit = runBlocking {
        val host = host()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == "www.$host") response(request,
                "<article>The canonical page explains the recovered topic in enough detail to count as a real read.</article>")
            else response(request, "gone", 404)
        }.build()
        val result = WebFetchTool(client, dnsResolver = fakePublicDns,
            notFoundSearch = { emptyList() })
            .execute(buildJsonObject { put("url", "https://$host/page") }, ctx)
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("web_fetch recovered"))
        assertTrue(result.output.contains("canonical page"))
        assertEquals(true, result.research?.pageRead)
    }

    @Test fun sitemapCandidateRecovers404(): Unit = runBlocking {
        val host = host()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            when {
                request.url.encodedPath == "/sitemap.xml" -> response(request,
                    "<urlset><url><loc>https://$host/guides/setup-guide</loc></url></urlset>",
                    type = "application/xml")
                request.url.encodedPath == "/guides/setup-guide" -> response(request,
                    "<article>The moved setup guide now lives here with the full instructions and detail.</article>")
                else -> response(request, "gone", 404)
            }
        }.build()
        val result = WebFetchTool(client, dnsResolver = fakePublicDns,
            notFoundSearch = { emptyList() })
            .execute(buildJsonObject { put("url", "https://$host/docs/setup-guide") }, ctx)
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("sitemap candidate"))
        assertTrue(result.output.contains("moved setup guide"))
    }

    @Test fun unrecoverable404IsStructuredSuccessNotFailure(): Unit = runBlocking {
        val host = host()
        var searched = ""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            response(chain.request(), "gone", 404)
        }.build()
        val result = WebFetchTool(client, dnsResolver = fakePublicDns,
            notFoundSearch = { query ->
                searched = query
                listOf(WebSearchResult("Moved page", "https://elsewhere.example.com/new", "snippet"))
            })
            .execute(buildJsonObject { put("url", "https://$host/docs/setup-guide") }, ctx)
        // Completed lookup: ok, structured, candidates listed, no page read claimed.
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("[web_fetch not_found]"))
        assertTrue(result.output.contains("status: 404"))
        assertTrue(result.output.contains("tried_variants:"))
        assertTrue(result.output.contains("https://elsewhere.example.com/new"))
        assertEquals(false, result.research?.pageRead)
        assertTrue(searched.contains("site:$host"))
    }
}
