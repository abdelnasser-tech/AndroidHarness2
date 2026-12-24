package com.androidharness.app.data.env

import org.junit.Assert.*
import org.junit.Test

class PrivilegedCaptureTest {
    private val sep = HarnessUserService.STDERR_SEPARATOR

    @Test fun `capture line carries true totals and truncation flags`() {
        // Stdout capped at 200k with 586182 produced; the parser
        // trims trailing newlines, so captured text is far under
        // the cap — the exact shape the length heuristic missed.
        val raw = "exit=0\ntimeout=0\ncapture=586182,12\n" +
            "x".repeat(90_000) + "\n$sep\nerr-output"
        val r = parsePrivilegedResult(raw, captureCap = 200_000)
        assertEquals(0, r.exitCode)
        assertTrue(r.stdoutTruncated)
        assertFalse(r.stderrTruncated)
        assertEquals(586_182L, r.stdoutTotalChars)
        assertEquals(12L, r.stderrTotalChars)
        assertEquals("x".repeat(90_000), r.output)
        assertEquals("err-output", r.stderr)
    }

    @Test fun `uncapped capture line reports no truncation`() {
        val raw = "exit=3\ntimeout=2\ncapture=5,0\nhello\n$sep\n"
        val r = parsePrivilegedResult(raw, captureCap = 200_000)
        assertEquals(3, r.exitCode)
        assertTrue(r.timedOut)
        assertTrue(r.idleTimedOut)
        assertFalse(r.stdoutTruncated)
        assertFalse(r.stderrTruncated)
        assertEquals("hello", r.output)
        assertEquals("", r.stderr)
    }

    @Test fun `old runner without capture line still parses`() {
        // A user-service process surviving an app update emits the
        // pre-capture framing; totals stay unknown, flags unset,
        // and the caller falls back to the length heuristic.
        val raw = "exit=0\ntimeout=0\n2000\n$sep\n"
        val r = parsePrivilegedResult(raw, captureCap = 200_000)
        assertEquals(0, r.exitCode)
        assertEquals("2000", r.output)
        assertNull(r.stdoutTotalChars)
        assertFalse(r.stdoutTruncated)
        // Body that merely starts with capture-like text is output,
        // not framing, when it is not the third header line shape.
        val body = parsePrivilegedResult(
            "exit=0\ntimeout=0\ncapture=notanumber\n$sep\n", captureCap = 200_000)
        assertNull(body.stdoutTotalChars)
    }

    @Test fun `stderr leading blank lines survive framing`() {
        val raw = "exit=1\ntimeout=0\ncapture=0,4\n$sep\n\n\nerr"
        val r = parsePrivilegedResult(raw, captureCap = 200_000)
        assertEquals("", r.output)
        assertEquals("\n\nerr", r.stderr)
    }

    @Test fun `capture truncated decision needs cap for small overflows`() {
        // Dropped only 50 chars: captured text plus the gobbler
        // marker is longer than the total, so the no-cap slack
        // heuristic cannot prove it; the cap decision is exact.
        assertTrue(captureTruncated(200_050, 200_000, "x".repeat(200_090)))
        assertFalse(captureTruncated(200_050, null, "x".repeat(200_090)))
        assertTrue(captureTruncated(586_182, null, "x".repeat(90_000)))
        assertFalse(captureTruncated(null, 200_000, "x"))
        assertFalse(captureTruncated(12, 200_000, "x".repeat(12)))
    }
}
