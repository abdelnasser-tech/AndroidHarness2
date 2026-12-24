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

    @Test fun advancingPollCounterSurvivesPastIdleWindow() {
        // Exact device case 2026-12-23 19:49 CST: poll loop waiting on a
        // background re-apply, ~30-char line every 15s, CPU flat, total
        // timeout 600s. Killed at 180s before: 11 lines never clear the
        // 512-char bar and carry no fraction/percent form.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        watchdog.hung()
        val polls = listOf(
            "poll 1 07:46:19 PM:", "poll 2 07:46:34 PM:", "poll 3 07:46:49 PM:",
            "poll 4 07:47:04 PM:", "poll 5 07:47:19 PM:", "poll 6 07:47:34 PM:",
            "poll 7 07:47:49 PM:", "poll 8 07:48:04 PM:", "poll 9 07:48:19 PM:",
            "poll 10 07:48:34 PM:", "poll 11 07:48:50 PM:",
        )
        polls.forEachIndexed { index, line ->
            now = (index + 1) * 15_000L
            watchdog.onOutputText(line + "\n")
            assertFalse("poll ${index + 1}", watchdog.hung())
        }
        // Past the old 180s kill point, still advancing: survives.
        for (poll in 12..39) {
            now = poll * 15_000L
            watchdog.onOutputText("poll $poll 07:5${poll % 10}:00 PM:\n")
            assertFalse("poll $poll", watchdog.hung())
        }
        // Counter stops advancing: idle window runs from the last
        // advance and the guard still kills (total timeout also bounds).
        now += 180_000L
        assertTrue(watchdog.hung())
    }

    @Test fun identicalPollLineStillDies() {
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        watchdog.hung()
        for (t in 15_000L..165_000L step 15_000L) {
            now = t
            watchdog.onOutputText("poll 1 07:46:19 PM:\n")
            assertFalse("t=$t", watchdog.hung())
        }
        now = 180_000L
        watchdog.onOutputText("poll 1 07:46:19 PM:\n")
        assertTrue(watchdog.hung())
    }

    @Test fun decreasingOrRandomCounterStillDies() {
        // Decreasing poll counter: never advances, dies at the window.
        var now = 0L
        val decreasing = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        decreasing.hung()
        for (poll in 11 downTo 1) {
            now = (12 - poll) * 15_000L
            decreasing.onOutputText("poll $poll 07:48:50 PM:\n")
            assertFalse("poll $poll", decreasing.hung())
        }
        now = 180_000L
        assertTrue(decreasing.hung())

        // Random numbers: one rise resets once, the fall poisons the
        // template, a later coincidental rise does not resurrect it.
        var randomNow = 0L
        val random = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { randomNow })
        random.hung()
        randomNow = 30_000L; random.onOutputText("sample 10\n")
        randomNow = 60_000L; random.onOutputText("sample 50\n")
        assertFalse(random.hung())
        randomNow = 90_000L; random.onOutputText("sample 20\n")
        randomNow = 120_000L; random.onOutputText("sample 80\n")
        randomNow = 239_000L
        assertFalse(random.hung())
        randomNow = 240_000L
        assertTrue(random.hung())
    }

    @Test fun stepAttemptAndTimestampCountersAdvance() {
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        watchdog.hung()
        for (step in 1..12) {
            now = step * 30_000L
            watchdog.onOutputText("step $step\n")
            assertFalse("step $step", watchdog.hung())
        }
        var attemptNow = 0L
        val attempt = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { attemptNow })
        attempt.hung()
        for (n in 1..12) {
            attemptNow = n * 30_000L
            attempt.onOutputText("attempt $n: waiting for service\n")
            assertFalse("attempt $n", attempt.hung())
        }
        // Bare advancing timestamp, minute rollover included.
        var tsNow = 0L
        val ts = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { tsNow })
        ts.hung()
        val stamps = listOf("07:46:19", "07:46:49", "07:47:19", "07:47:49",
            "07:48:19", "07:48:49", "07:49:19", "07:49:49", "07:50:19")
        stamps.forEachIndexed { index, stamp ->
            tsNow = (index + 1) * 30_000L
            ts.onOutputText("$stamp still applying\n")
            assertFalse(stamp, ts.hung())
        }
    }

    @Test fun counterCompareIsNumericNotLexicographic() {
        // poll 9 -> poll 10: string order would call "10" < "9" and
        // poison the template; parsed-number order advances. Isolated
        // from the device fixture so the boundary itself is pinned.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        watchdog.hung()
        for (poll in 8..20) {
            now = (poll - 7) * 30_000L
            watchdog.onOutputText("poll $poll\n")
            assertFalse("poll $poll", watchdog.hung())
        }
        now += 180_000L
        assertTrue(watchdog.hung())
    }

    @Test fun countdownAloneDiesButCountdownPlusProgressAdvances() {
        // A decreasing countdown alone is not progress: no field
        // increases, the template poisons, the guard kills.
        var etaNow = 0L
        val eta = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { etaNow })
        eta.hung()
        for (mins in 12 downTo 7) {
            etaNow = (13 - mins) * 30_000L
            eta.onOutputText("ETA ${mins}m\n")
            assertFalse("ETA $mins", eta.hung())
        }
        etaNow = 180_000L
        assertTrue(eta.hung())

        // Countdown first, advancing counter second in the same line:
        // the increasing field carries it (first-field-only comparison
        // poisoned this shape).
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        watchdog.hung()
        for (done in 1..12) {
            now = done * 30_000L
            watchdog.onOutputText("ETA ${13 - done}m, items done $done\n")
            assertFalse("done $done", watchdog.hung())
        }
        now += 180_000L
        assertTrue(watchdog.hung())
    }

    @Test fun counterTemplateCapProtectsActiveAndEvictsPoisoned() {
        // Active counter first: 40 noise templates cannot evict it.
        var now = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { now })
        watchdog.hung()
        now = 10_000L
        watchdog.onOutputText("poll 1\n")
        for (n in 1..40) {
            watchdog.onOutputText("noise${'a' + (n % 26)}${'a' + (n / 26)} value $n\n")
        }
        for (poll in 2..8) {
            now = poll * 30_000L
            watchdog.onOutputText("poll $poll\n")
            assertFalse("poll $poll", watchdog.hung())
        }

        // Poisoned noise first: filling the cap with decreasing
        // templates must not starve a real counter appearing later;
        // a poisoned mark is evicted to make room.
        var lateNow = 0L
        val late = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { 0L }, nowMs = { lateNow })
        late.hung()
        for (n in 1..32) {
            val tag = "noise${'a' + (n % 26)}${'a' + (n / 26)}"
            late.onOutputText("$tag value 10\n")
            late.onOutputText("$tag value 5\n")
        }
        for (poll in 1..8) {
            lateNow = poll * 30_000L
            late.onOutputText("poll $poll\n")
            assertFalse("late poll $poll", late.hung())
        }
        lateNow += 180_000L
        assertTrue(late.hung())
    }

    @Test fun silentStorageIoIsProgressButFlatIoIsNot() {
        var now = 0L
        var io = 0L
        val watchdog = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { io }, nowMs = { now })
        watchdog.hung()
        // Child writes storage while stdout is silent: not hung.
        now = 170_000L
        io = 1_000_000L
        assertFalse(watchdog.hung())
        now = 340_000L
        io = 2_000_000L
        assertFalse(watchdog.hung())
        // IO goes flat: dies one idle window after the last advance.
        now = 520_000L
        assertTrue(watchdog.hung())

        // Unknown IO (other-uid group, unreadable /proc io) is not flat
        // proof either way; the guard falls back to output/CPU only.
        var unknownNow = 0L
        val unknown = HangWatchdog(600_000L, pid = { 10 }, cpuTicks = { 500L },
            ioBytes = { null }, nowMs = { unknownNow })
        unknown.hung()
        unknownNow = 180_000L
        assertTrue(unknown.hung())
    }

    @Test fun groupIoBytesSumsOnlyTheGroup() {
        val root = Files.createTempDirectory("proc").toFile()
        try {
            fun member(pid: Int, pgrp: Int, read: Long, write: Long) {
                val dir = File(root, pid.toString()).apply { mkdirs() }
                File(dir, "stat").writeText(
                    "$pid (sh) S 1 $pgrp $pgrp 0 -1 0 0 0 0 0 10 5 0 0",
                )
                File(dir, "io").writeText(
                    "rchar: 999999\nwchar: 999999\nread_bytes: $read\nwrite_bytes: $write\n",
                )
            }
            member(10, 10, 1000, 2000)
            member(11, 10, 3000, 4000)
            member(12, 99, 9000, 9000)
            assertEquals(10_000L, HangGuard.groupIoBytes(10, root))
            assertNull(HangGuard.groupIoBytes(77, root))
        } finally {
            root.deleteRecursively()
        }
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
            signalAll = { signals += it; if (it == android.system.OsConstants.SIGTERM) alive = false },
            alive = { alive },
            nowMs = { now },
            sleepMs = { now += it },
        )
        assertFalse(neededKill)
        assertEquals(listOf(android.system.OsConstants.SIGTERM), signals)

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
            listOf(android.system.OsConstants.SIGTERM, android.system.OsConstants.SIGKILL),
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
}
