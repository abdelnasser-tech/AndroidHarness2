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
    fun `latest release parsing accepts the exact upstream asset and digest`() {
        val digest = "a".repeat(64)
        val release = JadxProvision.parseLatestRelease(releaseJson(
            tag = "v0.10.1",
            asset = "jadx-headless-mcp-0.10.1-all.jar",
            url = "https://github.com/1013503897/jadx-headless-mcp/releases/download/" +
                "v0.10.1/jadx-headless-mcp-0.10.1-all.jar",
            digest = "sha256:$digest",
        ))
        assertEquals("0.10.1", release?.version)
        assertEquals("jadx-headless-mcp-0.10.1-all.jar", release?.asset)
        assertEquals(digest, release?.sha256)
        assertTrue(JadxProvision.isNewer("0.10.1", JadxProvision.VERSION))
        assertFalse(JadxProvision.isNewer(JadxProvision.VERSION, "0.10.1"))
        assertFalse(JadxProvision.isNewer("0.9.0", "0.9.0"))
    }

    @Test
    fun `latest release parsing rejects lookalikes and malformed payloads`() {
        val goodUrl = "https://github.com/1013503897/jadx-headless-mcp/releases/download/" +
            "v0.10.1/jadx-headless-mcp-0.10.1-all.jar"
        // Wrong repo in the download URL.
        assertEquals(null, JadxProvision.parseLatestRelease(releaseJson(
            tag = "v0.10.1", asset = "jadx-headless-mcp-0.10.1-all.jar",
            url = goodUrl.replace("1013503897", "someone-else"), digest = null)))
        // Asset that does not match the tag version.
        assertEquals(null, JadxProvision.parseLatestRelease(releaseJson(
            tag = "v0.10.1", asset = "jadx-headless-mcp-0.9.0-all.jar",
            url = goodUrl, digest = null)))
        // Non-version tag.
        assertEquals(null, JadxProvision.parseLatestRelease(releaseJson(
            tag = "nightly", asset = "jadx-headless-mcp-0.10.1-all.jar",
            url = goodUrl, digest = null)))
        // Malformed digest.
        assertEquals(null, JadxProvision.parseLatestRelease(releaseJson(
            tag = "v0.10.1", asset = "jadx-headless-mcp-0.10.1-all.jar",
            url = goodUrl, digest = "sha256:not-hex")))
        // No digest on a non-pinned release: never auto-installs.
        assertEquals(null, JadxProvision.parseLatestRelease(releaseJson(
            tag = "v0.10.1", asset = "jadx-headless-mcp-0.10.1-all.jar",
            url = goodUrl, digest = null)))
        assertEquals(null, JadxProvision.parseLatestRelease("not json"))
        assertEquals(null, JadxProvision.parseLatestRelease("{}"))
    }

    @Test
    fun `pinned release keeps its checksum when the API omits the digest`() {
        val release = JadxProvision.parseLatestRelease(releaseJson(
            tag = "v" + JadxProvision.VERSION,
            asset = JadxProvision.ASSET,
            url = JadxProvision.URL,
            digest = null,
        ))
        assertEquals(JadxProvision.SHA256, release?.sha256)
        assertEquals(JadxProvision.pinnedRelease(), release)
    }

    @Test
    fun `marker round-trips version and checksum and reads the old format`() {
        val sha = "b".repeat(64)
        val marker = JadxProvision.markerText("0.10.1", sha)
        assertEquals("0.10.1", JadxProvision.versionFromMarker(marker))
        assertEquals(sha, JadxProvision.sha256FromMarker(marker))
        // Pre-auto-update markers held only the version.
        assertEquals("0.9.0", JadxProvision.versionFromMarker("0.9.0"))
        assertEquals(null, JadxProvision.sha256FromMarker("0.9.0"))
        assertEquals(null, JadxProvision.versionFromMarker("garbage"))
        assertEquals(null, JadxProvision.versionFromMarker(null))
    }

    @Test
    fun `launcher names the installed jar version`() {
        val script = JadxProvision.launcher("jadx-headless-mcp-0.10.1-all.jar")
        assertTrue(script.contains("/jadx/jadx-headless-mcp-0.10.1-all.jar"))
        assertTrue(script.contains("--transport stdio"))
    }

    private fun releaseJson(tag: String, asset: String, url: String, digest: String?): String {
        val digestField = if (digest == null) "" else ", \"digest\": \"$digest\""
        return """
            {"tag_name": "$tag", "assets": [
              {"name": "checksums.txt", "browser_download_url": "https://example.invalid/x"},
              {"name": "$asset", "browser_download_url": "$url", "size": 42000000$digestField}
            ]}
        """.trimIndent()
    }

    @Test
    fun `latest release parse requires versioned all jar on the upstream repo`() {
        val sha = "a".repeat(64)
        val json = """{"tag_name":"v0.10.1","assets":[
            {"name":"jadx-headless-mcp-0.10.1-all.jar",
             "browser_download_url":"https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.10.1/jadx-headless-mcp-0.10.1-all.jar",
             "digest":"sha256:$sha"}]}"""
        val latest = JadxProvision.parseLatestRelease(json)!!
        assertEquals("0.10.1", latest.version)
        assertEquals(sha, latest.sha256)
        assertTrue(JadxProvision.isNewer("0.10.1", "0.9.0"))
        assertFalse(JadxProvision.isNewer("0.9.0", "0.9.0"))
        assertFalse(JadxProvision.isNewer("0.8.9", "0.9.0"))
        // Wrong repo, wrong asset, and junk all refuse.
        assertNull(JadxProvision.parseLatestRelease(json.replace("1013503897", "someoneelse")))
        assertNull(JadxProvision.parseLatestRelease(json.replace("-all.jar", ".jar")))
        assertNull(JadxProvision.parseLatestRelease("not json"))
        assertEquals("jadx-headless-mcp-0.10.1-all.jar", JadxProvision.assetFor("0.10.1"))
        assertTrue(JadxProvision.launcher("jadx-headless-mcp-0.10.1-all.jar")
            .contains("jadx-headless-mcp-0.10.1-all.jar"))
    }
}
