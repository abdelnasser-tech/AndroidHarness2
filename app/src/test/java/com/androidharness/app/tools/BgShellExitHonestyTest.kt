package com.androidharness.app.tools

import com.androidharness.app.data.BgProcessEntry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BgShellExitHonestyTest {

    private fun entry(
        exitCode: Int? = null, finishedAt: Long? = null, termination: String? = null,
    ) = BgProcessEntry(
        7, "server", "/x", "log",
        exitCode = exitCode, finishedAt = finishedAt, termination = termination)

    @Test fun `single job unknown exit is not ok`() {
        // Finished with no recorded code used to coerce to exit 0.
        assertTrue(bgSingleJobFailed(
            entry(finishedAt = 100, termination = "exited"), alive = false))
        assertTrue(bgSingleJobFailed(
            entry(exitCode = 2, finishedAt = 100, termination = "exited"), alive = false))
        assertTrue(bgSingleJobFailed(
            entry(finishedAt = 100, termination = "killed"), alive = false))
        assertFalse(bgSingleJobFailed(
            entry(exitCode = 0, finishedAt = 100, termination = "exited"), alive = false))
    }

    @Test fun `single job daemon unknown is not ok, verified daemon pending is ok`() {
        // Daemon ended: launcher exit 0 is not the daemon's exit.
        assertTrue(bgSingleJobFailed(
            entry(exitCode = 0, finishedAt = 100, termination = "exited-after-daemon"),
            alive = false))
        assertTrue(bgSingleJobFailed(
            entry(termination = "daemonized-unverified"), alive = true))
        assertTrue(bgSingleJobFailed(
            entry(termination = "unverified"), alive = true))
        assertTrue(bgSingleJobFailed(
            entry(termination = "daemonized"), alive = false))
        // Verified running / freshly daemonized: exit pending, not unknown.
        assertFalse(bgSingleJobFailed(entry(), alive = true))
        assertFalse(bgSingleJobFailed(
            entry(exitCode = 0, termination = "daemonized"), alive = true))
    }

    @Test fun `remote single job failed unknown or missing is not ok`() {
        assertFalse(bgRemoteSingleJobFailed("[7] running\nlog", 7))
        assertFalse(bgRemoteSingleJobFailed("[7] exited 0\nlog", 7))
        assertFalse(bgRemoteSingleJobFailed(
            "[7] daemonized: launcher exited 0a process still holds the log", 7))
        assertTrue(bgRemoteSingleJobFailed("[7] exited 3\nlog", 7))
        assertTrue(bgRemoteSingleJobFailed("[7] exited \nlog", 7))
        assertTrue(bgRemoteSingleJobFailed(
            "[7] unknown or stopped (pid 42 not running, no exit record)", 7))
        assertTrue(bgRemoteSingleJobFailed(
            "[7] daemonized?: launcher exited 0monitor heartbeat stale", 7))
        assertTrue(bgRemoteSingleJobFailed("No remote job with id 7.", 7))
        assertTrue(bgRemoteSingleJobFailed("no status line at all", 7))
        // Log-tail text cannot spoof another job's status line.
        assertTrue(bgRemoteSingleJobFailed("[7] exited 1\n[8] exited 0", 7))
        assertFalse(bgRemoteSingleJobFailed("[waited 2s]\n[7] exited 0", 7))
    }
}
