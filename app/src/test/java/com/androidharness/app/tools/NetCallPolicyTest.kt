package com.androidharness.app.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetCallPolicyTest {
    private fun http(
        method: String? = null,
        url: String = "https://example.com/page",
        body: String? = null,
        headers: Map<String, String>? = null,
        githubAuth: Boolean? = null,
    ): JsonObject = buildJsonObject {
        method?.let { put("method", it) }
        put("url", url)
        body?.let { put("body", it) }
        headers?.let { h -> putJsonObject("headers") { h.forEach { (k, v) -> put(k, v) } } }
        githubAuth?.let { put("github_auth", it) }
    }

    @Test fun `plain public GET and HEAD are read-only`() {
        assertTrue(NetCallPolicy.httpRequestIsReadOnly(http()))
        assertTrue(NetCallPolicy.httpRequestIsReadOnly(http(method = "HEAD")))
        assertTrue(NetCallPolicy.httpRequestIsReadOnly(http(url = "https://example.com/search?q=kotlin&page=2")))
    }

    @Test fun `mutating methods are never read-only`() {
        for (method in listOf("POST", "PUT", "PATCH", "DELETE", "OPTIONS", "post")) {
            assertFalse(method, NetCallPolicy.httpRequestIsReadOnly(http(method = method)))
        }
    }

    @Test fun `body or custom headers require approval`() {
        assertFalse(NetCallPolicy.httpRequestIsReadOnly(http(body = "secret")))
        assertFalse(NetCallPolicy.httpRequestIsReadOnly(http(headers = mapOf("Authorization" to "Bearer x"))))
        assertFalse(NetCallPolicy.httpRequestIsReadOnly(http(headers = mapOf("X-Custom" to "1"))))
    }

    @Test fun `authenticated GitHub requests require approval even for GET`() {
        assertFalse(NetCallPolicy.httpRequestIsReadOnly(http(url = "https://api.github.com/repos/a/b")))
        assertFalse(NetCallPolicy.httpRequestIsReadOnly(http(url = "https://uploads.github.com/x")))
        assertFalse(NetCallPolicy.httpRequestIsReadOnly(
            http(url = "https://github.com/a/b", githubAuth = true)))
        // Explicitly anonymous GitHub API read is a plain public GET again.
        assertTrue(NetCallPolicy.httpRequestIsReadOnly(
            http(url = "https://api.github.com/repos/a/b", githubAuth = false)))
    }

    @Test fun `private destinations and payload queries require approval`() {
        for (url in listOf(
            "http://127.0.0.1:20128/v1/models",
            "http://localhost:8080/admin",
            "http://192.168.1.1/router",
            "http://10.0.0.5/internal",
            "http://[::1]/",
            "http://nas.local/files",
            "http://intranet/page",
            "https://user:pass@example.com/",
            "https://example.com/?data=" + "a".repeat(300),
            "not a url",
        )) {
            assertFalse(url, NetCallPolicy.httpRequestIsReadOnly(http(url = url)))
            assertFalse(url, NetCallPolicy.urlReadIsReadOnly(http(url = url)))
        }
        assertTrue(NetCallPolicy.urlReadIsReadOnly(http(url = "https://example.com/article")))
    }

    @Test fun `grant key binds the exact request and is never savable`() {
        val a = NetCallPolicy.exactCallGrantKey("http_request",
            http(method = "POST", url = "https://api.github.com/repos/a/b/issues", body = "{}"))
        val same = NetCallPolicy.exactCallGrantKey("http_request",
            http(method = "POST", url = "https://api.github.com/repos/a/b/issues", body = "{}"))
        val differentBody = NetCallPolicy.exactCallGrantKey("http_request",
            http(method = "POST", url = "https://api.github.com/repos/a/b/issues", body = "{\"x\":1}"))
        val differentUrl = NetCallPolicy.exactCallGrantKey("http_request",
            http(method = "POST", url = "https://api.github.com/repos/a/b/pulls", body = "{}"))
        assertEquals(a, same)
        assertNotEquals(a, differentBody)
        assertNotEquals(a, differentUrl)
        assertTrue(a.contains("#once:"))
        // Every argument is bound: flipping github_auth attaches the
        // stored token, so it must not reuse an anonymous approval.
        val anon = NetCallPolicy.exactCallGrantKey("http_request",
            http(url = "https://github.com/a/b", githubAuth = false))
        val authed = NetCallPolicy.exactCallGrantKey("http_request",
            http(url = "https://github.com/a/b", githubAuth = true))
        assertNotEquals(anon, authed)
        val plain = NetCallPolicy.exactCallGrantKey("browser_read",
            buildJsonObject { put("url", "https://example.com") })
        val shot = NetCallPolicy.exactCallGrantKey("browser_read",
            buildJsonObject { put("url", "https://example.com"); put("screenshot", "full_page") })
        assertNotEquals(plain, shot)
    }

    @Test fun `local host classification`() {
        for (host in listOf("localhost", "a.localhost", "nas.local", "router.lan", "127.0.0.1",
            "192.168.0.1", "172.16.0.1", "169.254.169.254", "100.64.0.1", "intranet",
            // IPv6: loopback, unspecified, unique-local fc00::/7, link-local
            // fe80::/10 (incl. zoned), documentation, v4-mapped private.
            "::1", "[::1]", "::", "fc00::1", "fd12:3456::1", "fe80::1", "febf::1",
            "fe80::1%eth0", "2001:db8::1", "::ffff:127.0.0.1", "ff02::1")) {
            assertTrue(host, NetCallPolicy.isLocalOrPrivateHost(host))
        }
        for (host in listOf("example.com", "api.github.com", "8.8.8.8",
            // Public IPv6 global unicast has no dot; it is not a bare
            // intranet name and must not classify as local.
            "2606:4700:4700::1111", "[2606:4700:4700::1111]", "2001:4860:4860::8888")) {
            assertFalse(host, NetCallPolicy.isLocalOrPrivateHost(host))
        }
    }
}
