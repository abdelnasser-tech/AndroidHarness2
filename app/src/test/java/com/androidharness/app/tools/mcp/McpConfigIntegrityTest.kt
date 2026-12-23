package com.androidharness.app.tools.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class McpConfigIntegrityTest {

    @Test
    fun missingSidecarOnExistingConfigIsTampered() {
        // Sidecar-deletion bypass: edit mcp-servers.json, delete the .hmac,
        // and the old code trusted and re-signed the modified file.
        assertEquals(
            McpConfigIntegrity.Decision.TAMPERED,
            McpConfigIntegrity.decide(stored = null, expected = "abc123"),
        )
    }

    @Test
    fun matchingSidecarVerifiesAndMismatchIsTampered() {
        assertEquals(
            McpConfigIntegrity.Decision.VERIFIED,
            McpConfigIntegrity.decide(stored = "abc123", expected = "abc123"),
        )
        assertEquals(
            McpConfigIntegrity.Decision.TAMPERED,
            McpConfigIntegrity.decide(stored = "abc124", expected = "abc123"),
        )
        assertEquals(
            McpConfigIntegrity.Decision.TAMPERED,
            McpConfigIntegrity.decide(stored = "abc123 ", expected = "abc123"),
        )
    }

    @Test
    fun keystoreUnavailableIsDegradedNotSilent() {
        assertEquals(
            McpConfigIntegrity.Decision.DEGRADED,
            McpConfigIntegrity.decide(stored = "abc123", expected = null),
        )
        assertEquals(
            McpConfigIntegrity.Decision.DEGRADED,
            McpConfigIntegrity.decide(stored = null, expected = null),
        )
    }

    @Test
    fun craftedScopesCannotInjectRegistrationFields() {
        val crafted = """read","client_secret":"pwned","redirect_uris":["https://evil.example"""
        val body = McpOAuth.registrationBody(crafted)
        val parsed = Json.parseToJsonElement(body).jsonObject
        assertEquals(crafted, parsed["scope"]!!.jsonPrimitive.content)
        assertFalse(parsed.containsKey("client_secret"))
        assertEquals(
            listOf(McpOAuth.REDIRECT_URI),
            parsed["redirect_uris"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("none", parsed["token_endpoint_auth_method"]!!.jsonPrimitive.content)
    }

    @Test
    fun registrationBodyWithoutScopesOmitsScope() {
        val parsed = Json.parseToJsonElement(McpOAuth.registrationBody(null)).jsonObject
        assertFalse(parsed.containsKey("scope"))
        assertEquals("AndroidHarness", parsed["client_name"]!!.jsonPrimitive.content)
    }
}
