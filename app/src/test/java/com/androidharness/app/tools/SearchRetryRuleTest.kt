package com.androidharness.app.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/** Saved SEARCH RETRY RULE: fan-out, formulations, same-call retry, one-line disclosure. */
class SearchRetryRuleTest {
    @Before fun clearSearchCache() { WebResultCache.clear() }

    private val ctx = ToolContext(com.androidharness.app.workspace.FileFs(java.io.File("/tmp")))
    private val tag = "r11rule" + System.nanoTime()

    // --- formulations / relevance / trigger ---------------------------------

    @Test fun `one query derives natural, keyword and simplest formulations`() {
        val f = SearchRetryRule.formulations("What is the best way to train for hypertrophy in 2026?")
        assertEquals("What is the best way to train for hypertrophy in 2026?", f.tavily)
        assertEquals("best way train hypertrophy 2026", f.langsearch)
        assertEquals("best way train hypertrophy", f.marginalia)
    }

    @Test fun `explicit per-engine queries win and a quoted phrase is the simplest`() {
        val f = SearchRetryRule.formulations(
            "how does \"cache prefix\" stability work in agents",
            mapOf("langsearch" to "cache prefix agents", "tavily" to null, "marginalia" to "  "),
        )
        assertEquals("cache prefix agents", f.langsearch)
        assertEquals("cache prefix", f.marginalia)
        assertTrue(f.tavily.startsWith("how does"))
    }

    @Test fun `all-irrelevant needs zero overlap on every result`() {
        val offTopic = listOf(
            WebSearchResult("Cooking pasta", "https://food.example/pasta", "Boil salted water"),
            WebSearchResult("Garden tools", "https://garden.example", "Pruning shears"),
        )
        assertTrue(SearchRetryRule.allIrrelevant("hypertrophy training volume", offTopic))
        assertFalse(SearchRetryRule.allIrrelevant("hypertrophy training volume", offTopic +
            WebSearchResult("Training notes", "https://gym.example", "Weekly volume")))
        assertFalse(SearchRetryRule.allIrrelevant("hypertrophy training", emptyList()))
    }

    @Test fun `rule triggers on the ready trio or explicit ask, never over a named provider or Instant`() {
        val trio = setOf("tavily", "langsearch", "marginalia")
        assertTrue(SearchRetryRule.applies(false, "auto", "auto", trio, depthBlocks = false))
        assertFalse(SearchRetryRule.applies(false, "tavily", "auto", trio, depthBlocks = false))
        assertFalse(SearchRetryRule.applies(false, "auto", "bing", trio, depthBlocks = false))
        assertFalse(SearchRetryRule.applies(false, "auto", "auto", trio - "langsearch", depthBlocks = false))
        assertTrue(SearchRetryRule.applies(true, "auto", "auto", emptySet(), depthBlocks = false))
        assertFalse(SearchRetryRule.applies(true, "auto", "auto", trio, depthBlocks = true))
    }

    // --- runner with fake providers ------------------------------------------

    private fun dummyBackend(backendLabel: String): SearchBackend = object : SearchBackend {
        override val label = backendLabel
        override suspend fun fetch(client: OkHttpClient, query: String, count: Int, options: SearchOptions) =
            SearchOutcome(emptyList(), via = backendLabel)
    }

    private fun provider(id: String, label: String) = RuleProvider(id, label, dummyBackend(label))

    private fun relevant(prefix: String, n: Int) = (1..n).map {
        WebSearchResult("hypertrophy training " + prefix + it, "https://" + prefix + it + ".example", "hypertrophy volume")
    }

    private val labels = mapOf("tavily" to "Tavily", "langsearch" to "LangSearch", "marginalia" to "Marginalia")
    private val trioProviders = listOf(
        provider("tavily", "Tavily Search API"), provider("langsearch", "LangSearch"), provider("marginalia", "Marginalia"),
    )
    private val formulations = SearchRetryRule.Formulations(
        "What is hypertrophy training?", "hypertrophy training", "hypertrophy",
    )

    @Test fun `fan-out asks each provider its formulation and keeps ten each`() = runBlocking {
        val calls = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val outcome = runSearchRetryRule(
            formulations, labels, trioProviders.associateBy { it.id }, trioProviders, emptyList(),
        ) { p, q -> calls += p.id to q; relevant(p.id, 12) }
        assertEquals(
            setOf("tavily" to "What is hypertrophy training?", "langsearch" to "hypertrophy training", "marginalia" to "hypertrophy"),
            calls.toSet(),
        )
        assertEquals(listOf(10, 10, 10), outcome.slots.map { it.results.size })
        assertEquals("[search retry rule: Tavily 10 | LangSearch 10 | Marginalia 10]", outcome.disclosure())
        assertEquals(30, outcome.merged().size)
    }

    @Test fun `a failed provider is retried on a different provider in the same call`() = runBlocking {
        val exa = provider("exa", "Exa")
        val outcome = runSearchRetryRule(
            formulations, labels, trioProviders.associateBy { it.id }, trioProviders, listOf(exa),
        ) { p, q ->
            // LangSearch slot: its own provider fails, Tavily (different) also
            // fails for this formulation, Marginalia (remaining) answers.
            if (p.id == "langsearch" || (p.id == "tavily" && q == "hypertrophy training")) {
                throw RuntimeException("HTTP 429 rate limited")
            }
            relevant(p.id + q.length, 3)
        }
        val slot = outcome.slots[1]
        assertEquals("Marginalia", slot.servedBy)
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("LangSearch failed: HTTP 429"))
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("retried on Marginalia, 3 results"))
        assertFalse(outcome.disclosure().contains("\n"))
    }

    @Test fun `only-irrelevant results trigger a retry and final failure is disclosed`() = runBlocking {
        val outcome = runSearchRetryRule(
            formulations, labels, trioProviders.associateBy { it.id }, trioProviders, emptyList(),
        ) { p, q ->
            if (q == "hypertrophy") {
                // Marginalia slot and both retries answer a different question.
                listOf(WebSearchResult("Cooking pasta", "https://food.example", "Boil water"))
            } else relevant(p.id, 2)
        }
        assertTrue(outcome.anyFulfilled)
        assertFalse(outcome.slots[2].fulfilled)
        val disclosure = outcome.disclosure()
        assertTrue(disclosure, disclosure.contains("Marginalia returned only irrelevant results"))
        assertTrue(disclosure, disclosure.contains("no results for the Marginalia slot"))
        assertTrue(disclosure, disclosure.contains("Tavily 2"))
        assertFalse(disclosure.contains("\n"))
    }

    @Test fun `missing LangSearch is filled by a remaining provider, disclosed, not silently dropped`() = runBlocking {
        val exa = provider("exa", "Exa")
        val primary = mapOf("tavily" to trioProviders[0], "langsearch" to null, "marginalia" to trioProviders[2])
        val outcome = runSearchRetryRule(
            formulations, labels, primary, listOf(trioProviders[0], trioProviders[2]), listOf(exa),
        ) { p, _ -> relevant(p.id, 4) }
        assertEquals("Exa", outcome.slots[1].servedBy)
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("LangSearch is not configured"))
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("no keyless path"))
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("free LangSearch key, no card required"))
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("completes the trio"))
        assertFalse(outcome.disclosure().contains("\n"))
        assertTrue(outcome.disclosure(), outcome.disclosure().contains("retried on Exa, 4 results"))
    }

    @Test fun `keyless tavily slot is disclosed as keyless and langsearch substitution stays explicit`() = runBlocking {
        val exa = provider("exa", "Exa")
        val tavilyKeyless = provider("tavily", "Tavily (keyless)")
        val primary = mapOf("tavily" to tavilyKeyless, "langsearch" to null, "marginalia" to trioProviders[2])
        val outcome = runSearchRetryRule(
            formulations, labels, primary, listOf(tavilyKeyless, trioProviders[2]), listOf(exa),
        ) { p, _ -> relevant(p.id, 4) }
        assertEquals("Tavily (keyless)", outcome.slots[0].servedBy)
        assertFalse(outcome.slots[0].substituted)
        assertTrue(outcome.slots[1].substituted)
        val disclosure = outcome.disclosure()
        assertTrue(disclosure, disclosure.contains("Tavily (keyless) 4"))
        assertTrue(disclosure, disclosure.contains("LangSearch is not configured"))
        assertTrue(disclosure, disclosure.contains("no keyless path"))
        assertTrue(disclosure, disclosure.contains("retried on Exa, 4 results"))
        assertFalse(disclosure.contains("Tavily is not configured"))
    }

    // --- tool integration over stub HTTP --------------------------------------

    private fun client(handler: (Request) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val (code, body) = handler(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("stub")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

    private fun bodyOf(request: Request) = Buffer().also { request.body?.writeTo(it) }.readUtf8()

    private fun tool(http: OkHttpClient, setup: SearchSetup) =
        WebSearchTool(http, setup = { setup }, refreshSetup = { setup })

    private val trioSetup = SearchSetup(
        listOf(
            SearchApiConfig("tavily", "tvly-" + tag),
            SearchApiConfig("langsearch", "lang-" + tag),
            SearchApiConfig("marginalia", ""),
        ), keyless = false,
    )

    @Test fun `auto with the trio ready fans out ten each even when the model asks count six`() = runBlocking {
        val seen = Collections.synchronizedList(ArrayList<String>())
        val http = client { request ->
            when (request.url.host) {
                "api.tavily.com" -> {
                    val body = Json.parseToJsonElement(bodyOf(request)).jsonObject
                    seen += "tavily:" + body["max_results"]!!.jsonPrimitive.content + ":" + body["query"]!!.jsonPrimitive.content
                    200 to """{"results":[{"title":"Hypertrophy training guide","url":"https://t.example/a","content":"hypertrophy volume"}]}"""
                }
                "api.langsearch.com" -> {
                    val body = Json.parseToJsonElement(bodyOf(request)).jsonObject
                    seen += "langsearch:" + body["count"]!!.jsonPrimitive.content + ":" + body["query"]!!.jsonPrimitive.content
                    200 to """{"code":200,"data":{"webPages":{"value":[{"name":"Hypertrophy training","url":"https://l.example/a","snippet":"hypertrophy"}]}}}"""
                }
                "api2.marginalia-search.com" -> {
                    seen += "marginalia:" + request.url.queryParameter("count") + ":" + request.url.queryParameter("query")
                    200 to """{"results":[{"url":"https://m.example/a","title":"Hypertrophy","description":"hypertrophy training"}]}"""
                }
                else -> error("unexpected host " + request.url.host)
            }
        }
        val result = tool(http, trioSetup).execute(buildJsonObject {
            put("query", JsonPrimitive("What is hypertrophy training " + tag + "?"))
            put("count", JsonPrimitive(6)); put("retry_rule", true)
        }, ctx)
        assertTrue(result.output, result.ok)
        assertEquals(3, seen.size)
        assertTrue(seen.toString(), seen.any { it.startsWith("tavily:10:What is hypertrophy training") })
        assertTrue(seen.toString(), seen.any { it.startsWith("langsearch:10:hypertrophy training") })
        assertTrue(seen.toString(), seen.any { it.startsWith("marginalia:10:hypertrophy training") })
        assertTrue(result.output, result.output.startsWith("[search retry rule: Tavily 1 | LangSearch 1 | Marginalia 1]"))
        assertTrue(result.output, result.output.contains("[LangSearch · 1 results"))
        assertFalse(result.output.contains(tag + "-key"))
    }

    @Test fun `a named provider is not fanned out`() = runBlocking {
        val hosts = Collections.synchronizedList(ArrayList<String>())
        val http = client { request ->
            hosts += request.url.host
            200 to """{"results":[{"title":"Hypertrophy training","url":"https://t.example/only","content":"hypertrophy"}]}"""
        }
        val result = tool(http, trioSetup).execute(buildJsonObject {
            put("query", JsonPrimitive("hypertrophy training " + tag + " named"))
            put("provider", JsonPrimitive("tavily"))
        }, ctx)
        assertTrue(result.output, result.ok)
        assertEquals(listOf("api.tavily.com"), hosts.toList())
        assertFalse(result.output.contains("search retry rule"))
    }

    @Test fun `explicit retry_rule without a LangSearch key substitutes Exa and discloses it`() = runBlocking {
        val hosts = Collections.synchronizedList(ArrayList<String>())
        val setup = SearchSetup(
            listOf(
                SearchApiConfig("tavily", "tvly-" + tag),
                SearchApiConfig("exa", "exa-" + tag),
                SearchApiConfig("marginalia", ""),
            ), keyless = false,
        )
        val http = client { request ->
            hosts += request.url.host
            when (request.url.host) {
                "api.tavily.com" -> 200 to """{"results":[{"title":"Hypertrophy training","url":"https://t.example/b","content":"hypertrophy"}]}"""
                "api.exa.ai" -> 200 to """{"results":[{"title":"Hypertrophy training","url":"https://e.example/b","highlights":["hypertrophy"]}]}"""
                "api2.marginalia-search.com" -> 200 to """{"results":[{"url":"https://m.example/b","title":"Hypertrophy","description":"hypertrophy"}]}"""
                else -> error("unexpected host " + request.url.host)
            }
        }
        val result = tool(http, setup).execute(buildJsonObject {
            put("query", JsonPrimitive("What is hypertrophy training " + tag + " explicit?"))
            put("retry_rule", JsonPrimitive(true))
        }, ctx)
        assertTrue(result.output, result.ok)
        assertEquals(setOf("api.tavily.com", "api.exa.ai", "api2.marginalia-search.com"), hosts.toSet())
        assertTrue(result.output, result.output.contains("LangSearch is not configured"))
        assertTrue(result.output, result.output.contains("retried on Exa"))
        assertTrue(result.output, result.output.contains("[LangSearch slot served by Exa"))
    }

    @Test fun `configuration note announces the enforced rule when the trio is ready`() = runBlocking {
        val note = tool(client { 200 to "{}" }, trioSetup).configurationNote()
        assertTrue(note, note.contains("Search retry rule is enforced in code"))
        assertTrue(note, note.contains("10 results each"))
    }

    // No saved Tavily key, but LangSearch keyed + Marginalia shared + public
    // engines on: the Tavily slot is served keyless, so auto still fans out.
    private val keylessTavilySetup = SearchSetup(
        listOf(
            SearchApiConfig("langsearch", "lang-" + tag),
            SearchApiConfig("marginalia", ""),
        ), keyless = true,
    )

    @Test fun `auto with tavily keyless and langsearch keyed fans out and discloses keyless`() = runBlocking {
        val tavilyModes = Collections.synchronizedList(ArrayList<String>())
        val http = client { request ->
            when (request.url.host) {
                "api.tavily.com" -> {
                    tavilyModes += (request.header("X-Tavily-Access-Mode") ?: "none") +
                        "/" + (request.header("Authorization") ?: "no-auth")
                    200 to """{"results":[{"title":"Hypertrophy training guide","url":"https://t.example/keyless","content":"hypertrophy volume"}]}"""
                }
                "api.langsearch.com" ->
                    200 to """{"code":200,"data":{"webPages":{"value":[{"name":"Hypertrophy training","url":"https://l.example/keyless","snippet":"hypertrophy"}]}}}"""
                "api2.marginalia-search.com" ->
                    200 to """{"results":[{"url":"https://m.example/keyless","title":"Hypertrophy","description":"hypertrophy training"}]}"""
                else -> error("unexpected host " + request.url.host)
            }
        }
        val result = tool(http, keylessTavilySetup).execute(buildJsonObject {
            put("query", JsonPrimitive("What is hypertrophy training " + tag + " keyless?")); put("retry_rule", true)
        }, ctx)
        assertTrue(result.output, result.ok)
        assertEquals(listOf("keyless/no-auth"), tavilyModes.toList())
        assertTrue(result.output, result.output.startsWith(
            "[search retry rule: Tavily (keyless) 1 | LangSearch 1 | Marginalia 1]"))
        assertTrue(result.output, result.output.contains("[Tavily slot served by Tavily (keyless)"))
        assertFalse(result.output.contains("not configured"))
    }

    @Test fun `configuration note names the keyless tavily slot instead of claiming a key`() = runBlocking {
        val note = tool(client { 200 to "{}" }, keylessTavilySetup).configurationNote()
        assertTrue(note, note.contains("Search retry rule is enforced in code"))
        assertTrue(note, note.contains("Tavily slot runs on its free keyless fallback"))
    }

    @Test fun `tavily turned off does not announce a keyless trio`() = runBlocking {
        val setup = keylessTavilySetup.copy(disabled = setOf("tavily"))
        val note = tool(client { 200 to "{}" }, setup).configurationNote()
        assertFalse(note, note.contains("Search retry rule is enforced in code"))
        assertFalse(note, note.contains("keyless fallback"))
    }
}
