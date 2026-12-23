package com.androidharness.app.data

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CredentialCipherTest {
    private fun softwareKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun roundTripPreservesValue() {
        val key = softwareKey()
        val secret = "sk-test-{\"nested\":true} ünïcode"
        val encoded = CredentialCipher.encrypt(key, secret)
        assertTrue(CredentialCipher.isEncrypted(encoded))
        assertTrue(!encoded.contains("sk-test"))
        assertEquals(secret, CredentialCipher.decrypt(key, encoded))
    }

    @Test
    fun ivIsRandomPerValue() {
        val key = softwareKey()
        assertNotEquals(
            CredentialCipher.encrypt(key, "same"),
            CredentialCipher.encrypt(key, "same"),
        )
    }

    @Test
    fun tamperedCiphertextFails() {
        val key = softwareKey()
        val encoded = CredentialCipher.encrypt(key, "secret")
        val tampered = encoded.dropLast(4) + "AAAA"
        try {
            CredentialCipher.decrypt(key, tampered)
            fail("tampered value decrypted")
        } catch (_: Exception) {
            // GCM tag verification must reject it.
        }
    }

    @Test
    fun wrongKeyFails() {
        val encoded = CredentialCipher.encrypt(softwareKey(), "secret")
        try {
            CredentialCipher.decrypt(softwareKey(), encoded)
            fail("wrong key decrypted")
        } catch (_: Exception) {
            // Expected.
        }
    }
}
