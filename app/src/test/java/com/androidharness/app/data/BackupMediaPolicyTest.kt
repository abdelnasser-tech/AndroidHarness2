package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BackupMediaPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `media extensions nested and renamed magic excluded`() {
        assertTrue(BackupMediaPolicy.isMediaPath("a/b/photo.JPG"))
        assertTrue(BackupMediaPolicy.isMediaPath("clip.webm"))
        assertTrue(BackupMediaPolicy.isMediaPath("song.flac"))
        assertFalse(BackupMediaPolicy.isMediaPath("notes/readme.md"))
        val renamed = File(temp.root, "data.bin").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        }
        assertTrue(BackupMediaPolicy.isMediaFile("data.bin", renamed))
        val text = File(temp.root, "notes.txt").apply { writeText("hello") }
        assertFalse(BackupMediaPolicy.isMediaFile("notes.txt", text))
    }

    @Test fun `embedded media blob stripped text kept`() {
        val stripped = BackupMediaPolicy.stripEmbeddedMedia(
            "before data:image/png;base64,iVBORw0KGgo= after data:video/mp4;base64,AAAA end",
        )
        assertEquals(2, stripped.count)
        assertTrue(stripped.text.contains("before"))
        assertFalse(stripped.text.contains("base64"))
    }

    @Test fun `workspace selection excludes nested media grouped`() {
        val root = temp.newFolder("ws")
        File(root, "keep.md").writeText("keep")
        File(root, "pics").mkdirs()
        File(root, "pics/a.png").writeBytes(ByteArray(100))
        File(root, "pics/b.mp4").writeBytes(ByteArray(200))
        val selection = FullBackupPolicy.selectWorkspaceFiles(root)
        assertEquals(listOf("keep.md"), selection.files.map { it.first })
        assertEquals(2, selection.totalSkipped)
        assertTrue(selection.skippedSummary()!!.contains("300 bytes"))
    }

    @Test fun `decimal cap and format`() {
        assertEquals(100_000_000L, BackupArchiveCap.MAX_BYTES)
        assertEquals("104.0 MB", BackupArchiveCap.formatBytes(104_000_000L))
        assertEquals("99.5 MB", BackupArchiveCap.formatBytes(99_500_000L))
        BackupArchiveCap.requireWithinCap(100_000_000L)
        try {
            BackupArchiveCap.requireWithinCap(100_000_001L)
            fail("one byte over the decimal cap must fail")
        } catch (expected: Exception) {
            assertTrue(expected.message!!.contains("100 MB"))
        }
    }

    @Test fun `duplicate skipped image references count once`() {
        val counter = BackupMediaPolicy.SkippedImageCounter()
        counter.add("a.jpg", 1_000)
        counter.add("a.jpg", 1_000)
        counter.add("b.jpg", 500)
        assertEquals(2, counter.count)
        assertEquals(1_500L, counter.bytes)
    }
}
