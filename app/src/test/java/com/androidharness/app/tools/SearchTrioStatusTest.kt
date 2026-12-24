package com.androidharness.app.tools

import com.androidharness.app.llm.ProviderKeyCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trio readiness shown in Settings, and on-device paste checks that spend no quota. */
class SearchTrioStatusTest {
    @Test fun `marginalia shared key completes trio only with tavily and langsearch keys`() {
        val status = SearchTrio.status(emptySet(), mapOf("tavily" to 1, "langsearch" to 2))
        assertTrue(status.complete)
        assertEquals(SearchTrio.SlotState.READY_WITH_KEY, status.slot("tavily")?.state)
        assertEquals(SearchTrio.SlotState.READY_WITH_KEY, status.slot("langsearch")?.state)
        assertEquals(SearchTrio.SlotState.READY_SHARED, status.slot("marginalia")?.state)
        assertTrue(status.missingIds.isEmpty())
    }

    @Test fun `langsearch without a key is the missing slot, marginalia needs none`() {
        val status = SearchTrio.status(emptySet(), mapOf("tavily" to 1))
        assertFalse(status.complete)
        assertEquals(listOf("langsearch"), status.missingIds)
        assertEquals(listOf("langsearch"), status.needsKeyIds)
        assertTrue(status.offIds.isEmpty())
    }

    @Test fun `turned off beats saved key and shared key`() {
        val status = SearchTrio.status(setOf("langsearch", "marginalia"), mapOf("tavily" to 1, "langsearch" to 1))
        assertEquals(SearchTrio.SlotState.OFF, status.slot("langsearch")?.state)
        assertEquals(SearchTrio.SlotState.OFF, status.slot("marginalia")?.state)
        assertEquals(listOf("langsearch", "marginalia"), status.offIds)
        assertEquals(listOf("langsearch", "marginalia"), status.missingIds)
    }

    @Test fun `zero enabled keys does not count as ready`() {
        val status = SearchTrio.status(emptySet(), mapOf("tavily" to 0, "langsearch" to 0, "marginalia" to 0))
        assertEquals(listOf("tavily", "langsearch"), status.needsKeyIds)
        assertEquals(SearchTrio.SlotState.READY_SHARED, status.slot("marginalia")?.state)
    }

    @Test fun `own marginalia key reports ready with key`() {
        val status = SearchTrio.status(emptySet(), mapOf("marginalia" to 1))
        assertEquals(SearchTrio.SlotState.READY_WITH_KEY, status.slot("marginalia")?.state)
    }

    @Test fun `paste mistakes are caught locally`() {
        assertEquals(SearchKeyPaste.Issue.BLANK, SearchKeyPaste.issue("  "))
        assertEquals(SearchKeyPaste.Issue.WRAPPED_IN_QUOTES, SearchKeyPaste.issue("\"sk-langsearch-123456\""))
        assertEquals(SearchKeyPaste.Issue.WRAPPED_IN_QUOTES, SearchKeyPaste.issue("'sk-langsearch-123456'"))
        assertEquals(SearchKeyPaste.Issue.CONTAINS_SPACE_OR_BREAK, SearchKeyPaste.issue("sk-lang search-123456"))
        assertEquals(SearchKeyPaste.Issue.CONTAINS_SPACE_OR_BREAK, SearchKeyPaste.issue("sk-lang\nsearch-123456"))
        assertEquals(SearchKeyPaste.Issue.LOOKS_LIKE_URL_OR_EMAIL, SearchKeyPaste.issue("https://langsearch.com/api-keys"))
        assertEquals(SearchKeyPaste.Issue.LOOKS_LIKE_URL_OR_EMAIL, SearchKeyPaste.issue("www.langsearch.com"))
        assertEquals(SearchKeyPaste.Issue.LOOKS_LIKE_URL_OR_EMAIL, SearchKeyPaste.issue("user@example.com"))
        assertEquals(SearchKeyPaste.Issue.TOO_SHORT, SearchKeyPaste.issue("sk-123"))
    }

    @Test fun `plausible keys pass the local check whatever their format`() {
        assertNull(SearchKeyPaste.issue("sk-langsearch-1234567890abcdef"))
        assertNull(SearchKeyPaste.issue("  tvly-1234567890  "))
        assertNull(SearchKeyPaste.issue("AbC_123-xyz.7890"))
        assertNull(SearchKeyPaste.issue("12345678"))
    }

    @Test fun `key check rejects a paste mistake without a request`() = runBlocking {
        // No HTTP client is injected: a network attempt would be the failure
        // mode, so a local rejection message proves none was made.
        val result = SearchKeyCheck.check("langsearch", "https://langsearch.com/api-keys")
        assertTrue(result is ProviderKeyCheck.Result.Failed)
        assertTrue((result as ProviderKeyCheck.Result.Failed).message.contains("web address"))
    }
}
