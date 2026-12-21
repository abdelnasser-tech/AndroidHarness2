package com.androidharness.app.tools.mcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class McpRegistryVerificationTest {
    @Before fun clear() = McpRegistryVerification.clearCacheForTest()

    @Test fun parsesRegistrySpecs() {
        assertEquals("private-journal-mcp", McpRegistryVerification.packageNameFromSpec("private-journal-mcp"))
        assertEquals("private-journal-mcp", McpRegistryVerification.packageNameFromSpec("private-journal-mcp@2.0.2"))
        assertEquals("@scope/pkg", McpRegistryVerification.packageNameFromSpec("@scope/pkg@1.0.0"))
        assertEquals("@scope/pkg", McpRegistryVerification.packageNameFromSpec("@scope/pkg"))
        assertNull(McpRegistryVerification.packageNameFromSpec("github:obra/private-journal-mcp"))
        assertNull(McpRegistryVerification.packageNameFromSpec("git+https://github.com/obra/private-journal-mcp.git"))
        assertNull(McpRegistryVerification.packageNameFromSpec("./local-server"))
        assertNull(McpRegistryVerification.packageNameFromSpec("/abs/path"))
        assertNull(McpRegistryVerification.packageNameFromSpec("https://example.com/pkg.tgz"))
    }

    @Test fun specExtractionSkipsFlagsAndCustomRegistries() {
        assertEquals("some-pkg", McpRegistryVerification.registrySpec(
            McpServerConfig("s", "npx", listOf("-y", "some-pkg@1.0.0"))))
        assertEquals("@scope/pkg", McpRegistryVerification.registrySpec(
            McpServerConfig("s", "npx", listOf("--package=@scope/pkg", "cmd"))))
        assertNull(McpRegistryVerification.registrySpec(
            McpServerConfig("s", "npx", listOf("-y", "github:obra/private-journal-mcp"))))
        assertNull(McpRegistryVerification.registrySpec(
            McpServerConfig("s", "npx", listOf("--registry=https://npm.example.com", "-y", "some-pkg"))))
        assertNull(McpRegistryVerification.registrySpec(
            McpServerConfig("s", "npx", listOf("-y", "some-pkg"),
                env = mapOf("npm_config_registry" to "https://npm.example.com"))))
        assertNull(McpRegistryVerification.registrySpec(
            McpServerConfig("s", "node", listOf("server.js"))))
        assertNull(McpRegistryVerification.registrySpec(
            McpServerConfig("s", "", emptyList(), type = "http", url = "https://example.com/mcp")))
    }

    @Test fun onlyDefinitive404ClassifiesUnsupported() = runBlocking {
        val config = McpServerConfig("journal", "npx", listOf("-y", "private-journal-mcp@2.0.2"))
        val missing = McpRegistryVerification.unsupportedReason(config) { 404 }
        assertNotNull(missing)
        assertTrue(missing!!.contains("private-journal-mcp"))
        assertTrue(missing.contains("does not exist in the registry"))
        McpRegistryVerification.clearCacheForTest()
        assertNull(McpRegistryVerification.unsupportedReason(config) { 200 })
        McpRegistryVerification.clearCacheForTest()
        assertNull(McpRegistryVerification.unsupportedReason(config) { 503 })
        McpRegistryVerification.clearCacheForTest()
        assertNull(McpRegistryVerification.unsupportedReason(config) { throw RuntimeException("offline") })
    }

    @Test fun unknownIsNotCached() = runBlocking {
        var calls = 0
        val fetch: suspend (String) -> Int = { calls++; if (calls == 1) 503 else 404 }
        assertEquals(McpRegistryVerification.Result.UNKNOWN,
            McpRegistryVerification.verify("some-pkg", fetch))
        assertEquals(McpRegistryVerification.Result.MISSING,
            McpRegistryVerification.verify("some-pkg", fetch))
        assertEquals(2, calls)
        // Definitive results are cached.
        assertEquals(McpRegistryVerification.Result.MISSING,
            McpRegistryVerification.verify("some-pkg", fetch))
        assertEquals(2, calls)
    }
}
