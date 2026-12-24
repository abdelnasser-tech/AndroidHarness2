package com.androidharness.app.tools

import org.junit.Assert.*
import org.junit.Test

class ShellAccessTest {
    @Test fun `pinned Android backends never silently run over SSH`() {
        for (access in listOf("shizuku", "root")) {
            validateShellAccess(access, remote = false)
            assertTrue(runCatching { validateShellAccess(access, remote = true) }.isFailure)
        }
        validateShellAccess("auto", remote = true)
        validateShellAccess(null, remote = true)
        assertTrue(runCatching { validateShellAccess("unknown", remote = false) }.isFailure)
    }

    @Test fun `truncated shell output is loudly marked with counts`() {
        // Device (4.1-78): a truncated APPS line read as a missing
        // package. The marker must carry shown/total and forbid
        // absence claims from partial output.
        val capped = shellOutputTruncated("x".repeat(250), 100)
        assertTrue(capped.startsWith("x".repeat(100)))
        assertTrue(capped.contains("[TRUNCATED: showing 100 of 250 chars"))
        assertTrue(capped.contains("do not claim anything is absent"))
        assertTrue(capped.contains("exact count/grep"))
        assertEquals("short", shellOutputTruncated("short", 100))
        assertEquals("x".repeat(100), shellOutputTruncated("x".repeat(100), 100))
    }
}
