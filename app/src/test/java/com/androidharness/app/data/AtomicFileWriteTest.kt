package com.androidharness.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AtomicFileWriteTest {
    @Test fun `atomic write replaces and leaves no temp`() {
        val dir = Files.createTempDirectory("atomic").toFile()
        val file = File(dir, "image.png")
        AtomicFileWrite.writeBytes(file, byteArrayOf(1, 2, 3))
        AtomicFileWrite.writeBytes(file, byteArrayOf(4, 5))
        assertArrayEquals(byteArrayOf(4, 5), file.readBytes())
        assertEquals(listOf("image.png"), dir.listFiles()!!.map { it.name })
        assertTrue(file.isFile)
    }
}
