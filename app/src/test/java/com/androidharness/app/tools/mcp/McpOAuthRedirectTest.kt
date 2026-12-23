package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
