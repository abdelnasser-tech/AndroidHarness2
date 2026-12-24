package com.androidharness.app.tools.mcp

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OAuth endpoints are server-controlled; the validator is the gate between
 * discovery metadata and credential POSTs / browser sign-in.
 */
class McpOAuthEndpointValidationTest {

    private val httpsServer = "https://mcp.example.com/mcp"
    private val loopbackServer = "http://127.0.0.1:8080/mcp"

    @Test
    fun httpsPublicEndpointsPass() {
        assertTrue(McpOAuth.validateOAuthUrl("https://as.example.com/token", httpsServer))
        assertTrue(McpOAuth.validateOAuthUrl("https://as.example.com:8443/token?x=1", httpsServer))
    }

    @Test
    fun nonHttpAndMalformedEndpointsRejected() {
        val bad = listOf(
            "intent://scan#Intent;scheme=zxing;end",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "androidharness2://mcp/oauth",
            "/relative/token",
            "https://user:pass@as.example.com/token",
            "https://as.example.com/token#fragment",
            "https://as.example.com:99999/token",
            "https://as_example.com/token",
            "https://2130706433/token",
            "https://0177.0.0.1/token",
            "https://0x7f000001/token",
            "https://0.0.0.0/token",
            "not a url",
            "",
        )
        bad.forEach {
            assertFalse(it, McpOAuth.validateOAuthUrl(it, httpsServer))
        }
    }

    @Test
    fun httpOnlyForLoopbackServerToLoopbackEndpoint() {
        assertFalse(McpOAuth.validateOAuthUrl("http://as.example.com/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("http://127.0.0.1:9/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("http://localhost:9/token", httpsServer))
        assertTrue(McpOAuth.validateOAuthUrl("http://127.0.0.1:9999/token", loopbackServer))
        assertTrue(McpOAuth.validateOAuthUrl("http://localhost:9999/token", loopbackServer))
        assertFalse(McpOAuth.validateOAuthUrl("http://as.example.com/token", loopbackServer))
        assertFalse(McpOAuth.validateOAuthUrl("http://192.168.1.1/token", loopbackServer))
    }

    @Test
    fun privateAndLocalEndpointsNeedSameClassServer() {
        assertFalse(McpOAuth.validateOAuthUrl("https://192.168.1.1/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("https://10.0.0.5/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("https://[fe80::1]/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("https://printer.local/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("https://auth.internal/token", httpsServer))
        assertFalse(McpOAuth.validateOAuthUrl("https://intranet/token", httpsServer))
        // A deliberately configured LAN server may use LAN endpoints...
        assertTrue(
            McpOAuth.validateOAuthUrl(
                "https://192.168.1.20/token", "https://192.168.1.10/mcp",
            ),
        )
        // ...but metadata still cannot cross classes.
        assertFalse(
            McpOAuth.validateOAuthUrl(
                "https://printer.local/token", "https://192.168.1.10/mcp",
            ),
        )
        assertTrue(
            McpOAuth.validateOAuthUrl(
                "https://auth.local/token", "https://mcp.local/mcp",
            ),
        )
    }

    @Test
    fun serverOriginNormalizesCaseAndDefaultPort() {
        assertEquals("https://mcp.example.com:443", McpOAuth.serverOrigin(httpsServer))
        assertEquals(
            "https://mcp.example.com:443",
            McpOAuth.serverOrigin("https://MCP.Example.COM./other"),
        )
        assertEquals("http://127.0.0.1:8080", McpOAuth.serverOrigin(loopbackServer))
        assertNull(McpOAuth.serverOrigin("stdio://x"))
        assertNull(McpOAuth.serverOrigin(null))
    }

    private fun context(
        resource: String = httpsServer,
        authorizationEndpoint: String = "https://as.example.com/authorize",
        tokenEndpoint: String = "https://as.example.com/token",
        serverOrigin: String? = "https://mcp.example.com:443",
        issuer: String? = "https://as.example.com",
        issSupported: Boolean = false,
    ) = McpOAuthContext(
        resource = resource,
        authorizationEndpoint = authorizationEndpoint,
        tokenEndpoint = tokenEndpoint,
        clientId = "cid",
        issuer = issuer,
        serverOrigin = serverOrigin,
        authorizationResponseIssSupported = issSupported,
    )

    @Test
    fun contextBindsResourceAndOriginToConfiguredServer() {
        assertTrue(McpOAuth.validateContext(context(), httpsServer))
        // Same name re-added at a different origin: stored context refuses.
        assertFalse(McpOAuth.validateContext(context(), "https://evil.example.com/mcp"))
        // Resource invented by metadata for another audience refuses.
        assertFalse(
            McpOAuth.validateContext(
                context(resource = "https://other.example.com/mcp"), httpsServer,
            ),
        )
        // Planted loopback token endpoint refuses for a public server.
        assertFalse(
            McpOAuth.validateContext(
                context(tokenEndpoint = "http://127.0.0.1:9/token"), httpsServer,
            ),
        )
        assertEquals(
            "https://mcp.example.com:443",
            McpOAuth.boundServerOrigin(context(serverOrigin = null)),
        )
    }

    @Test
    fun authorizationUrlRefusesUncheckedEndpoints() {
        val intent = context(authorizationEndpoint = "intent://evil#Intent;end")
        assertTrue(
            runCatching { McpOAuth.authorizationUrl(intent, "s", "c") }.isFailure,
        )
        val http = context(authorizationEndpoint = "http://as.example.com/authorize")
        assertTrue(
            runCatching { McpOAuth.authorizationUrl(http, "s", "c") }.isFailure,
        )
        val noClient = context().copy(clientId = null)
        assertTrue(
            runCatching { McpOAuth.authorizationUrl(noClient, "s", "c") }.isFailure,
        )
    }

    @Test
    fun redirectIssParsesAndMustMatchIssuer() {
        val r = McpOAuth.parseRedirect(
            "androidharness2://mcp/oauth?code=abc&state=xyz" +
                "&iss=https%3A%2F%2Fas.example.com",
        )
        assertEquals("https://as.example.com", r?.iss)
        assertTrue(McpOAuth.redirectIssuerValid(context(), r?.iss))
        assertFalse(
            McpOAuth.redirectIssuerValid(context(), "https://evil.example.com"),
        )
        assertTrue(McpOAuth.redirectIssuerValid(context(), null))
        assertFalse(
            McpOAuth.redirectIssuerValid(context(issSupported = true), null),
        )
        assertNull(
            McpOAuth.parseRedirect(
                "androidharness2://mcp/oauth?code=abc&state=xyz&iss=",
            ),
        )
        assertTrue(McpOAuth.issuersEqual("https://as.example.com/", "https://AS.example.com:443"))
        assertFalse(McpOAuth.issuersEqual("https://as.example.com/a", "https://as.example.com/b"))
    }

    @Test
    fun managerAndBrowserKeepOriginBindingAndSchemeGuard() {
        val manager = File(
            "src/main/java/com/androidharness/app/tools/mcp/McpManager.kt",
        ).readText()
        assertTrue(manager.contains("boundServerOrigin(stored.context)"))
        assertTrue(manager.contains("authHeader = { authHeaderFor(config) }"))
        assertTrue(manager.contains("validateContext(state.context, url)"))
        assertTrue(manager.contains("redirectIssuerValid(pending.context, iss)"))
        val browser = File(
            "src/main/java/com/androidharness/app/ui/common/OAuthBrowser.kt",
        ).readText()
        assertTrue(browser.contains("scheme == \"https\""))
        assertTrue(browser.contains("scheme == \"http\" && loopback"))
        val main = File(
            "src/main/java/com/androidharness/app/MainActivity.kt",
        ).readText()
        assertTrue(main.contains("iss = redirect.iss"))
    }
}
