package com.androidharness.app.data.env

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class GobbleStreamTest {
    @Test fun `overflow keeps head tail and true total`() {
        val text = "H".repeat(500) + "M".repeat(500) + "T".repeat(500)
        val into = StringBuffer()
        gobbleStream(ByteArrayInputStream(text.toByteArray()), into, max = 200)
        val out = into.toString()
        assertTrue(out.startsWith("H".repeat(100)))
        assertTrue(out.endsWith("T".repeat(100)))
        assertTrue(out.contains("of 1500 chars"))
        assertFalse(out.contains("M".repeat(50)))
    }

    @Test fun `under cap is exact`() {
        val into = StringBuffer()
        gobbleStream(ByteArrayInputStream("hello\nworld".toByteArray()), into, max = 200)
        assertEquals("hello\nworld", into.toString())
    }

    @Test fun `exact cap boundary is exact`() {
        val text = "x".repeat(200)
        val into = StringBuffer()
        gobbleStream(ByteArrayInputStream(text.toByteArray()), into, max = 200)
        assertEquals(text, into.toString())
    }
}
