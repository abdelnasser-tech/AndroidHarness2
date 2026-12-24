package com.androidharness.app.tools.mcp

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The custom-scheme redirect is claimable by any app; only the exact shape parses. */
class McpOAuthRedirectTest {
    @Test
    fun exactRedirectParses() {
        val r = McpOAuth.parseRedirect("androidharness2://mcp/oauth?code=abc&state=xyz")
        assertEquals("abc", r?.code)
        assertEquals("xyz", r?.state)
        assertNull(r?.error)
    }

    @Test
    fun errorRedirectParses() {
        val r = McpOAuth.parseRedirect(
            "androidharness2://mcp/oauth?error=access_denied&state=xyz",
        )
        assertEquals("access_denied", r?.error)
        assertNull(r?.code)
    }

    @Test
    fun unexpectedShapesAreRejected() {
        val bad = listOf(
            "androidharness2://mcp/oauth?code=abc", // no state
            "androidharness2://mcp/oauth?state=xyz", // neither code nor error
            "androidharness2://mcp/oauth?code=abc&error=x&state=xyz", // both
            "androidharness2://mcp/oauth?code=a&code=b&state=xyz", // duplicate
            "androidharness2://mcp/oauth?code=abc&state=xyz&next=https://evil.example",
            "androidharness2://mcp/oauth/extra?code=abc&state=xyz",
            "androidharness2://evil/oauth?code=abc&state=xyz",
            "androidharness2://user@mcp/oauth?code=abc&state=xyz",
            "androidharness2://mcp:443/oauth?code=abc&state=xyz",
            "androidharness2://mcp/oauth?code=abc&state=xyz#fragment",
            "https://mcp/oauth?code=abc&state=xyz",
            "androidharness2://mcp/oauth?code=&state=xyz",
            "androidharness2://mcp/oauth",
            "not a uri",
        )
        bad.forEach { assertNull(it, McpOAuth.parseRedirect(it)) }
    }

    @Test
    fun competingHandlersExcludeOwnPackageAndDedupe() {
        assertEquals(
            listOf("com.evil.claimant", "org.other.app"),
            McpOAuth.competingRedirectHandlers(
                listOf(
                    "com.androidharness.app2", "org.other.app",
                    "com.evil.claimant", "com.evil.claimant", " ", "",
                ),
                ownPackage = "com.androidharness.app2",
            ),
        )
        assertEquals(
            emptyList<String>(),
            McpOAuth.competingRedirectHandlers(
                listOf("com.androidharness.app2"),
                ownPackage = "com.androidharness.app2",
            ),
        )
    }

    @Test
    fun hijackRefusalNamesClaimantsAndOnlyFiresWhenContested() {
        assertNull(McpOAuth.redirectHijackRefusal(emptyList()))
        val one = McpOAuth.redirectHijackRefusal(listOf("com.evil.claimant"))!!
        assertTrue(one.contains("com.evil.claimant"))
        assertTrue(one.contains(McpOAuth.REDIRECT_URI))
        assertTrue(one.contains("Authentication was not started"))
        val many = McpOAuth.redirectHijackRefusal(
            listOf("a.a", "b.b", "c.c", "d.d", "e.e"),
        )!!
        assertTrue(many.contains("a.a, b.b, c.c and 2 more"))
    }

    @Test
    fun manifestDeclaresRedirectSchemeVisibilityForHijackDetection() {
        // Android 11+ package visibility: without a <queries> intent for
        // our scheme/host, queryIntentActivities cannot see claimants and
        // the pre-flight check silently sees only ourselves.
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val queries = manifest.substringAfter("<queries>").substringBefore("</queries>")
        assertTrue(queries.contains("android.intent.action.VIEW"))
        assertTrue(queries.contains("android.intent.category.BROWSABLE"))
        assertTrue(queries.contains("android:scheme=\"androidharness2\""))
        assertTrue(queries.contains("android:host=\"mcp\""))
    }
}
