package com.androidharness.app.data.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedComponentStatusTest {
    private val now = 1_000L * 60 * 60 * 1000

    @Test
    fun `automatic line names versions update and last check`() {
        val text = ManagedComponentLine(
            name = "CodeGraph",
            installed = "1.6.7",
            latest = "1.7.0",
            updateAvailable = true,
            mode = ManagedComponentLine.Mode.AUTO,
            lastCheckMs = now - 2 * 60 * 60_000,
            note = "auto-update toggle on",
        ).render(now)
        assertEquals(
            "CodeGraph: installed 1.6.7, latest known 1.7.0, update available, " +
                "updates: automatic, last checked 2h ago (auto-update toggle on)",
            text,
        )
    }

    @Test
    fun `manual and converge modes are not dressed as automatic`() {
        val manual = ManagedComponentLine(
            name = "Linux toolchain", installed = "42 packages",
            mode = ManagedComponentLine.Mode.MANUAL,
        ).render(now)
        assertTrue(manual.contains("updates: manual"))
        assertFalse(manual.contains("automatic"))

        val converge = ManagedComponentLine(
            name = "GPU runtime", installed = null,
            mode = ManagedComponentLine.Mode.CONVERGE,
        ).render(now)
        assertTrue(converge.contains("not installed"))
        assertTrue(converge.contains("updates: automatic to the version this build bundles"))
    }

    @Test
    fun `unknown latest and never checked are omitted not invented`() {
        val text = ManagedComponentLine(
            name = "JADX MCP", installed = "0.9.0", latest = " ",
            mode = ManagedComponentLine.Mode.AUTO, lastCheckMs = 0, note = " ",
        ).render(now)
        assertEquals("JADX MCP: installed 0.9.0, updates: automatic", text)
    }

    @Test
    fun `ages are coarse and clock skew reads as just now`() {
        assertEquals("just now", ManagedComponentLine.age(now + 5_000, now))
        assertEquals("just now", ManagedComponentLine.age(now - 30_000, now))
        assertEquals("5m ago", ManagedComponentLine.age(now - 5 * 60_000, now))
        assertEquals("3h ago", ManagedComponentLine.age(now - 3 * 60 * 60_000, now))
        assertEquals("2d ago", ManagedComponentLine.age(now - 2 * 24 * 60 * 60_000, now))
    }
}
