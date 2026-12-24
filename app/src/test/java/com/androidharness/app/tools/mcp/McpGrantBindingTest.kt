package com.androidharness.app.tools.mcp

import com.androidharness.app.tools.ExactArgumentGrants
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r9-4 residual: MCP exact grants bound server+tool+arguments only, so
 * reconfiguring a same-named server to a different endpoint inherited
 * saved exact-call approvals. Grants now bind the connection's actual
 * config identity (plus SSH execution host).
 */
class McpGrantBindingTest {

    private val args = Json.parseToJsonElement("""{"to":"a@example.com"}""").jsonObject
    private val remote = McpServerConfig(
        name = "mail", type = "http", url = "https://mail.example.com/mcp",
        headers = mapOf("Authorization" to "Bearer secret-one"),
    )

    private fun adapter(config: McpServerConfig, executionBinding: String = "") =
        McpToolAdapter(
            config.name,
            McpToolInfo("send", "Send mail", Json.parseToJsonElement("""{"type":"object"}""").jsonObject),
            McpConnection(config.name, config),
            executionBinding,
        )

    @Test fun `same config same key, reconfigured endpoint different key`() {
        assertEquals(adapter(remote).grantKeyFor(args), adapter(remote.copy()).grantKeyFor(args))
        // Different URL host/path, transport, or credential: no inheritance.
        assertNotEquals(
            adapter(remote).grantKeyFor(args),
            adapter(remote.copy(url = "https://other.example.com/mcp")).grantKeyFor(args),
        )
        assertNotEquals(
            adapter(remote).grantKeyFor(args),
            adapter(remote.copy(url = "https://mail.example.com/other")).grantKeyFor(args),
        )
        assertNotEquals(
            adapter(remote).grantKeyFor(args),
            adapter(remote.copy(type = "sse")).grantKeyFor(args),
        )
        assertNotEquals(
            adapter(remote).grantKeyFor(args),
            adapter(remote.copy(headers = mapOf("Authorization" to "Bearer secret-two"))).grantKeyFor(args),
        )
        // Header-name case is not a different endpoint.
        assertEquals(
            adapter(remote).grantKeyFor(args),
            adapter(remote.copy(headers = mapOf("authorization" to "Bearer secret-one"))).grantKeyFor(args),
        )
    }

    @Test fun `stdio command args env and plugin root are bound`() {
        val stdio = McpServerConfig(
            name = "files", command = "npx", args = listOf("-y", "files-mcp@1.0.0"),
            env = mapOf("ROOT" to "/data/a"),
        )
        val key = adapter(stdio).grantKeyFor(args)
        assertEquals(key, adapter(stdio.copy()).grantKeyFor(args))
        assertNotEquals(key, adapter(stdio.copy(command = "uvx")).grantKeyFor(args))
        assertNotEquals(key, adapter(stdio.copy(args = listOf("-y", "files-mcp@2.0.0"))).grantKeyFor(args))
        assertNotEquals(key, adapter(stdio.copy(env = mapOf("ROOT" to "/data/b"))).grantKeyFor(args))
        assertNotEquals(key, adapter(stdio.copy(pluginRoot = "/plugins/files")).grantKeyFor(args))
        // Field boundaries are unambiguous: ["ab","c"] is not ["a","bc"].
        assertNotEquals(
            stdio.copy(args = listOf("ab", "c")).grantBinding(),
            stdio.copy(args = listOf("a", "bc")).grantBinding(),
        )
    }

    @Test fun `name and enabled do not change binding, ssh host does`() {
        assertEquals(remote.grantBinding(), remote.copy(name = "renamed", enabled = false).grantBinding())
        assertNotEquals(
            adapter(remote).grantKeyFor(args),
            adapter(remote, "ssh:host1:/home/user").grantKeyFor(args),
        )
        assertNotEquals(
            adapter(remote, "ssh:host1:/home/user").grantKeyFor(args),
            adapter(remote, "ssh:host2:/home/user").grantKeyFor(args),
        )
    }

    @Test fun `bound key shape validates and leaks nothing, legacy key never matches`() {
        val key = adapter(remote).grantKeyFor(args)
        assertTrue(ExactArgumentGrants.isExactKey("mcp__mail__send", key))
        assertFalse(key.contains("mail.example.com"))
        assertFalse(key.contains("secret-one"))
        // Pre-binding saved keys (name+args only) differ, so they are
        // re-asked once instead of silently covering the new endpoint.
        assertNotEquals(ExactArgumentGrants.grantKey("mcp__mail__send", args), key)
        // Non-MCP exact keys are byte-unchanged by the binding parameter.
        assertEquals(
            ExactArgumentGrants.grantKey("delete_file", args),
            ExactArgumentGrants.grantKey("delete_file", args, null),
        )
    }
}
