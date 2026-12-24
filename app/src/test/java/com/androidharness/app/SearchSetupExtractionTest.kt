package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the search-setup god-object slice: provider/key
 * resolution lives in SearchSetupResolver, AppContainer only
 * delegates, the tool-registry call sites are unchanged, and the
 * behavior-bearing literals and rotation/migration rules moved
 * verbatim — no provider, key-order, or migration change may ride
 * along with the extraction.
 */
class SearchSetupExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAndKeepsCallSites() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("internal val search = buildSearchSetupResolver()"))
        assertTrue(source("McpGithubWiring.kt").contains("return SearchSetupResolver(keys, settings)"))
        assertTrue(app.contains("get() = search.setup"))
        assertTrue(app.contains("get() = search.apiConfig"))
        assertTrue(app.contains("search.resolveSetup()"))
        assertTrue(app.contains("search.resolveApiConfig()"))
        assertTrue(source("InitCollectors.kt").contains("search.onSettings(it)"))
        // Tool-registry wiring is byte-identical to before the move
        // (it now lives in ToolRegistryWiring.kt).
        val registryWiring = source("ToolRegistryWiring.kt")
        for (wiring in listOf(
            "searchApi = { searchApiConfig },",
            "searchApiRefresh = ::resolveSearchApiConfig,",
            "searchSetup = { searchSetup },",
            "searchSetupRefresh = ::resolveSearchSetup,",
        )) {
            assertTrue(wiring, registryWiring.contains(wiring))
        }
        // The cluster itself is gone from the container.
        assertFalse(app.contains("disabledSearchProviders"))
        assertFalse(app.contains("searchKeyMigrated"))
        assertFalse(app.contains("migrateLegacySearchKey"))
        assertFalse(app.contains("RotatingKeyProvider.orderedKeys"))
    }

    @Test
    fun movedRulesAreVerbatim() {
        val moved = source("SearchSetupResolver.kt")
        for (literal in listOf(
            "AtomicReference(\"keyless\")",
            "it.config(\"tavily\") ?: it.apis.firstOrNull()",
            "com.androidharness.app.llm.RotatingKeyProvider.orderedKeys(\"search:\$provider\", pool)",
            "it.keys.isNotEmpty() || info.sharedKey != null",
            "com.androidharness.app.tools.SearchProviders.KEYLESS !in disabled",
            "buildSetup(disabledSearchProviders.get(), rotate = false)",
            "buildSetup(current.disabledSearchProviders, rotate = true)",
            "keys.migrateLegacySearchKey(current.webSearchProvider)",
            "searchKeyMigrated.compareAndSet(false, true)",
            "keys.migrateLegacySearchKey(value.webSearchProvider)",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
        // Tavily preference appears in both the sync and refresh paths.
        assertEquals(2, Regex("config\\(\"tavily\"\\)").findAll(moved).count())
    }
}
