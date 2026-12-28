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
        val text = "H".repeat(150) + "M".repeat(50) + "TAIL-END"
        val capped = shellOutputTruncated(text, 100)
        assertTrue(capped.startsWith("H".repeat(60)))
        assertTrue(capped.endsWith("TAIL-END"))
        assertTrue(capped.contains("[TRUNCATED: showing first 60 and last 40 of 208 chars"))
        assertTrue(capped.contains("do not claim anything is absent"))
        assertTrue(capped.contains("exact count/grep"))
        assertEquals("short", shellOutputTruncated("short", 100))
        assertEquals("x".repeat(100), shellOutputTruncated("x".repeat(100), 100))
    }

    @Test fun `sigpipe 141 with stdout from head is truncated success`() {
        // Device: dumpsys | head, 48.9s, exit 141, useful stdout,
        // reported failure. ok=true upstream keeps breaker uncounted.
        val cmd = "dumpsys package app.gyrolet.mpvrx | head -n 200"
        assertTrue(shellSigpipeTruncated(cmd, 141, "mkv paths total= 3 hits= 0", false))
        assertTrue(shellSigpipeTruncated(
            "dumpsys activity activities | grep -m 5 PlayerActivity", 141, "x", false))
        assertTrue(shellSigpipeTruncated(
            "logcat -d | grep -m5 error", 141, "x", false))
        // A real pipe after a fallback still counts.
        assertTrue(shellSigpipeTruncated(
            "dumpsys package x || dumpsys | head", 141, "x", false))
        val note = shellSigpipeNote(cmd)
        assertTrue(note.contains("SIGPIPE"))
        assertTrue(note.contains("truncated success, not a failure"))
        assertTrue(note.contains("dumpsys package <pkg>"))
        assertTrue(note.contains("48.9s"))
        assertFalse(shellSigpipeNote("seq 1000 | head").contains("dumpsys"))
    }

    @Test fun `bare or empty 141 stays failure`() {
        assertFalse(shellSigpipeTruncated("dumpsys package x", 141, "out", false))
        assertFalse(shellSigpipeTruncated("dumpsys | head", 141, "  ", false))
        assertFalse(shellSigpipeTruncated("dumpsys | head", 141, "out", true))
        assertFalse(shellSigpipeTruncated("dumpsys | head", 1, "out", false))
        assertFalse(shellSigpipeTruncated("dumpsys | grep PlayerActivity", 141, "out", false))
        assertFalse(shellSigpipeTruncated("false || head -1 file", 141, "out", false))
        assertFalse(shellSigpipeTruncated("false||head -1 file", 141, "out", false))
        assertFalse(shellSigpipeTruncated("false || grep -m1 x file", 141, "out", false))
    }

    @Test fun `timeout clamp is explained`() {
        assertTrue(shellTimeoutNote(3600)!!.contains("clamped to max 600"))
        assertTrue(shellTimeoutNote(0)!!.contains("clamped to min 1"))
        assertEquals(null, shellTimeoutNote(120))
        assertEquals(null, shellTimeoutNote(null))
    }

    @Test fun `long sleep over 60s is named for chunked sampling`() {
        assertEquals(600, longSleepSeconds("sleep 600; pidof x"))
        assertEquals(300, longSleepSeconds("sleep 5m"))
        assertEquals(120, longSleepSeconds("sleep 30; sleep 120"))
        assertEquals(null, longSleepSeconds("sleep 60"))
        assertEquals(null, longSleepSeconds("sleep 30; echo done"))
        assertEquals(null, longSleepSeconds("pidof x"))
    }

    @Test fun `capture-capped shell output does not claim an exact total`() {
        // Capture dropped everything past its own cap, so the
        // captured length is a floor, not the total.
        val capped = shellOutputTruncated("x".repeat(200_000), 100_000, capturedChars = 200_000)
        assertTrue(capped.contains("[TRUNCATED: showing first 60000 and last 40000 of at least 200000 chars"))
        assertTrue(capped.contains("middle beyond it was dropped, not saved"))
        // Trimmed below the shell cap but capture-capped: still marked.
        val trimmed = shellOutputTruncated("x".repeat(90_000), 100_000, capturedChars = 200_000)
        assertTrue(trimmed.contains("showing 90000 of at least 200000 chars"))
    }

    @Test fun `shell truncation never splits a surrogate pair`() {
        val text = "x".repeat(59) + "\uD83D\uDE42" + "y".repeat(100)
        val capped = shellOutputTruncated(text, 100)
        assertTrue(capped.startsWith("x".repeat(59) + "\n[TRUNCATED: showing first 59 and last 40 of"))
        assertFalse(capped.contains("\uD83D"))
    }

    @Test fun `capture floor trusts the truncation flag over trimmed length`() {
        // The r7 residual: capture capped, then trailing newlines
        // trimmed the captured text far under the cap, so the length
        // heuristic claimed an exact total. The flag + true total
        // must win regardless of captured length.
        assertEquals(586_182, shellCaptureFloor(true, 586_182, 90_000, 200_000))
        // Byte-capped routes report the flag without a char total:
        // the pre-trim captured length is the provable floor.
        assertEquals(60_000, shellCaptureFloor(true, null, 60_000, 200_000))
        // No flag, under cap: nothing dropped.
        assertNull(shellCaptureFloor(false, 90_000, 90_000, 200_000))
        assertNull(shellCaptureFloor(false, null, 90_000, 200_000))
        // Legacy runner without a flag: length-at-cap heuristic.
        assertEquals(200_000, shellCaptureFloor(false, null, 200_000, 200_000))
        assertEquals(200_000, shellCaptureFloor(false, null, 199_999, 200_000))
        // Absurd totals clamp instead of overflowing the marker.
        assertEquals(Int.MAX_VALUE,
            shellCaptureFloor(true, Long.MAX_VALUE, 1, 200_000))
    }
}
