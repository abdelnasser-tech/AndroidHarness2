package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Race shape: an old OAuth flow finishing/failing must never null a newer
 * flow's pendingAuth. Every pendingAuth write must be under
 * synchronized(this@McpManager), and every clear identity-guarded
 * (pendingAuth === expected). Source-shape pin, same pattern as
 * ManifestSecurityTest; the interleaving itself needs a live manager.
 */
class McpPendingAuthLockingTest {

    private fun source(): String {
        val candidates = listOf(
            File("src/main/java/com/androidharness/app/tools/mcp/McpManager.kt"),
            File("app/src/main/java/com/androidharness/app/tools/mcp/McpManager.kt"),
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test fun `every pendingAuth clear is identity guarded under the lock`() {
        val src = source()
        // Exactly three raw null writes: the identity-guarded helper, the
        // atomic consume inside completeAuthentication's synchronized block,
        // and removeServer's server-name-guarded clear under the same lock.
        assertEquals(3, Regex("""pendingAuth = null""").findAll(src).count())
        assertTrue(src.contains(
            "if (pendingAuth?.serverName == name) pendingAuth = null"))
        assertTrue(src.contains(
            "synchronized(this@McpManager) { if (pendingAuth === expected) pendingAuth = null }"))
        // All completion paths clear through the helper.
        assertTrue(Regex("""clearPendingAuth\(pending\)""").findAll(src).count() >= 4)
        assertFalse(src.contains("onFailure { pendingAuth = null }"))
    }

    @Test fun `startAuthentication assignment is synchronized`() {
        val src = source()
        val start = src.substringAfter("suspend fun startAuthentication")
            .substringBefore("suspend fun completeAuthentication")
        assertTrue(start.contains("synchronized(this@McpManager)"))
        assertTrue(start.indexOf("synchronized(this@McpManager)") <
            start.indexOf("pendingAuth = PendingAuth"))
    }

    @Test fun `state check is single constant-time compare`() {
        val src = source()
        assertTrue(src.contains("MessageDigest.isEqual"))
        assertTrue(src.contains("if (!stateMatched)"))
        assertFalse(src.contains("stateParam != pending.state"))
    }
}
