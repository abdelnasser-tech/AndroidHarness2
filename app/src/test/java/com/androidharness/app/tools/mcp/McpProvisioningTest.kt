package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpProvisioningTest {

    private fun npx(vararg args: String, env: Map<String, String> = emptyMap()) =
        McpServerConfig(name = "private-journal", command = "npx", args = args.toList(), env = env)

    @Test fun `github spec opts this server process into git fetches`() {
        val config = npx("-y", "github:obra/private-journal-mcp")
        assertEquals("github:obra/private-journal-mcp", McpProvisioning.gitSpec(config))
        assertEquals(mapOf("npm_config_allow_git" to "root"), McpProvisioning.envFor(config))
    }

    @Test fun `other git spec forms are recognised`() {
        for (spec in listOf(
            "git+https://github.com/obra/private-journal-mcp.git",
            "git://github.com/obra/private-journal-mcp.git",
            "git@github.com:obra/private-journal-mcp.git",
            "gitlab:obra/private-journal-mcp",
            "https://github.com/obra/private-journal-mcp",
            "https://github.com/obra/private-journal-mcp.git#v2.0.2",
        )) {
            assertEquals(spec, spec, McpProvisioning.gitSpec(npx("-y", spec)))
            assertEquals(spec, "root", McpProvisioning.envFor(npx("-y", spec))["npm_config_allow_git"])
        }
    }

    @Test fun `registry specs and non-npm commands get no git opt-in`() {
        assertNull(McpProvisioning.gitSpec(npx("-y", "@upstash/context7-mcp@1.0.0")))
        assertTrue(McpProvisioning.envFor(npx("-y", "docs-mcp")).isEmpty())
        val node = McpServerConfig(name = "x", command = "node", args = listOf("github:obra/private-journal-mcp"))
        assertTrue(McpProvisioning.envFor(node).isEmpty())
        val remote = McpServerConfig(name = "context7", type = "http", url = "https://mcp.context7.com/mcp")
        assertTrue(McpProvisioning.envFor(remote).isEmpty())
    }

    @Test fun `an explicit npm setting in the server env always wins`() {
        for (key in listOf("npm_config_allow_git", "NPM_CONFIG_ALLOW_GIT", "npm_config_allow-git")) {
            val config = npx("-y", "github:obra/private-journal-mcp", env = mapOf(key to "none"))
            assertTrue(key, McpProvisioning.envFor(config).isEmpty())
        }
    }

    @Test fun `display name drops the workspace connection identity`() {
        assertEquals("private-journal", McpProvisioning.displayName("private-journal_ws_0123456789ab"))
        assertEquals("context7", McpProvisioning.displayName("context7"))
    }

    @Test fun `global plugin sources are the managed and global ones`() {
        assertTrue(McpProvisioning.isGlobalSource("Managed/Global/context7/plugin.json"))
        assertTrue(McpProvisioning.isGlobalSource("Global/rea/plugin.json"))
        assertFalse(McpProvisioning.isGlobalSource("Project/.harness/mcp.json"))
        assertFalse(McpProvisioning.isGlobalSource(""))
    }

    @Test fun `eallowgit reads as a plain reason with no log path or mangled id`() {
        val raw = "MCP server 'private-journal_ws_0123456789ab' disconnected: exit code 1: " +
            "npm error code EALLOWGIT | " +
            "npm error Fetching packages of type \"git\" have been disabled | " +
            "npm error Refusing to fetch \"github:obra/private-journal-mcp\" | " +
            "npm error A complete log of this run can be found in: " +
            "/data/user/0/com.androidharness.app/files/.npm/_logs/2026-12-21T00_00_00_000Z-debug-0.log"
        val human = McpProvisioning.humanError(raw)
        assertTrue(human, human.contains("github:obra/private-journal-mcp"))
        assertTrue(human, human.contains("refused to download this server from Git"))
        assertFalse(human, human.contains("_ws_"))
        assertFalse(human, human.contains("debug-0.log"))
        assertFalse(human, human.contains("/data/"))
        assertFalse(human, human.contains("EALLOWGIT"))
    }

    @Test fun `non-root eallowgit says a dependency needs git`() {
        val human = McpProvisioning.humanError(
            "npm error code EALLOWGIT | npm error Fetching non-root packages of type \"git\" " +
                "have been disabled | npm error Refusing to fetch \"github:some/dep\"",
        )
        assertTrue(human, human.contains("Git dependency of this server"))
        assertTrue(human, human.contains("github:some/dep"))
    }

    @Test fun `ordinary failures keep their meaning without the log dump`() {
        val raw = "MCP server 'rea_ws_abcdef012345' disconnected: exit code 1: " +
            "Error: Cannot find module 'rea' | " +
            "npm error A complete log of this run can be found in: /home/u/.npm/_logs/x-debug-0.log"
        val human = McpProvisioning.humanError(raw)
        assertTrue(human, human.contains("'rea'"))
        assertTrue(human, human.contains("Cannot find module"))
        assertFalse(human, human.contains("_ws_"))
        assertFalse(human, human.contains("debug-0.log"))
        assertEquals("The server could not start.", McpProvisioning.humanError("  "))
        assertEquals("The server could not start.", McpProvisioning.humanError(null))
    }

    @Test fun `git exit 128 keeps the fatal cause, not the bare code`() {
        val raw = "MCP server 'x' disconnected: exit code 128: " +
            "fatal: could not create work tree dir '/cache/_cacache/tmp/git-clone1': Permission denied | " +
            "npm error code 128 | npm error A complete log of this run can be found in: /x-debug-0.log"
        val human = McpProvisioning.humanError(raw)
        assertTrue(human, human.contains("could not write its download cache"))
        assertFalse(human, human.contains("debug-0.log"))
        val bare = McpProvisioning.humanError("disconnected: exit code 128")
        assertTrue(bare, bare.contains("gave no reason"))
        assertTrue(bare, bare.contains("Terminal and environment"))
    }
}
