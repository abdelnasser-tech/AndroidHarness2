package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpFailurePolicyTest {
    @Test fun `npm registry 404 is terminal`() {
        val message = "exit code 1: npm error code E404 | npm error 404 Not Found - GET https://registry.npmjs.org/private-journal-mcp - Not found"
        val reason = McpFailurePolicy.terminalReason(message)
        assertNotNull(reason)
        assertTrue(reason!!.contains("does not exist in the registry"))
        assertTrue(McpFailurePolicy.isTerminal("npm error 404 'private-journal-mcp@2.0.2' is not in this registry"))
    }

    @Test fun `ebadplatform is terminal`() {
        assertNotNull(McpFailurePolicy.terminalReason("npm error code EBADPLATFORM Unsupported platform for onnxruntime-node"))
    }

    @Test fun `native dependency load failure is terminal and named`() {
        val reason = McpFailurePolicy.terminalReason(
            "Error: Cannot find module 'onnxruntime-node' | ERR_DLOPEN_FAILED")
        assertNotNull(reason)
        assertTrue(reason!!.contains("onnxruntime-node"))
        assertTrue(reason.contains("no Android build"))
        assertEquals(listOf("better-sqlite3", "sharp"),
            McpFailurePolicy.nativeDependencies(listOf("sharp", "lodash", "better-sqlite3")))
    }

    @Test fun `sharp install failure is terminal with plain reason`() {
        val messages = listOf(
            "sharp: Installation error: Expected @img/sharp-linuxmusl-arm64 to be installed",
            "Error: Could not load the \"sharp\" module using the linuxmusl-arm64 runtime",
            "sharp: Attempting to build from source via node-gyp but failed",
            "npm error path /data/node_modules/sharp | npm error command failed | npm error command sh -c node install/check.js",
            "npm error code ELIFECYCLE | node_modules/sharp install script failed",
        )
        for (message in messages) {
            val reason = McpFailurePolicy.terminalReason(message)
            assertNotNull(message, reason)
            assertTrue(reason!!.contains("sharp"))
            assertTrue(reason.contains("no Android build"))
        }
        // Sharp mentioned in passing with a transient failure stays transient.
        assertNull(McpFailurePolicy.terminalReason("Connection timed out while fetching sharp metadata"))
    }

    @Test fun `sharp platform packages count as sharp hard dependency`() {
        assertEquals(listOf("sharp"), McpFailurePolicy.nativeDependencies(
            listOf("@img/sharp-linuxmusl-arm64", "lodash")))
        assertEquals(listOf("sharp"), McpFailurePolicy.nativeDependencies(
            listOf("sharp", "@img/sharp-libvips-linuxmusl-arm64")))
    }

    @Test fun `partial sharp install does not count as installed`() {
        val root = java.nio.file.Files.createTempDirectory("mcp-sharp").toFile()
        try {
            val sharpDir = root.resolve("node_modules/sharp/lib")
            sharpDir.mkdirs()
            sharpDir.resolve("index.js").writeText("module.exports = {}")
            assertFalse(McpLaunchRepair.nativeInstalled(root, "sharp"))
            val imgDir = root.resolve("node_modules/@img/sharp-linuxmusl-arm64/lib")
            imgDir.mkdirs()
            imgDir.resolve("sharp-linuxmusl-arm64.node").writeText("binary")
            assertTrue(McpLaunchRepair.nativeInstalled(root, "sharp"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `transient failures are not terminal`() {
        assertNull(McpFailurePolicy.terminalReason("Connection timed out"))
        assertNull(McpFailurePolicy.terminalReason("npm error code ECONNRESET network"))
        assertNull(McpFailurePolicy.terminalReason("HTTP 503 from registry"))
        assertNull(McpFailurePolicy.terminalReason(null))
        assertFalse(McpFailurePolicy.isTerminal(""))
    }

    @Test fun `unsupported stored status blocks auto reconnect`() {
        val server = McpServerConfig("journal", "npx", listOf("-y", "github:obra/private-journal-mcp"))
        val stored = mapOf("journal" to McpStoredStatus(
            toolCount = 3, connectedAtMs = 1L, unsupportedReason = "Unsupported", unsupportedAtMs = 2L))
        assertTrue(McpReconnectPolicy.candidates(listOf(server), stored).isEmpty())
        val roundTrip = McpReconnectPolicy.parseStored(McpReconnectPolicy.serializeStored(stored))
        assertEquals("Unsupported", roundTrip["journal"]?.unsupportedReason)
    }
}
