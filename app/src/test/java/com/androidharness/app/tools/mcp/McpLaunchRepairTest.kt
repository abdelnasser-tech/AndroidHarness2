package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpLaunchRepairTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun plugin(dist: Boolean, deps: Boolean = false): File {
        val root = tmp.newFolder()
        File(root, "plugin.json").writeText("""{"name":"rea","mcp":{"rea":{"command":"node","args":["{plugin:root}/scripts/plugin-mcp-launcher.mjs"]}}}""")
        File(root, "package.json").writeText(
            """{"name":"rea-agents","version":"7.1.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist"]${if (deps) ""","dependencies":{"left-pad":"1.0.0"}""" else ""}}""",
        )
        File(root, "mcp.json").writeText("""{"mcpServers":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        File(root, "scripts").mkdirs()
        File(root, "scripts/plugin-mcp-launcher.mjs").writeText("// launcher")
        if (dist) File(root, "dist").mkdirs()
        return root
    }

    private fun config(root: File) = McpServerConfig(
        "rea_c459", "node",
        listOf(File(root, "scripts/plugin-mcp-launcher.mjs").absolutePath, "7.1.0"),
        deviceLocal = true,
    )

    @Test fun `existing source plugin missing dist self heals to published package`() {
        val result = McpLaunchRepair.repair(config(plugin(dist = false)))
        assertEquals("npx", result.config.command)
        assertEquals(listOf("-y", "rea-agents@7.1.0", "mcp"), result.config.args)
        assertNotNull(result.note)
    }

    @Test fun `built plugin keeps local launcher and gains plugin root env`() {
        val root = plugin(dist = true)
        val cfg = config(root)
        val result = McpLaunchRepair.repair(cfg)
        assertEquals(cfg.command, result.config.command)
        assertEquals(cfg.args, result.config.args)
        assertEquals(root.absolutePath, result.config.env["CLAUDE_PLUGIN_ROOT"])
        assertEquals(root.absolutePath, result.config.env["PLUGIN_ROOT"])
        assertEquals(root.absolutePath, result.config.pluginRoot)
        assertNull(result.note)
    }

    @Test fun `stored guessed registry spec from github origin becomes github form`() {
        val root = tmp.newFolder()
        File(root, "plugin.json").writeText("""{"name":"private-journal-mcp","mcp":{"journal":{"command":"npx","args":["-y","private-journal-mcp@2.0.2"]}}}""")
        File(root, "package.json").writeText(
            """{"name":"private-journal-mcp","version":"2.0.2","bin":{"private-journal-mcp":"dist/index.js"}}""")
        val cfg = McpServerConfig("journal", "npx", listOf("-y", "private-journal-mcp@2.0.2"), deviceLocal = true)
        val result = McpLaunchRepair.repair(cfg, root, "github", "obra/private-journal-mcp")
        assertEquals(listOf("-y", "github:obra/private-journal-mcp"), result.config.args)
        assertNotNull(result.note)
        // An npm origin keeps the registry spec.
        val npm = McpLaunchRepair.repair(cfg, root, "npm", "private-journal-mcp")
        assertEquals(cfg.args, npm.config.args)
    }

    @Test fun `declared registry form is not rewritten`() {
        val root = plugin(dist = false)
        val cfg = McpServerConfig("rea", "npx", listOf("-y", "rea-agents@7.1.0", "mcp"), deviceLocal = true)
        val result = McpLaunchRepair.repair(cfg, root, "github", "owner/rea")
        assertEquals(cfg.args, result.config.args)
    }

    @Test fun `stale own package pin refreshes to the installed bundle version`() {
        // rea updated to 7.2.0 while its declared spec still pins 7.1.0:
        // the old release must not keep running silently.
        val root = tmp.newFolder()
        File(root, "plugin.json").writeText("""{"name":"rea","mcp":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        File(root, "package.json").writeText(
            """{"name":"rea-agents","version":"7.2.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist"]}""")
        File(root, "mcp.json").writeText("""{"mcpServers":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        val cfg = McpServerConfig("rea", "npx", listOf("-y", "rea-agents@7.1.0", "mcp"), deviceLocal = true)
        val result = McpLaunchRepair.repair(cfg, root, "github", "morluto/rea")
        assertEquals(listOf("-y", "rea-agents@7.2.0", "mcp"), result.config.args)
        assertTrue(result.note!!, result.note.contains("rea-agents@7.1.0"))
        assertTrue(result.note, result.note.contains("rea-agents@7.2.0"))
    }

    @Test fun `pin refresh leaves current ahead tag and foreign specs alone`() {
        fun refresh(args: List<String>) =
            McpLaunchRepair.refreshPinnedSpec(args, "rea-agents", "7.2.0")
        assertEquals(listOf("-y", "rea-agents@7.2.0", "mcp") to null,
            refresh(listOf("-y", "rea-agents@7.2.0", "mcp")))
        assertEquals(listOf("-y", "rea-agents@7.3.0", "mcp") to null,
            refresh(listOf("-y", "rea-agents@7.3.0", "mcp")))
        assertEquals(listOf("-y", "rea-agents@latest", "mcp") to null,
            refresh(listOf("-y", "rea-agents@latest", "mcp")))
        assertEquals(listOf("-y", "rea-agents", "mcp") to null,
            refresh(listOf("-y", "rea-agents", "mcp")))
        assertEquals(listOf("-y", "other-pkg@1.0.0") to null,
            refresh(listOf("-y", "other-pkg@1.0.0")))
        // A prerelease pin of the bundle's own release is stale too.
        assertEquals("rea-agents@7.2.0",
            refresh(listOf("rea-agents@7.2.0-beta.1")).first.single())
        // Scoped own packages refresh by their full name.
        assertEquals("@scope/pkg@2.0.0",
            McpLaunchRepair.refreshPinnedSpec(listOf("@scope/pkg@1.0.0"), "@scope/pkg", "2.0.0").first.single())
    }

    @Test fun `node launcher fallback refreshes a stale declared pin`() {
        val root = tmp.newFolder()
        File(root, "plugin.json").writeText("""{"name":"rea","mcp":{"rea":{"command":"node","args":["{plugin:root}/scripts/launcher.mjs"]}}}""")
        File(root, "package.json").writeText(
            """{"name":"rea-agents","version":"7.2.0","bin":{"rea":"scripts/rea.mjs"},"files":["dist"]}""")
        File(root, "mcp.json").writeText("""{"mcpServers":{"rea":{"command":"npx","args":["-y","rea-agents@7.1.0","mcp"]}}}""")
        File(root, "scripts").mkdirs()
        File(root, "scripts/launcher.mjs").writeText("// launcher")
        val cfg = McpServerConfig("rea", "node",
            listOf(File(root, "scripts/launcher.mjs").absolutePath), deviceLocal = true)
        val result = McpLaunchRepair.repair(cfg, root, "github", "morluto/rea")
        assertEquals("npx", result.config.command)
        assertEquals(listOf("-y", "rea-agents@7.2.0", "mcp"), result.config.args)
    }

    @Test fun `native dependencies are unsupported before spawning`() {
        val root = tmp.newFolder()
        File(root, "plugin.json").writeText("""{"name":"episodic-memory","mcp":{}}""")
        File(root, "package.json").writeText(
            """{"name":"episodic-memory","version":"1.0.0","dependencies":{"onnxruntime-node":"1.0.0","sqlite-vec":"0.1.0"}}""")
        File(root, "scripts").mkdirs()
        File(root, "scripts/launcher.mjs").writeText("// launcher")
        val cfg = McpServerConfig("episodic", "node",
            listOf(File(root, "scripts/launcher.mjs").absolutePath), deviceLocal = true)
        val reason = McpLaunchRepair.unsupportedReason(cfg)
        assertNotNull(reason)
        assertTrue(reason!!.contains("onnxruntime-node"))
        assertTrue(reason.contains("no Android build"))
    }

    @Test fun `missing dependencies alone keep local wrapper and get install timeout`() {
        // GitHub-only plugins such as episodic-memory have no published
        // package to rewrite to. Their wrapper installs on first launch.
        val cfg = config(plugin(dist = true, deps = true))
        assertEquals(cfg.args, McpLaunchRepair.repair(cfg).config.args)
        assertEquals(180_000L, McpReconnectPolicy.handshakeTimeoutMs(cfg))
    }

    @Test fun `npx github without yes gets yes`() {
        val cfg = McpServerConfig("journal", "npx", listOf("github:obra/private-journal-mcp"))
        assertEquals(listOf("-y", "github:obra/private-journal-mcp"), McpLaunchRepair.repair(cfg).config.args)
    }

    @Test fun `non node and remote configs untouched`() {
        val npx = McpServerConfig("x", "npx", listOf("-y", "pkg"))
        assertEquals(npx, McpLaunchRepair.repair(npx).config)
        val remote = McpServerConfig("y", type = "http", url = "https://example.com/mcp")
        assertEquals(remote, McpLaunchRepair.repair(remote).config)
    }

    @Test fun `handshake budget gives package runners time to download`() {
        assertEquals(180_000L, McpReconnectPolicy.handshakeTimeoutMs(McpServerConfig("a", "npx", listOf("-y", "pkg"))))
        assertEquals(180_000L, McpReconnectPolicy.handshakeTimeoutMs(McpServerConfig("a", "/usr/bin/npx", listOf("-y", "pkg"))))
        assertEquals(30_000L, McpReconnectPolicy.handshakeTimeoutMs(McpServerConfig("a", "node", listOf("server.js"))))
        assertEquals(10_000L, McpReconnectPolicy.handshakeTimeoutMs(McpServerConfig("a", type = "http", url = "https://example.com")))
    }
}
