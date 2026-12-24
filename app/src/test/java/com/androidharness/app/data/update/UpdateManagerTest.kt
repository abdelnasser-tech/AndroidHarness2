package com.androidharness.app.data.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

class UpdateManagerTest {
    @Test fun `release tag wins over marketing name and trailing dates`() {
        assertEquals("v3.2-release", UpdateManager.releaseVersion("v3.2-release", "AndroidHarness October 31 2026"))
        assertTrue(UpdateManager.isNewer("3.2 (build 2026-10-31)", "3.1"))
        assertFalse(UpdateManager.isNewer("3.1 (build 2026-10-31)", "3.2"))
    }

    @Test fun `selects highest compatible version including prereleases instead of first entry`() {
        val entries = Json.parseToJsonElement("""[
          {"tag_name":"v2.9","name":"Older release republished today","assets":[{"name":"app.apk","digest":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","browser_download_url":"https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v2.9/app.apk"}]},
          {"tag_name":"v3.2","name":"October 31 2026","prerelease":true,"assets":[{"name":"app.apk","digest":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","browser_download_url":"https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v3.2/app.apk"}]},
          {"tag_name":"v9.0","draft":true,"assets":[{"name":"app.apk","digest":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","browser_download_url":"https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v9.0/app.apk"}]},
          {"tag_name":"v8.0","assets":[{"name":"app-x86_64.apk","digest":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","browser_download_url":"https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v8.0/app-x86_64.apk"}]},
          {"tag_name":"v7.0","assets":[]}
        ]""").jsonArray
        assertEquals("3.2", UpdateManager.selectRelease(entries, listOf("arm64-v8a"))?.tag)
    }

    @Test
    fun `tag styles used by this repo parse correctly`() {
        // "Alpha-v0.3" is the actual tag shape on GitHub Releases.
        assertTrue(UpdateManager.isNewer("Alpha-v0.3", "0.2-alpha"))
        assertTrue(UpdateManager.isNewer("Alpha-v1.0", "Alpha-v0.31"))
        assertFalse(UpdateManager.isNewer("Alpha-v0.3", "0.3-alpha"))
        assertFalse(UpdateManager.isNewer("Alpha-v0.3", "Alpha-v0.3"))
    }

    @Test
    fun `version names with suffixes compare by numeric core`() {
        assertTrue(UpdateManager.isNewer("0.4-alpha", "0.3-alpha"))
        // Numeric compare: segment 30 beats segment 4, so 0.30 counts as
        // newer than 0.4 - standard dot-segment semantics.
        assertTrue(UpdateManager.isNewer("0.30-alpha", "0.4-alpha"))
        assertTrue(UpdateManager.isNewer("v1.2.3", "1.2.2"))
        assertFalse(UpdateManager.isNewer("1.2.10", "1.3")) // minor wins over patch size
    }

    @Test
    fun `garbage versions never prompt`() {
        assertFalse(UpdateManager.isNewer("nightly-build", "0.3-alpha"))
        assertFalse(UpdateManager.isNewer("", "0.3-alpha"))
        assertFalse(UpdateManager.isNewer("0.5-alpha", ""))
    }

    @Test
    fun `patch-level bumps are detected`() {
        assertTrue(UpdateManager.isNewer("Alpha-v0.31", "Alpha-v0.3"))
    }

    @Test fun `dash build scheme prompts for published release`() {
        // Regression: 4.1-88 parsed as 4.1, equal to 4.1-87, never prompted.
        assertTrue(UpdateManager.isNewer("v4.1-88", "4.1-87"))
        assertFalse(UpdateManager.isNewer("v4.1-87", "4.1-87"))
        assertFalse(UpdateManager.isNewer("v4.1-86", "4.1-87"))
        assertTrue(UpdateManager.isNewer("v4.2-1", "4.1-99"))
        // Suffix words and build dates are not dash builds.
        assertFalse(UpdateManager.isNewer("0.3-alpha", "0.3"))
        assertTrue(UpdateManager.isNewer("3.2 (build 2026-10-31)", "3.1"))
    }

    @Test fun `published release asset verified against tag and sidecar`() {
        val hex = "a".repeat(64)
        val entries = Json.parseToJsonElement("""[
          {"tag_name":"v4.1-88","name":"AndroidHarness 2 4.1-88","assets":[
            {"name":"AndroidHarness2-4.1-87-arm64-v8a.apk","browser_download_url":"https://github.com/x/old.apk"},
            {"name":"AndroidHarness2-4.1-88-arm64-v8a.apk","size":123,"browser_download_url":"https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v4.1-88/AndroidHarness2-4.1-88-arm64-v8a.apk"},
            {"name":"AndroidHarness2-4.1-88-arm64-v8a.apk.sha256","browser_download_url":"https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v4.1-88/AndroidHarness2-4.1-88-arm64-v8a.apk.sha256"}
          ]}
        ]""").jsonArray
        val release = UpdateManager.selectRelease(entries, listOf("arm64-v8a"))!!
        assertEquals("AndroidHarness2-4.1-88-arm64-v8a.apk", release.apkName)
        assertTrue(release.checksumUrl!!.endsWith(".apk.sha256"))
        assertEquals(hex, UpdateManager.parseChecksumSidecar(
            "$hex  AndroidHarness2-4.1-88-arm64-v8a.apk\n", release.apkName))
        assertNull(UpdateManager.parseChecksumSidecar(
            "$hex  other.apk\n", release.apkName))
        assertNull(UpdateManager.parseChecksumSidecar("not-a-hash  x.apk", release.apkName))
    }

    @Test fun `unverifiable or unbound assets never prompt`() {
        val base = "https://github.com/abdelnasser-tech/AndroidHarness2/releases/download"
        val hex = "c".repeat(64)
        fun entries(asset: String) = Json.parseToJsonElement(
            "[{\"tag_name\":\"v4.1-90\",\"name\":\"AndroidHarness 2 4.1-90\"," +
                "\"html_url\":\"https://evil.example/x\",\"assets\":[" + asset + "]}]",
        ).jsonArray
        val apk = "AndroidHarness2-4.1-90-arm64-v8a.apk"
        assertNull(UpdateManager.selectRelease(entries(
            "{\"name\":\"" + apk + "\",\"browser_download_url\":\"" + base + "/v4.1-90/" + apk + "\"}",
        ), listOf("arm64-v8a")))
        assertNull(UpdateManager.selectRelease(entries(
            "{\"name\":\"" + apk + "\",\"digest\":\"sha256:" + hex +
                "\",\"browser_download_url\":\"" + base + "/v4.1-89/" + apk + "\"}",
        ), listOf("arm64-v8a")))
        assertNull(UpdateManager.selectRelease(entries(
            "{\"name\":\"" + apk + "\",\"browser_download_url\":\"" + base + "/v4.1-90/" + apk + "\"}," +
                "{\"name\":\"" + apk + ".sha256\",\"browser_download_url\":\"" + base + "/v4.1-89/" + apk + ".sha256\"}",
        ), listOf("arm64-v8a")))
        val release = UpdateManager.selectRelease(entries(
            "{\"name\":\"" + apk + "\",\"digest\":\"sha256:" + hex +
                "\",\"browser_download_url\":\"" + base + "/v4.1-90/" + apk + "\"}",
        ), listOf("arm64-v8a"))!!
        assertEquals(apk, release.apkName)
        assertEquals(hex, release.apkSha256)
        assertNull(release.checksumUrl)
        assertEquals(
            "https://github.com/abdelnasser-tech/AndroidHarness2/releases/tag/v4.1-90",
            release.htmlUrl,
        )
    }

    @Test fun `exact published asset preferred over generic arm64 listed first`() {
        val base = "https://github.com/abdelnasser-tech/AndroidHarness2/releases/download/v4.1-90"
        val hex = "d".repeat(64)
        val entries = Json.parseToJsonElement(
            "[{\"tag_name\":\"v4.1-90\",\"name\":\"AndroidHarness 2 4.1-90\",\"assets\":[" +
                "{\"name\":\"generic-arm64-v8a.apk\",\"digest\":\"sha256:" + hex +
                "\",\"browser_download_url\":\"" + base + "/generic-arm64-v8a.apk\"}," +
                "{\"name\":\"AndroidHarness2-4.1-90-arm64-v8a.apk\",\"digest\":\"sha256:" + hex +
                "\",\"browser_download_url\":\"" + base + "/AndroidHarness2-4.1-90-arm64-v8a.apk\"}]}]",
        ).jsonArray
        assertEquals(
            "AndroidHarness2-4.1-90-arm64-v8a.apk",
            UpdateManager.selectRelease(entries, listOf("arm64-v8a"))?.apkName,
        )
    }

    @Test fun `checksum verdict fails closed and cross-checks both sources`() {
        val hex = "e".repeat(64)
        val other = "f".repeat(64)
        assertFalse(UpdateManager.checksumMatches(null, null, hex))
        assertTrue(UpdateManager.checksumMatches(hex, null, hex))
        assertTrue(UpdateManager.checksumMatches(null, hex.uppercase(), hex))
        assertTrue(UpdateManager.checksumMatches(hex, hex, hex))
        assertFalse(UpdateManager.checksumMatches(hex, other, hex))
        assertFalse(UpdateManager.checksumMatches(other, hex, hex))
        assertEquals(hex, UpdateManager.parseChecksumSidecar(hex + " *app.apk\n", "app.apk"))
        assertNull(UpdateManager.parseChecksumSidecar(hex + "\n", "app.apk"))
        assertNull(UpdateManager.parseChecksumSidecar(
            hex + "  app.apk\n" + hex + "  app.apk\n", "app.apk"))
        assertNull(UpdateManager.parseChecksumSidecar(hex + "  app.apk", null))
    }

    @Test fun `later snooze hides only the same tag until its deadline`() {
        val until = 1_000_000L + UpdateManager.SNOOZE_MS
        // Same tag inside the window: automatic prompt suppressed.
        assertTrue(UpdateManager.snoozeSuppresses("4.1-93", until, "4.1-93", 1_000_000L))
        assertTrue(UpdateManager.snoozeSuppresses("4.1-93", until, "4.1-93", until - 1))
        // Deadline reached: prompt again.
        assertFalse(UpdateManager.snoozeSuppresses("4.1-93", until, "4.1-93", until))
        // A newer release breaks the snooze immediately.
        assertFalse(UpdateManager.snoozeSuppresses("4.1-93", until, "4.1-94", 1_000_000L))
        // Nothing snoozed yet.
        assertFalse(UpdateManager.snoozeSuppresses(null, 0L, "4.1-93", 1_000_000L))
        // Clock-skew guard: a deadline more than one snooze window
        // out (written while the clock was set ahead, then corrected)
        // must not hide the tag for the whole skew.
        assertFalse(UpdateManager.snoozeSuppresses(
            "4.1-93", until + UpdateManager.SNOOZE_MS, "4.1-93", 1_000_000L))
        assertTrue(UpdateManager.snoozeSuppresses(
            "4.1-93", 1_000_000L + UpdateManager.SNOOZE_MS, "4.1-93", 1_000_000L))
    }

    @Test fun `date tags and overflowing segments never prompt`() {
        // A manually created date-tagged release must not outrank
        // the real 4.1-NN scheme and prompt every install.
        assertFalse(UpdateManager.isNewer("v2026.12.24", "4.1-95"))
        assertFalse(UpdateManager.isNewer("v2026", "4.1-95"))
        // Overflowing/absurd segments fail closed, not parse as 0
        // or as a giant build number.
        assertFalse(UpdateManager.isNewer("4.1-9999999", "4.1-95"))
        assertFalse(UpdateManager.isNewer("4.1000000", "4.1-95"))
        assertFalse(UpdateManager.isNewer("9999999999.1", "4.1-95"))
        // Real scheme still prompts.
        assertTrue(UpdateManager.isNewer("v4.1-96", "4.1-95"))
        assertTrue(UpdateManager.isNewer("v4.2-1", "4.1-95"))
        // selectRelease skips the date-tagged release entirely,
        // even with a verifiable generic asset.
        val hex = "a".repeat(64)
        val entries = Json.parseToJsonElement(
            "[{\"tag_name\":\"v2026.12.24\",\"name\":\"Nightly\",\"assets\":[" +
                "{\"name\":\"app-arm64-v8a.apk\",\"digest\":\"sha256:" + hex +
                "\",\"browser_download_url\":\"https://github.com/abdelnasser-tech/" +
                "AndroidHarness2/releases/download/v2026.12.24/app-arm64-v8a.apk\"}]}]",
        ).jsonArray
        assertNull(UpdateManager.selectRelease(entries, listOf("arm64-v8a")))
    }
}
