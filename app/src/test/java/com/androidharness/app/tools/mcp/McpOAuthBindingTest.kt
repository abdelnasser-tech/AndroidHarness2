package com.androidharness.app.tools.mcp

import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r12-9: OAuth tokens were bound to the server origin only, so a same-host
 * path/tenant swap, a transport change, or a header change inherited the
 * previous configuration's bearer and refresh tokens, and legacy records
 * were adopted by whatever same-origin config was current. Tokens now bind
 * the exact config digest; legacy/unbound records fail closed.
 */
class McpOAuthBindingTest {

    private val config = McpServerConfig(
        name = "mail", type = "http", url = "https://mail.example.com/mcp",
    )

    private fun state(
        forConfig: McpServerConfig = config,
        binding: String? = forConfig.grantBinding(),
        resource: String = "https://mail.example.com/mcp",
        tokenEndpoint: String = "https://as.example.com/token",
        serverOrigin: String? = "https://mail.example.com:443",
    ) = McpOAuthState(
        context = McpOAuthContext(
            resource = resource,
            authorizationEndpoint = "https://as.example.com/authorize",
            tokenEndpoint = tokenEndpoint,
            clientId = "cid",
            issuer = "https://as.example.com",
            serverOrigin = serverOrigin,
        ),
        accessToken = "access-fixture",
        refreshToken = "refresh-fixture",
        configBinding = binding,
    )

    @Test fun `exact config is usable, disable toggle does not unbind`() {
        assertTrue(McpOAuth.stateUsableFor(state(), config))
        assertTrue(McpOAuth.stateUsableFor(state(), config.copy(enabled = false)))
        // Header-name case is not a different endpoint (grant-binding rule).
        val withHeader = config.copy(headers = mapOf("X-Tenant" to "a"))
        assertTrue(
            McpOAuth.stateUsableFor(
                state(forConfig = withHeader),
                withHeader.copy(headers = mapOf("x-tenant" to "a")),
            ),
        )
    }

    @Test fun `same origin path swap and config changes are not usable`() {
        val bound = state()
        // The pre-fix hole: another path/tenant on the same origin.
        assertFalse(
            McpOAuth.stateUsableFor(
                bound, config.copy(url = "https://mail.example.com/other-tenant"),
            ),
        )
        assertFalse(
            McpOAuth.stateUsableFor(
                bound, config.copy(url = "https://other.example.com/mcp"),
            ),
        )
        assertFalse(
            McpOAuth.stateUsableFor(
                bound, config.copy(url = "https://mail.example.com:8443/mcp"),
            ),
        )
        assertFalse(McpOAuth.stateUsableFor(bound, config.copy(type = "sse")))
        assertFalse(
            McpOAuth.stateUsableFor(
                bound, config.copy(headers = mapOf("X-Tenant" to "b")),
            ),
        )
        assertFalse(
            McpOAuth.stateUsableFor(
                bound,
                McpServerConfig(name = "mail", command = "npx", args = listOf("x")),
            ),
        )
        assertFalse(McpOAuth.stateUsableFor(bound, config.copy(url = null)))
    }

    @Test fun `legacy unbound record fails closed`() {
        assertFalse(McpOAuth.stateUsableFor(state(binding = null), config))
        assertFalse(McpOAuth.stateUsableFor(state(binding = ""), config))
        assertFalse(McpOAuth.stateUsableFor(state(binding = "deadbeef"), config))
    }

    @Test fun `binding alone does not rescue a bad context`() {
        // Digest matches but the stored context points elsewhere / is planted.
        assertFalse(
            McpOAuth.stateUsableFor(
                state(serverOrigin = "https://evil.example.com:443"), config,
            ),
        )
        assertFalse(
            McpOAuth.stateUsableFor(
                state(resource = "https://evil.example.com/mcp"), config,
            ),
        )
        assertFalse(
            McpOAuth.stateUsableFor(
                state(tokenEndpoint = "http://127.0.0.1:9/token"), config,
            ),
        )
    }

    @Test fun `legacy json decodes unbound and bound state round trips`() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString<McpOAuthState>(
            """{"context":{"resource":"https://mail.example.com/mcp",""" +
                """"authorizationEndpoint":"https://as.example.com/authorize",""" +
                """"tokenEndpoint":"https://as.example.com/token",""" +
                """"serverOrigin":"https://mail.example.com:443"},""" +
                """"accessToken":"access-fixture"}""",
        )
        assertNull(legacy.configBinding)
        assertFalse(McpOAuth.stateUsableFor(legacy, config))

        val bound = state()
        val restored = json.decodeFromString<McpOAuthState>(
            json.encodeToString(McpOAuthState.serializer(), bound),
        )
        assertEquals(bound.configBinding, restored.configBinding)
        assertTrue(McpOAuth.stateUsableFor(restored, config))
        // The digest itself carries no endpoint or credential material.
        assertFalse(bound.configBinding!!.contains("mail.example.com"))
        assertFalse(bound.configBinding!!.contains("access-fixture"))
    }

    @Test fun `sse announced endpoint must stay on the configured origin`() {
        val base = "https://mail.example.com/sse"
        assertTrue(McpOAuth.sameOrigin(base, "https://mail.example.com/message"))
        assertTrue(McpOAuth.sameOrigin(base, "https://MAIL.example.com:443/message?x=1"))
        assertFalse(McpOAuth.sameOrigin(base, "https://evil.example.com/message"))
        assertFalse(McpOAuth.sameOrigin(base, "https://mail.example.com:8443/message"))
        assertFalse(McpOAuth.sameOrigin(base, "http://mail.example.com/message"))
        assertFalse(McpOAuth.sameOrigin(base, "https://user@mail.example.com/message"))
        assertFalse(McpOAuth.sameOrigin(base, "/message"))
        assertFalse(McpOAuth.sameOrigin("not a url", "https://mail.example.com/message"))
    }

    @Test fun `manager keystore transport and export keep the binding`() {
        val manager = File(
            "src/main/java/com/androidharness/app/tools/mcp/McpManager.kt",
        ).readText()
        // Purge on config swap, withhold/purge on use, abort mid-flow edits.
        assertTrue(manager.contains("stateUsableFor(stored, config)"))
        assertTrue(manager.contains("stateUsableFor(state, config)"))
        assertTrue(manager.contains("current.grantBinding() != pending.configBinding"))
        assertTrue(manager.contains("configBinding = pending.configBinding"))
        // Challenge is keyed by exact config, not origin.
        assertTrue(manager.contains("config.name + \"\\n\" + config.grantBinding()"))
        // Refresh result is dropped if the config was swapped mid-round-trip.
        assertTrue(manager.contains("globalNow.grantBinding() != config.grantBinding()"))
        // Stored token values are redacted from surfaced errors.
        assertTrue(manager.contains("state.accessToken, state.refreshToken"))

        val keys = File(
            "src/main/java/com/androidharness/app/data/KeyStoreManager.kt",
        ).readText()
        // Exact-name slot (sanitizer collisions cannot share a record) and
        // legacy slot retirement on write/remove.
        assertTrue(keys.contains("legacyMcpOAuthSlot(server)"))
        assertTrue(keys.contains(".remove(legacyMcpOAuthSlot(server))"))

        val transport = File(
            "src/main/java/com/androidharness/app/tools/mcp/McpTransport.kt",
        ).readText()
        assertTrue(transport.contains("McpOAuth.sameOrigin(url, resolved)"))

        // OAuth state is not part of settings backup/export or diagnostics.
        val backup = File(
            "src/main/java/com/androidharness/app/data/SettingsBackup.kt",
        ).readText()
        assertFalse(backup.contains("mcpOAuthState"))
        assertFalse(backup.contains("configBinding"))
        val doctor = File(
            "src/main/java/com/androidharness/app/tools/DoctorTool.kt",
        ).readText()
        assertFalse(doctor.contains("mcpOAuthState"))
        assertFalse(doctor.contains("configBinding"))
    }
}
