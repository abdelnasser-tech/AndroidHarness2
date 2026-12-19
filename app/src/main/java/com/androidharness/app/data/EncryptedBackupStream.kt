package com.androidharness.app.data

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Optional password encryption for chat backup archives, as a streaming
 * envelope around the exact same zip bytes the plaintext backup writes.
 * Plaintext stays the default everywhere; this is only used when the user
 * explicitly turns encryption on and sets a password.
 *
 * Why not [BackupEncryption]: that format is whole-file in memory and capped
 * at 4 MB, fine for settings, unusable for chat archives with images. This
 * envelope encrypts in fixed-size chunks so memory stays flat at any size.
 *
 * Format v1:
 *   header  magic "AHBE" | version 1 | salt 16 | base nonce 12 | chunk size u32be
 *   frames  ciphertext length u32be | AES-256-GCM ciphertext (tag appended)
 * Key: PBKDF2-HmacSHA256, 600k iterations, same cost as the settings backup.
 * Each frame uses baseNonce XOR frame counter as its GCM nonce, and the
 * header, counter, and a final-frame flag as AAD, so frames cannot be
 * reordered, dropped, duplicated, or spliced from another backup. The stream
 * ends with an authenticated empty final frame; EOF before it is truncation,
 * and any byte after it is an error.
 *
 * The password array is caller-owned and is not wiped here; callers wipe
 * their copy when done.
 */
object EncryptedBackupStream {
    const val MIN_PASSWORD_LENGTH = 8
    const val MAX_PASSWORD_LENGTH = 1024
    const val CHUNK_SIZE = 256 * 1024
    const val HEADER_SIZE = 37
    private const val VERSION = 1
    private const val ITERATIONS = 600_000
    private const val TAG_BYTES = 16
    private val MAGIC = byteArrayOf('A'.code.toByte(), 'H'.code.toByte(), 'B'.code.toByte(), 'E'.code.toByte())

    fun isEncrypted(header: ByteArray): Boolean =
        header.size >= MAGIC.size + 1 &&
            header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC) &&
            header[MAGIC.size].toInt() == VERSION

    fun validatePassword(password: CharArray) {
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
            "Use a backup password between $MIN_PASSWORD_LENGTH and $MAX_PASSWORD_LENGTH characters."
        }
    }

    fun encrypting(out: OutputStream, password: CharArray): OutputStream {
        validatePassword(password)
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val baseNonce = ByteArray(12).also(random::nextBytes)
        val header = MAGIC + byteArrayOf(VERSION.toByte()) + salt + baseNonce + u32(CHUNK_SIZE)
        out.write(header)
        return EncryptingStream(out, deriveKey(password, salt), header, baseNonce)
    }

    fun decrypting(input: InputStream, password: CharArray): InputStream {
        validatePassword(password)
        val header = ByteArray(HEADER_SIZE)
        readFully(input, header)
        require(isEncrypted(header)) { "This is not an encrypted AndroidHarness backup." }
        val chunkSize = readU32(header, 33)
        require(chunkSize in 1024..(16 * 1024 * 1024)) { "Damaged encrypted backup." }
        val salt = header.copyOfRange(5, 21)
        val baseNonce = header.copyOfRange(21, 33)
        return DecryptingStream(input, deriveKey(password, salt), header, baseNonce, chunkSize)
    }

    private fun deriveKey(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun cipher(mode: Int, key: ByteArray, header: ByteArray, baseNonce: ByteArray, counter: Long, final: Boolean): Cipher {
        val nonce = baseNonce.copyOf()
        for (i in 0 until 8) nonce[4 + i] = (nonce[4 + i].toInt() xor (counter ushr (56 - 8 * i)).toInt()).toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        cipher.updateAAD(u64(counter))
        cipher.updateAAD(byteArrayOf(if (final) 1 else 0))
        return cipher
    }

    private fun u32(value: Int) = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
    )

    private fun u64(value: Long) = ByteArray(8) { (value ushr (56 - 8 * it)).toByte() }

    private fun readU32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)

    private fun readFully(input: InputStream, into: ByteArray): Boolean {
        var read = 0
        while (read < into.size) {
            val n = input.read(into, read, into.size - read)
            if (n < 0) {
                if (read == 0) return false
                throw EOFException("Truncated encrypted backup.")
            }
            read += n
        }
        return true
    }

    private class EncryptingStream(
        private val out: OutputStream,
        private val key: ByteArray,
        private val header: ByteArray,
        private val baseNonce: ByteArray,
    ) : OutputStream() {
        private val buffer = ByteArray(CHUNK_SIZE)
        private var buffered = 0
        private var counter = 0L
        private var closed = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            check(!closed) { "Encrypted backup stream is closed." }
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val take = minOf(remaining, CHUNK_SIZE - buffered)
                b.copyInto(buffer, buffered, offset, offset + take)
                buffered += take
                offset += take
                remaining -= take
                if (buffered == CHUNK_SIZE) emit(final = false)
            }
        }

        private fun emit(final: Boolean) {
            val plain = if (final) ByteArray(0) else buffer.copyOf(buffered)
            val sealed = cipher(Cipher.ENCRYPT_MODE, key, header, baseNonce, counter, final).doFinal(plain)
            out.write(u32(sealed.size))
            out.write(sealed)
            counter++
            buffered = 0
            plain.fill(0)
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (buffered > 0) emit(final = false)
                emit(final = true)
                out.flush()
            } finally {
                key.fill(0)
                buffer.fill(0)
                out.close()
            }
        }
    }

    private class DecryptingStream(
        private val input: InputStream,
        private val key: ByteArray,
        private val header: ByteArray,
        private val baseNonce: ByteArray,
        private val chunkSize: Int,
    ) : InputStream() {
        private var plain = ByteArray(0)
        private var pos = 0
        private var counter = 0L
        private var finished = false

        init {
            // Decrypt the first frame now so a wrong password fails at open,
            // before any restore preview or write happens.
            fill()
        }

        private fun fill() {
            if (finished) return
            val lengthBytes = ByteArray(4)
            if (!readFully(input, lengthBytes)) {
                throw IOException("Truncated encrypted backup: the final frame is missing.")
            }
            val length = readU32(lengthBytes, 0)
            if (length !in TAG_BYTES..(chunkSize + TAG_BYTES)) {
                throw IOException("Damaged encrypted backup.")
            }
            val sealed = ByteArray(length)
            if (!readFully(input, sealed)) throw IOException("Truncated encrypted backup.")
            // An empty plaintext frame is the authenticated end marker. Try it
            // as final only when it can be one; a non-final empty frame is
            // never produced by the encryptor, so failure means wrong password
            // or tampering either way.
            val isFinal = length == TAG_BYTES
            plain = try {
                cipher(Cipher.DECRYPT_MODE, key, header, baseNonce, counter, isFinal).doFinal(sealed)
            } catch (e: GeneralSecurityException) {
                throw IOException("Incorrect backup password or damaged backup.", e)
            }
            counter++
            pos = 0
            if (isFinal) {
                finished = true
                if (input.read() >= 0) throw IOException("Damaged encrypted backup: data after the final frame.")
            }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= plain.size) {
                if (finished) return -1
                fill()
            }
            val take = minOf(len, plain.size - pos)
            plain.copyInto(b, off, pos, pos + take)
            pos += take
            return take
        }

        override fun close() {
            key.fill(0)
            plain.fill(0)
            input.close()
        }
    }
}
