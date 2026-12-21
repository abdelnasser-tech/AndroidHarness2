package com.androidharness.app.data.env

import com.androidharness.app.data.AppSettings
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JadxProvisionTest {
    @Test
    fun `pinned release and checksum`() {
        assertEquals("0.9.0", JadxProvision.VERSION)
        assertEquals(64, JadxProvision.SHA256.length)
        assertTrue(JadxProvision.URL.endsWith("/v0.9.0/" + JadxProvision.ASSET))
    }

    @Test
    fun `launcher is prefix relative stdio only and capped`() {
        val script = JadxProvision.launcher()
        assertTrue(script.contains("PREFIX=\"${'$'}(cd \"${'$'}DIR/..\" && pwd)\""))
        assertTrue(script.contains("-Xmx1536M"))
        assertTrue(script.contains("--transport stdio"))
        assertTrue(script.contains("--decompile-timeout-ms 90000"))
        assertTrue(script.contains("lib/server"))
        assertFalse(script.contains("--transport http"))
    }

    @Test
    fun `output cap and default off`() {
        assertFalse(AppSettings().jadxMcpEnabled)
        val capped = JadxProvision.capOutput("x".repeat(JadxProvision.MAX_OUTPUT_CHARS + 10))
        assertTrue(capped.contains("output truncated"))
        assertTrue(capped.length < JadxProvision.MAX_OUTPUT_CHARS + 100)
    }

    @Test
    fun `load path confined to workspace download or app storage`() {
        val workspace = Files.createTempDirectory("jadx-ws").toFile()
        val prefix = Files.createTempDirectory("jadx-prefix").toFile()
        val inside = File(workspace, "app.apk").apply { writeText("apk") }
        val outside = Files.createTempFile("outside", ".apk").toFile()
        try {
            assertTrue(JadxProvision.allowedLoadPath(inside.absolutePath, workspace, prefix))
            assertFalse(JadxProvision.allowedLoadPath(outside.absolutePath, workspace, prefix))
            assertFalse(JadxProvision.allowedLoadPath(File(workspace, "missing.apk").absolutePath, workspace, prefix))
        } finally {
            workspace.deleteRecursively()
            prefix.deleteRecursively()
            outside.delete()
        }
    }
}
