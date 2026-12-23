package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretPathGuardTest {
    private val pkg = "com.androidharness.app2"
    private fun failure(path: String, root: String?) = SecretPathGuard.failure(path, root, pkg)

    @Test fun `t15 secret shaped write outside app private refused with private alternative`() {
        val failure = failure("credentials.json", "/sdcard/Download/workspace")
        assertTrue(failure != null && failure.message!!.contains("0600"))
        assertTrue(failure(".env", "/sdcard/x") != null)
        assertTrue(failure("signing.keystore", "/data/local/tmp") != null)
    }

    @Test fun `app private and ordinary paths pass`() {
        assertEquals(null, failure(
            "credentials.json", "/data/data/com.androidharness.app2/files"))
        assertEquals(null, failure("notes.md", "/sdcard/Download"))
        assertEquals(null, failure("src/Main.kt", "/sdcard/Download"))
    }

    @Test fun `only this app's exact package counts as own storage`() {
        // The original app and lookalike packages are somebody else's storage.
        assertTrue(failure(".env", "/data/data/com.androidharness.app/files") != null)
        assertTrue(failure(".env", "/data/data/com.androidharness.app2evil/files") != null)
        assertTrue(failure(".env", "/data/user/0/com.androidharness.app/files") != null)
        assertTrue(failure(".env", "/storage/emulated/0/Android/data/com.androidharness.app/files/workspace") != null)
        assertTrue(failure(".env", "/storage/emulated/0/Android/data/com.androidharness.app2evil/files/workspace") != null)
        assertTrue(failure(".env", "/sdcard/Android/data/com.androidharness.app/files/workspace") != null)
        // Own private dir, any profile, and own external-files workspace pass.
        // The emulated volume carries the profile id (/storage/emulated/0),
        // which is the shape getExternalFilesDir() actually returns.
        assertEquals(null, failure(".env", "/data/user/10/com.androidharness.app2/files"))
        assertEquals(null, failure(".env", "/data/user_de/0/com.androidharness.app2/files"))
        assertEquals(null, failure(
            ".env", "/storage/emulated/0/Android/data/com.androidharness.app2/files/workspace"))
        assertEquals(null, failure(
            ".env", "/storage/emulated/10/Android/data/com.androidharness.app2/files/workspace"))
        assertEquals(null, failure(
            ".env", "/storage/1234-5678/Android/data/com.androidharness.app2/files/workspace"))
        assertEquals(null, failure(
            ".env", "/sdcard/Android/data/com.androidharness.app2/files/workspace"))
        assertEquals(null, failure(
            ".env", "/mnt/user/0/emulated/0/Android/data/com.androidharness.app2/files/workspace"))
        assertEquals(null, failure(
            ".env", "/data/media/0/Android/data/com.androidharness.app2/files/workspace"))
    }

    @Test fun `common secret filenames are covered and templates pass`() {
        for (path in listOf(
            ".envrc", ".env.local", ".npmrc", ".pypirc", ".netrc", "id_ecdsa", "id_dsa.pub",
            "cert.p12", "cert.pfx", "service-account.json", "service_account_key.json",
            "auth.json", "key.properties", ".ssh/config", ".aws/credentials", "config/.gnupg/pubring.kbx",
        )) {
            assertTrue(path, failure(path, "/sdcard/Download") != null)
        }
        for (path in listOf(
            ".env.example", ".env.sample", ".env.template", ".env.dist",
            "credentials.example.json", "config.example.yaml", "README.md",
        )) {
            assertEquals(path, null, failure(path, "/sdcard/Download"))
        }
    }
}
