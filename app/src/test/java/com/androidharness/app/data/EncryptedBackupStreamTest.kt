package com.androidharness.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

class EncryptedBackupStreamTest {
    private val password = "correct horse battery".toCharArray()

    private fun encrypt(plain: ByteArray, pw: CharArray = password): ByteArray {
        val out = ByteArrayOutputStream()
        EncryptedBackupStream.encrypting(out, pw).use { it.write(plain) }
        return out.toByteArray()
    }

    private fun decrypt(sealed: ByteArray, pw: CharArray = password): ByteArray =
        EncryptedBackupStream.decrypting(ByteArrayInputStream(sealed), pw).use { it.readBytes() }

    @Test fun `round trip empty small and multi chunk`() {
        for (size in listOf(0, 1, 100, EncryptedBackupStream.CHUNK_SIZE, EncryptedBackupStream.CHUNK_SIZE * 2 + 12345)) {
            val plain = Random(42).nextBytes(size)
            val sealed = encrypt(plain)
            assertTrue(EncryptedBackupStream.isEncrypted(sealed))
            assertFalse(sealed.copyOf(minOf(size, 64)).contentEquals(plain.copyOf(minOf(size, 64))) && size > 64)
            assertArrayEquals(plain, decrypt(sealed))
        }
    }

    @Test fun `byte at a time writes and reads`() {
        val plain = Random(7).nextBytes(5000)
        val out = ByteArrayOutputStream()
        EncryptedBackupStream.encrypting(out, password).use { stream -> plain.forEach { stream.write(it.toInt()) } }
        val input = EncryptedBackupStream.decrypting(ByteArrayInputStream(out.toByteArray()), password)
        val back = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) break
            back.write(b)
        }
        assertArrayEquals(plain, back.toByteArray())
    }

    @Test fun `wrong password fails at open`() {
        val sealed = encrypt("secret chats".toByteArray())
        assertThrows(IOException::class.java) { decrypt(sealed, "wrong password here".toCharArray()) }
    }

    @Test fun `short password rejected both ways`() {
        assertThrows(IllegalArgumentException::class.java) { encrypt(byteArrayOf(1), "short".toCharArray()) }
        val sealed = encrypt(byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) { decrypt(sealed, "short".toCharArray()) }
    }

    @Test fun `tampered ciphertext is detected`() {
        val sealed = encrypt(Random(1).nextBytes(1000))
        sealed[sealed.size - 20] = (sealed[sealed.size - 20].toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { decrypt(sealed) }
    }

    @Test fun `truncation and trailing data are detected`() {
        val sealed = encrypt(Random(2).nextBytes(EncryptedBackupStream.CHUNK_SIZE + 10))
        assertThrows(IOException::class.java) { decrypt(sealed.copyOf(sealed.size - 30)) }
        assertThrows(IOException::class.java) { decrypt(sealed + byteArrayOf(0)) }
        // Dropping the final frame entirely is truncation, not a clean end.
        assertThrows(IOException::class.java) { decrypt(sealed.copyOf(sealed.size - 20)) }
    }

    @Test fun `reordered frames are detected`() {
        val plain = Random(3).nextBytes(EncryptedBackupStream.CHUNK_SIZE * 2)
        val sealed = encrypt(plain)
        val frameSize = 4 + EncryptedBackupStream.CHUNK_SIZE + 16
        val header = sealed.copyOf(EncryptedBackupStream.HEADER_SIZE)
        val first = sealed.copyOfRange(EncryptedBackupStream.HEADER_SIZE, EncryptedBackupStream.HEADER_SIZE + frameSize)
        val second = sealed.copyOfRange(
            EncryptedBackupStream.HEADER_SIZE + frameSize,
            EncryptedBackupStream.HEADER_SIZE + frameSize * 2,
        )
        val rest = sealed.copyOfRange(EncryptedBackupStream.HEADER_SIZE + frameSize * 2, sealed.size)
        assertThrows(IOException::class.java) { decrypt(header + second + first + rest) }
    }

    @Test fun `plaintext archive is not mistaken for encrypted`() {
        assertFalse(EncryptedBackupStream.isEncrypted(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0)))
        assertFalse(EncryptedBackupStream.isEncrypted(ByteArray(0)))
        assertEquals(8, EncryptedBackupStream.MIN_PASSWORD_LENGTH)
    }

    @Test fun `same plaintext encrypts differently each time`() {
        val plain = "same chats".toByteArray()
        assertFalse(encrypt(plain).contentEquals(encrypt(plain)))
    }
}
