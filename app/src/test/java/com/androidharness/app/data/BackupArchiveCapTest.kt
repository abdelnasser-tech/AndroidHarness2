package com.androidharness.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class BackupArchiveCapTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `cap is a true 100 MB and workspace limits sit under it`() {
        assertEquals(100L * 1024 * 1024, BackupArchiveCap.MAX_BYTES)
        assertEquals(32L * 1024 * 1024, FullBackupPolicy.MAX_TOTAL_BYTES)
        assertTrue(FullBackupPolicy.MAX_TOTAL_BYTES < BackupArchiveCap.MAX_BYTES)
        assertEquals(16L * 1024 * 1024, FullBackupPolicy.MAX_FILE_BYTES)
    }

    @Test fun `counting stream aborts over the limit without writing the crossing chunk`() {
        val sink = ByteArrayOutputStream()
        val capped = BackupArchiveCap.CountingOutputStream(sink, maxBytes = 10)
        capped.write(ByteArray(10))
        assertEquals(10L, capped.bytesWritten)
        val error = assertThrows(BackupArchiveCap.ExceededException::class.java) {
            capped.write(byteArrayOf(1))
        }
        // Actual size reached and the limit are both named; nothing extra landed.
        assertEquals(11L, error.actualBytes)
        assertEquals(10L, error.maxBytes)
        assertTrue(error.message!!.contains("11 bytes"))
        assertTrue(error.message!!.contains("10 bytes"))
        assertEquals(10, sink.size())
    }

    @Test fun `default cap error names the 100 MB limit`() {
        val error = assertThrows(BackupArchiveCap.ExceededException::class.java) {
            BackupArchiveCap.requireWithinCap(BackupArchiveCap.MAX_BYTES + 1)
        }
        assertTrue(error.message!!.contains("${BackupArchiveCap.MAX_BYTES + 1} bytes"))
        assertTrue(error.message!!.contains("100 MB"))
        assertTrue(error.message!!.contains("${BackupArchiveCap.MAX_BYTES} bytes"))
        // Exactly at the cap is allowed.
        BackupArchiveCap.requireWithinCap(BackupArchiveCap.MAX_BYTES)
    }

    @Test fun `partial file is deleted when the cap aborts a file write`() {
        val file = File(temp.root, "partial.harnessbackup")
        val error = assertThrows(BackupArchiveCap.ExceededException::class.java) {
            runBlocking {
                BackupArchiveCap.writeToFile(file, maxBytes = 10) { out ->
                    out.write(ByteArray(8))
                    out.write(ByteArray(8))
                }
            }
        }
        assertEquals(16L, error.actualBytes)
        assertFalse("partial backup must not be left behind", file.exists())
    }

    @Test fun `file write under the cap is kept`() {
        val file = File(temp.root, "ok.harnessbackup")
        val result = runBlocking {
            BackupArchiveCap.writeToFile(file, maxBytes = 10) { out ->
                out.write(ByteArray(10))
                "done"
            }
        }
        assertEquals("done", result)
        assertTrue(file.isFile)
        assertEquals(10L, file.length())
    }

    @Test fun `encryption overhead counts toward the cap`() {
        // Header (37) fits a 50 byte cap; the authenticated final frame
        // (4 byte length + 16 byte tag) crosses it on close.
        val sink = ByteArrayOutputStream()
        val capped = BackupArchiveCap.CountingOutputStream(sink, maxBytes = 50)
        val error = assertThrows(BackupArchiveCap.ExceededException::class.java) {
            EncryptedBackupStream.encrypting(capped, "correct horse battery".toCharArray()).use { }
        }
        assertEquals(57L, error.actualBytes)
        assertTrue(sink.size() <= 50)
    }

    @Test fun `settings encryption reserves overhead and stays under the cap`() {
        val plain = ByteArray(100)
        val encrypted = BackupEncryption.encrypt(plain, "a long unique backup password".toCharArray())
        assertEquals(plain.size + BackupEncryption.OVERHEAD_BYTES, encrypted.size)
        assertTrue(encrypted.size <= BackupEncryption.MAX_BYTES)
        assertTrue(encrypted.size.toLong() <= BackupArchiveCap.MAX_BYTES)
        val error = assertThrows(IllegalArgumentException::class.java) {
            BackupEncryption.encrypt(ByteArray(BackupEncryption.MAX_BYTES), "a long unique backup password".toCharArray())
        }
        assertTrue(error.message!!.contains("too large"))
        assertTrue(error.message!!.contains("${BackupEncryption.MAX_BYTES} bytes"))
    }
}
