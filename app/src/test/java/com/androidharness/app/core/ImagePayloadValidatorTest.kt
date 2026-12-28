package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.zip.CRC32

class ImagePayloadValidatorTest {
    private fun png(truncate: Boolean = false): ByteArray {
        fun chunk(type: String, data: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            fun u32(v: Int) { out.write(v ushr 24); out.write(v ushr 16); out.write(v ushr 8); out.write(v) }
            u32(data.size); val typed = type.toByteArray() + data; out.write(typed)
            val crc = CRC32(); crc.update(typed); u32(crc.value.toInt()); return out.toByteArray()
        }
        val ihdr = ByteArray(13); ihdr[3] = 1; ihdr[7] = 1; ihdr[8] = 8; ihdr[9] = 2
        val bytes = byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a) +
            chunk("IHDR", ihdr) + chunk("IEND", ByteArray(0))
        return if (truncate) bytes.dropLast(5).toByteArray() else bytes
    }
    private fun jpeg(truncate: Boolean = false): ByteArray {
        val bytes = byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte(),0xc0.toByte(),0,11,8,0,1,0,1,1,1,0x11,0,
            0xff.toByte(),0xda.toByte(),0,8,1,1,0,0,63,0,0x7f,0xff.toByte(),0xd9.toByte())
        return if (truncate) bytes.dropLast(3).toByteArray() else bytes
    }
    private fun data(bytes: ByteArray, mime: String) =
        ImageData(mime, Base64.getEncoder().encodeToString(bytes))
    @Test fun `valid png and jpeg, mime repaired`() {
        assertTrue(ImagePayloadValidator.validate(data(png(), "image/png")).valid)
        val repaired = ImagePayloadValidator.validate(data(jpeg(), "image/png"))
        assertTrue(repaired.valid); assertEquals("image/jpeg", repaired.mime); assertTrue(repaired.repairedMime)
    }
    @Test fun `truncated png and jpeg rejected`() {
        assertEquals("truncatedPng", ImagePayloadValidator.validate(data(png(true), "image/png")).reason)
        assertEquals("truncatedJpeg", ImagePayloadValidator.validate(data(jpeg(true), "image/jpeg")).reason)
    }
    @Test fun `path payload rejected and omitted with placeholder`() {
        val image = data("/storage/emulated/0/Pictures/shot.jpg".toByteArray(), "image/jpeg")
        assertEquals("pathPayload", ImagePayloadValidator.validate(image).reason)
        val message = ChatMessage(Role.USER, "look", images = listOf(ImageRef("shot.jpg", "image/jpeg", workspacePath = "Pictures/shot.jpg")), imageData = listOf(image))
        val (sanitized, diagnostics) = ImagePayloadValidator.sanitize(listOf(message))
        assertTrue(sanitized.single().imageData.isEmpty())
        assertTrue(sanitized.single().text.contains("Corrupt image omitted"))
        assertEquals(1, diagnostics.size); assertFalse(diagnostics.single().render().contains("Pictures"))
    }
}
