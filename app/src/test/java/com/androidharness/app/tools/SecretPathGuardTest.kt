package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretPathGuardTest {
    @Test fun `t15 secret shaped write outside app private refused with private alternative`() {
        val failure = SecretPathGuard.failure("credentials.json", "/sdcard/Download/workspace")
        assertTrue(failure != null && failure.message!!.contains("0600"))
        assertTrue(SecretPathGuard.failure(".env", "/sdcard/x") != null)
        assertTrue(SecretPathGuard.failure("signing.keystore", "/data/local/tmp") != null)
    }

    @Test fun `app private and ordinary paths pass`() {
        assertEquals(null, SecretPathGuard.failure(
            "credentials.json", "/data/data/com.androidharness.app2/files"))
        assertEquals(null, SecretPathGuard.failure("notes.md", "/sdcard/Download"))
        assertEquals(null, SecretPathGuard.failure("src/Main.kt", "/sdcard/Download"))
    }
}
