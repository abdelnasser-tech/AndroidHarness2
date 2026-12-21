package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test fun `built plugin keeps local launcher`() {
        val cfg = config(plugin(dist = true))
        val result = McpLaunchRepair.repair(cfg)
        assertEquals(cfg, result.config)
        assertNull(result.note)
    }

    @Test fun `missing dependencies self heal even with dist`() {
        val result = McpLaunchRepair.repair(config(plugin(dist = true, deps = true)))
        assertEquals("npx", result.config.command)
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
