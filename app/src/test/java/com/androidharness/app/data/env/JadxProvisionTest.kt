package com.androidharness.app.data.env

import com.androidharness.app.data.AppSettings
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `status text follows the toggle, never a stored enable prompt`() {
        assertTrue(JadxProvision.statusText("0.9.0", enabled = true, running = false)
            .startsWith("Enabled. JADX tools are available for the next Code run"))
        assertTrue(JadxProvision.statusText("0.9.0", enabled = true, running = true)
            .contains("server is running"))
        assertFalse(JadxProvision.statusText("0.9.0", enabled = true, running = false)
            .contains("Enable it"))
        assertTrue(JadxProvision.statusText("0.9.0", enabled = false, running = false)
            .contains("Enable it to expose"))
        assertTrue(JadxProvision.statusText(null, enabled = true, running = false)
            .startsWith("Not installed"))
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

    @Test
    fun `latest release parse requires versioned all jar on the upstream repo`() {
        val sha = "a".repeat(64)
        val json = """{"tag_name":"v0.10.1","assets":[
            {"name":"jadx-headless-mcp-0.10.1-all.jar",
             "browser_download_url":"https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.10.1/jadx-headless-mcp-0.10.1-all.jar",
             "digest":"sha256:$sha"}]}"""
        val latest = JadxProvision.parseLatest(json)!!
        assertEquals("0.10.1", latest.version)
        assertEquals(sha, latest.sha256)
        assertTrue(JadxProvision.isNewer("0.10.1", "0.9.0"))
        assertFalse(JadxProvision.isNewer("0.9.0", "0.9.0"))
        assertFalse(JadxProvision.isNewer("0.8.9", "0.9.0"))
        // Wrong repo, wrong asset, and junk all refuse.
        assertNull(JadxProvision.parseLatest(json.replace("1013503897", "someoneelse")))
        assertNull(JadxProvision.parseLatest(json.replace("-all.jar", ".jar")))
        assertNull(JadxProvision.parseLatest("not json"))
        assertEquals("jadx-headless-mcp-0.10.1-all.jar", JadxProvision.assetFor("0.10.1"))
        assertTrue(JadxProvision.launcher("jadx-headless-mcp-0.10.1-all.jar")
            .contains("jadx-headless-mcp-0.10.1-all.jar"))
    }
}
