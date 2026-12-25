package com.androidharness.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerShellToolTest {

    @Test fun `sigpipe truncating consumer is truncated success like shell tool`() {
        val verdict = deviceOwnerShellVerdict(
            "dumpsys package com.example | head -20", 141,
            "Package [com.example] (abc):\n  versionName=1.0", "", timedOut = false)
        assertTrue(verdict.ok)
        assertTrue(verdict.notes.toString(),
            verdict.notes.any { it.contains("SIGPIPE") && it.contains("truncated success") })
        // Generic 141 explanation is suppressed, as in ShellTool.
        assertFalse(verdict.notes.any { it.contains("redirect to a file") })
        val grepMax = deviceOwnerShellVerdict(
            "dumpsys activity | grep -m 3 PlayerActivity", 141,
            "PlayerActivity", "", timedOut = false)
        assertTrue(grepMax.ok)
    }

    @Test fun `bare or empty or timed out 141 stays failure`() {
        assertFalse(deviceOwnerShellVerdict(
            "dumpsys package com.example", 141, "out", "", false).ok)
        assertFalse(deviceOwnerShellVerdict(
            "dumpsys | head", 141, "  ", "", false).ok)
        assertFalse(deviceOwnerShellVerdict(
            "dumpsys | head", 141, "out", "", true).ok)
        assertFalse(deviceOwnerShellVerdict(
            "dumpsys | grep PlayerActivity", 141, "out", "", false).ok)
        assertFalse(deviceOwnerShellVerdict(
            "false || head -1 file", 141, "out", "", false).ok)
    }

    @Test fun `no-match informational and masked chain veto are unchanged`() {
        assertTrue(deviceOwnerShellVerdict(
            "pm list packages | grep absent-xyz", 1, "", "", false).ok)
        assertTrue(deviceOwnerShellVerdict("id -u", 0, "10123", "", false).ok)
        assertFalse(deviceOwnerShellVerdict(
            "python3 gen.py; ls -l out.txt", 0, "out.txt",
            "Traceback (most recent call last):\nValueError: bad input", false).ok)
        assertFalse(deviceOwnerShellVerdict("id -u", 0, "10123", "", true).ok)
    }
}
