package com.androidharness.app.data.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HangGuardTest {
    @Test fun idleLimitScalesWithTotalBudget() {
        assertEquals(60_000L, HangGuard.idleLimitMs(120_000L))
        assertEquals(90_000L, HangGuard.idleLimitMs(180_000L))
        assertEquals(180_000L, HangGuard.idleLimitMs(600_000L))
        assertEquals(30_000L, HangGuard.idleLimitMs(30_000L))
    }

    @Test fun parseProcStatHandlesCommWithSpacesAndParens() {
        // pid (comm) state ppid pgrp session tty tpgid flags minflt cminflt
        // majflt cmajflt utime stime ...
        val line = "4242 (my (odd) proc) S 100 4242 4242 0 -1 4194304 100 0 0 0 700 300 0 0"
        assertEquals(4242 to 1000L, HangGuard.parseProcStat(line))
        assertNull(HangGuard.parseProcStat("not a stat line"))
    }

    @Test fun groupCpuTicksSumsOnlyTheGroup() {
        val root = Files.createTempDirectory("proc").toFile()
        try {
            fun stat(pid: Int, pgrp: Int, utime: Long, stime: Long) {
                val dir = File(root, pid.toString()).apply { mkdirs() }
                File(dir, "stat").writeText(
                    "$pid (sh) S 1 $pgrp $pgrp 0 -1 0 0 0 0 0 $utime $stime 0 0",
                )
            }
            stat(10, 10, 100, 50)
            stat(11, 10, 20, 5)
            stat(12, 99, 900, 900)
            File(root, "meminfo").writeText("ignored")
            assertEquals(175L, HangGuard.groupCpuTicks(10, root))
            assertNull(HangGuard.groupCpuTicks(77, root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun silentIdleProcessIsHungAfterWindow() {
        var now = 0L
        val watchdog = HangWatchdog(120_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        assertFalse(watchdog.hung())
        now = 59_000L
        assertFalse(watchdog.hung())
        now = 60_000L
        assertTrue(watchdog.hung())
    }

    @Test fun outputResetsWatchdog() {
        var now = 0L
        val watchdog = HangWatchdog(120_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        now = 50_000L
        watchdog.onOutput(600)
        now = 109_000L
        assertFalse(watchdog.hung())
        now = 110_000L
        assertTrue(watchdog.hung())
    }

    @Test fun trickleOutputDoesNotResetWatchdog() {
        // Device pattern: sleep/poll loop printing 42 chars every 30s,
        // CPU flat. Any-output-resets let it run to the 10m total timeout;
        // meaningful-output bar kills it at the 3m idle window.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        for (t in 30_000L..150_000L step 30_000L) {
            now = t
            watchdog.onOutput(42)
            assertFalse("t=$t", watchdog.hung())
        }
        now = 180_000L
        watchdog.onOutput(42)
        assertTrue(watchdog.hung())
        // Diagnostics still see the trickle: last output is recent.
        assertEquals(180_000L, watchdog.lastOutputAtMs())
        assertEquals(252L, watchdog.outputChars())
    }

    @Test fun silentCpuWorkIsNotHungButSleepWakeupsAre() {
        var now = 0L
        var ticks = 0L
        val compile = HangWatchdog(120_000L, pid = { 10 }, cpuTicks = { ticks }, nowMs = { now })
        compile.hung()
        now = 60_000L
        ticks = 5_000L
        assertFalse(compile.hung())
        now = 119_000L
        ticks = 9_000L
        assertFalse(compile.hung())

        var sleepNow = 0L
        var sleepTicks = 0L
        val sleeper = HangWatchdog(120_000L, pid = { 10 }, cpuTicks = { sleepTicks }, nowMs = { sleepNow })
        sleeper.hung()
        sleepNow = 60_000L
        sleepTicks = 3L
        assertTrue(sleeper.hung())
    }

    @Test fun watchdogTracksOutputCharsAndCpuProgress() {
        var now = 0L
        var ticks = 1_000L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { ticks }, nowMs = { now })
        assertFalse(watchdog.cpuSampled())
        assertFalse(watchdog.hung())
        assertTrue(watchdog.cpuSampled())
        assertNull(watchdog.lastCpuProgressAtMs())
        now = 10_000L
        watchdog.onOutput(1234)
        watchdog.onOutput(766)
        assertEquals(2_000L, watchdog.outputChars())
        assertEquals(10_000L, watchdog.lastOutputAtMs())
        now = 20_000L
        ticks = 1_400L
        assertFalse(watchdog.hung())
        assertEquals(20_000L, watchdog.lastCpuProgressAtMs())
        assertEquals(400L, watchdog.cpuDeltaTicks())
        assertEquals(1_400L, watchdog.totalCpuTicks())
    }

    @Test fun serviceProgressFormatRoundTrips() {
        val progress = ServiceCommandProgress(pid = 4242, outputBytes = 8192,
            lastOutputAgeMs = 3_000, cpuTicks = 12_345, alive = true)
        assertEquals(progress, ServiceCommandProgress.parse(progress.format()))
        assertNull(ServiceCommandProgress.parse(""))
        assertNull(ServiceCommandProgress.parse(null))
        assertEquals(ServiceCommandProgress(pid = 7),
            ServiceCommandProgress.parse("pid=7;bogus"))
    }

    @Test fun repeatedIdenticalLinesDoNotCountTowardOutputBar() {
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        // Same 42-char status line every 30s: aggregate passes 512 chars
        // by ~6m, but only the first occurrence is novel.
        val line = "waiting for lock holder to release........\n"
        for (t in 30_000L..570_000L step 30_000L) {
            now = t
            watchdog.onOutputText(line)
        }
        assertTrue(watchdog.outputChars() > 512)
        assertTrue("repeated lines must not reset the idle window", watchdog.hung())
    }

    @Test fun novelLinesCountTowardOutputBar() {
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        now = 100_000L
        watchdog.onOutputText((1..20).joinToString("\n") { "compiled module number $it ok" } + "\n")
        now = 200_000L
        assertFalse(watchdog.hung())
        // Partial line split across chunks completes and counts once.
        watchdog.onOutputText("split across ")
        watchdog.onOutputText("chunks here\n", stream = 1)
        watchdog.onOutputText("split across chunks here\n", stream = 1)
        now = 270_000L
        assertFalse(watchdog.hung())
    }

    @Test fun advancingProgressHeartbeatSurvives() {
        // The exact pattern the shell description told the model to print:
        // ~20-char novel heartbeat every 30s, CPU flat (network wait).
        // 120 chars per 180s window never clears the 512-char bar, so the
        // advancing fraction itself must reset the idle window.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        for (step in 1..19) {
            now = step * 30_000L
            watchdog.onOutputText("progress: ${step * 5}/100\n")
            assertFalse("step=$step", watchdog.hung())
        }
        // Percent form, same semantics.
        var pctNow = 0L
        val pct = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { pctNow })
        pct.hung()
        for (step in 1..19) {
            pctNow = step * 30_000L
            pct.onOutputText("${step * 5}% fetched\n")
            assertFalse("pct step=$step", pct.hung())
        }
    }

    @Test fun identicalProgressLineDoesNotResetWatchdog() {
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        // First sighting counts once; the identical repeat never advances.
        for (t in 30_000L..180_000L step 30_000L) {
            now = t
            watchdog.onOutputText("progress: 10/100\n")
            assertFalse("t=$t", watchdog.hung())
        }
        now = 210_000L
        watchdog.onOutputText("progress: 10/100\n")
        assertTrue(watchdog.hung())
    }

    @Test fun elapsedFractionTrickleStillDies() {
        // Sleep/poll trickle with a varying elapsed fraction but no
        // progress semantics: novel 42-char lines, CPU flat. Must die at
        // the 3m idle window like the device case.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        for (t in 30_000L..150_000L step 30_000L) {
            now = t
            watchdog.onOutputText("waiting for lock: elapsed ${t / 1000}/600s....\n")
            assertFalse("t=$t", watchdog.hung())
        }
        now = 180_000L
        watchdog.onOutputText("waiting for lock: elapsed 180/600s....\n")
        assertTrue(watchdog.hung())
    }

    @Test fun shortNovelHeartbeatWithoutProgressStillDies() {
        // Novel but content-free heartbeat: documents that the shell
        // description's "short heartbeat alone" warning is accurate.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L }, nowMs = { now })
        watchdog.hung()
        for (step in 1..5) {
            now = step * 30_000L
            watchdog.onOutputText("heartbeat $step\n")
            assertFalse("step=$step", watchdog.hung())
        }
        now = 180_000L
        watchdog.onOutputText("heartbeat 6\n")
        assertTrue(watchdog.hung())
    }

    @Test fun groupHasLiveSkipsZombies() {
        val root = Files.createTempDirectory("proc").toFile()
        try {
            fun stat(pid: Int, state: String, pgrp: Int) {
                val dir = File(root, pid.toString()).apply { mkdirs() }
                File(dir, "stat").writeText("$pid (sh) $state 1 $pgrp $pgrp 0 -1 0 0 0 0 0 10 5 0 0")
            }
            stat(10, "Z", 10)
            assertFalse(HangGuard.groupHasLive(10, root))
            stat(11, "S", 10)
            assertTrue(HangGuard.groupHasLive(10, root))
            assertFalse(HangGuard.groupHasLive(77, root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun killEscalationTermsFirstAndKillsOnlySurvivors() {
        val signals = mutableListOf<Int>()
        var alive = true
        var now = 0L
        // TERM-responsive: dies during grace, no KILL.
        val neededKill = KillEscalation.terminate(
            graceMs = 2_000,
            signalAll = { signals += it; if (it == KillEscalation.SIGTERM) alive = false },
            alive = { alive },
            nowMs = { now },
            sleepMs = { now += it },
        )
        assertFalse(neededKill)
        assertEquals(listOf(KillEscalation.SIGTERM), signals)

        // TERM-ignoring: grace elapses, then KILL.
        signals.clear(); alive = true; now = 0L
        val neededKill2 = KillEscalation.terminate(
            graceMs = 2_000,
            signalAll = { signals += it },
            alive = { alive },
            nowMs = { now },
            sleepMs = { now += it },
        )
        assertTrue(neededKill2)
        assertEquals(
            listOf(KillEscalation.SIGTERM, KillEscalation.SIGKILL),
            signals,
        )
        assertEquals(2_000L, now)

        // Already dead: no signals at all.
        signals.clear()
        assertFalse(KillEscalation.terminate(
            signalAll = { signals += it }, alive = { false },
            nowMs = { now }, sleepMs = { now += it },
        ))
        assertTrue(signals.isEmpty())
    }

    @Test fun nonInteractiveEnvFailsPromptsFast() {
        val env = LinuxEnvironmentManager.NON_INTERACTIVE_ENV
        assertEquals("0", env["GIT_TERMINAL_PROMPT"])
        assertEquals("cat", env["PAGER"])
        assertEquals("cat", env["GIT_PAGER"])
        assertEquals("dumb", env["TERM"])
        assertTrue(env["GIT_SSH_COMMAND"]!!.contains("BatchMode=yes"))
    }

    @Test fun cpuTicksSampledSparselyButForcedAtExpiry() {
        // 50ms wait-loop polls for the full 60s idle window used to scan
        // all of /proc 1,201 times (20Hz, root 73% of a core). Sparse
        // sampling keeps the same hung verdict with about a dozen scans.
        var now = 0L
        var scans = 0
        val watchdog = HangWatchdog(120_000L, pid = { 10 },
            cpuTicks = { scans++; 500L }, nowMs = { now })
        var hung = false
        while (now <= 60_000L) {
            hung = watchdog.hung()
            now += 50L
        }
        assertTrue(hung)
        assertTrue("scans=$scans", scans in 5..20)
    }

    @Test fun silentCompileRescuedByExpirySample() {
        var now = 0L
        var ticks = 0L
        val watchdog = HangWatchdog(120_000L, pid = { 10 },
            cpuTicks = { ticks }, nowMs = { now })
        watchdog.hung()
        now = 59_000L
        ticks = 5_000L
        assertFalse(watchdog.hung())
    }

    @Test fun cpuDeltaTicksDoesNotScanWhenUnsampled() {
        var scans = 0
        val watchdog = HangWatchdog(120_000L, pid = { 10 },
            cpuTicks = { scans++; 500L }, nowMs = { 0L })
        assertNull(watchdog.cpuDeltaTicks())
        assertEquals(0, scans)
    }

    @Test fun processLiveTreatsZombieAndDeadAsDead() {
        val root = java.nio.file.Files.createTempDirectory("proc").toFile()
        listOf(10 to "Z", 11 to "X", 12 to "S").forEach { (pid, state) ->
            val dir = java.io.File(root, pid.toString()).apply { mkdirs() }
            java.io.File(dir, "stat").writeText("$pid (worker name) $state 1 $pid")
        }
        assertEquals(false, HangGuard.processLive(10, root))
        assertEquals(false, HangGuard.processLive(11, root))
        assertEquals(true, HangGuard.processLive(12, root))
        assertNull(HangGuard.processLive(99, root))
    }
}
