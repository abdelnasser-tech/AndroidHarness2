package com.androidharness.app.data.env

import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * No-progress watchdog for shell commands. A command is hung only when it
 * produces no output AND burns no CPU for the idle window: a silent compile
 * keeps advancing CPU ticks and is never killed, while a sleep/poll loop or
 * a deadlocked process produces neither and is killed well before its total
 * timeout. The window scales with the requested total timeout, so an
 * explicitly long command gets a proportionally longer silence allowance.
 */
object HangGuard {
    /** Idle window for a command with total budget [totalMs]. */
    fun idleLimitMs(totalMs: Long): Long =
        (totalMs / 2).coerceIn(60_000L, 180_000L).coerceAtMost(totalMs.coerceAtLeast(1L))

    /**
     * Parse one /proc/<pid>/stat line into (process group, utime+stime ticks).
     * The comm field in parentheses may contain spaces and parentheses, so
     * fields are read after the last closing paren: state, ppid, pgrp, ...
     * utime is field 14 and stime field 15 overall, indexes 11 and 12 after
     * the comm.
     */
    fun parseProcStat(line: String): Pair<Int, Long>? {
        val close = line.lastIndexOf(')')
        if (close < 0) return null
        val fields = line.substring(close + 1).trim().split(Regex("\\s+"))
        if (fields.size < 13) return null
        val pgrp = fields[2].toIntOrNull() ?: return null
        val utime = fields[11].toLongOrNull() ?: return null
        val stime = fields[12].toLongOrNull() ?: return null
        return pgrp to (utime + stime)
    }

    /** True when any non-zombie process remains in group [pid]. */
    fun groupHasLive(pid: Int, procRoot: File = File("/proc")): Boolean {
        val entries = procRoot.listFiles() ?: return false
        for (entry in entries) {
            if (!entry.name.all { it.isDigit() }) continue
            val line = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val close = line.lastIndexOf(')')
            if (close < 0) continue
            val fields = line.substring(close + 1).trim().split(Regex("\\s+"))
            if (fields.size < 3) continue
            // fields[0] is state (Z = zombie: dead, awaiting reap, not live),
            // fields[2] is the process group.
            if (fields[2].toIntOrNull() == pid && fields[0] != "Z") return true
        }
        return false
    }

    /** Total CPU ticks of every process in group [pid], or null if unreadable. */
    fun groupCpuTicks(pid: Int, procRoot: File = File("/proc")): Long? {
        val entries = procRoot.listFiles() ?: return null
        var total = 0L
        var seen = false
        for (entry in entries) {
            if (!entry.name.all { it.isDigit() }) continue
            val line = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val (pgrp, ticks) = parseProcStat(line) ?: continue
            if (pgrp == pid) {
                total += ticks
                seen = true
            }
        }
        return if (seen) total else null
    }

    /**
     * Total storage-layer IO bytes (read_bytes + write_bytes from
     * /proc/<pid>/io) of every process in group [pid], or null if no
     * member's io file is readable. Page-cache hits do not count toward
     * read_bytes, so a poll loop stat-ing a file advances nothing here;
     * a child actually reading/writing storage (applying rules, copying,
     * downloading to disk) advances it even while stdout is silent.
     * Other-uid groups (Shizuku/root tiers) may deny the read: null is
     * "unknown", never "flat".
     */
    fun groupIoBytes(pid: Int, procRoot: File = File("/proc")): Long? {
        val entries = procRoot.listFiles() ?: return null
        var total = 0L
        var seen = false
        for (entry in entries) {
            if (!entry.name.all { it.isDigit() }) continue
            val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val (pgrp, _) = parseProcStat(stat) ?: continue
            if (pgrp != pid) continue
            val io = runCatching { File(entry, "io").readText() }.getOrNull() ?: continue
            var member = 0L
            var parsed = false
            for (line in io.lineSequence()) {
                val sep = line.indexOf(':')
                if (sep <= 0) continue
                val key = line.substring(0, sep)
                if (key != "read_bytes" && key != "write_bytes") continue
                val value = line.substring(sep + 1).trim().toLongOrNull() ?: continue
                member += value
                parsed = true
            }
            if (parsed) {
                total += member
                seen = true
            }
        }
        return if (seen) total else null
    }
}

/**
 * Tracks last progress (output or CPU advance) for one running command.
 * Threading model: reader threads call [onOutput]/[onOutputText] (atomics
 * plus [noveltyLock]-guarded line state); the single wait-loop thread calls
 * [hung] and the diagnostic getters. The progress/CPU/IO mark fields below
 * are written only by [hung], but they are @Volatile so a diagnostic read
 * from any other thread still sees current values instead of stale ones.
 */
class HangWatchdog(
    private val totalMs: Long,
    private val pid: () -> Int?,
    private val cpuTicks: (Int) -> Long? = { HangGuard.groupCpuTicks(it) },
    private val ioBytes: (Int) -> Long? = { HangGuard.groupIoBytes(it) },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val startedAt = nowMs()
    private val lastOutputAt = AtomicLong(startedAt)
    private val outputChars = AtomicLong(0)
    private val novelOutputChars = AtomicLong(0)
    private val noveltyLock = Any()
    private val recentLineHashes = LinkedHashSet<Int>()
    private val partialLines = HashMap<Int, StringBuilder>()
    @Volatile private var lastProgressAt = startedAt
    private val progressLineAt = AtomicLong(0L)
    private val progressMarks = HashMap<Long, Long>()
    private val counterMarks = LinkedHashMap<String, CounterMark>()

    private class CounterMark(var values: List<Long>, var poisoned: Boolean = false)
    @Volatile private var outputAtProgress = 0L
    @Volatile private var cpuAtProgress: Long? = null
    @Volatile private var cpuAtStart: Long? = null
    @Volatile private var ioAtProgress: Long? = null
    @Volatile private var lastCpuTicks: Long? = null
    @Volatile private var lastCpuProgressAt: Long? = null

    val idleLimitMs: Long = HangGuard.idleLimitMs(totalMs)

    companion object {
        /** About half a second of CPU time at the usual 100 ticks/s. */
        const val MIN_CPU_PROGRESS_TICKS = 50L

        /**
         * Output chars that must accumulate since the last progress mark
         * before output alone resets the idle window. A sleep/poll loop
         * printing one short line every 30s (42 chars on device) trickled
         * forever under any-output-resets: 512 chars takes it ~6 minutes,
         * past the 3m idle window, so it is killed as waiting, not working.
         * Real progress output (build logs, test runs) clears 512 quickly,
         * and CPU advance still proves silent work independently.
         */
        const val MIN_OUTPUT_PROGRESS_CHARS = 512L

        /** Repeated lines remembered for novelty; bounded, eldest evicted. */
        const val RECENT_LINE_WINDOW = 128

        /**
         * Advancing progress semantics in a novel line: "progress: 10/100",
         * "10/100 done", "25%". A short heartbeat carrying one of these
         * resets the idle window only while the value strictly increases
         * for the same denominator, so an identical repeated line and a
         * bare elapsed fraction ("waiting: elapsed 30/600s", no progress
         * word, percent, or done marker) still die as trickle. The
         * 512-char bar alone killed the exact heartbeat the shell tool
         * description told the model to print (~20 chars every 30s is
         * 120 chars per 180s window).
         */
        private val PROGRESS_FRACTION =
            Regex("""(?i)\bprogress\b[^0-9]{0,20}(\d{1,9})\s*/\s*(\d{1,9})""")
        private val DONE_FRACTION =
            Regex("""(?i)(\d{1,9})\s*/\s*(\d{1,9})\s+(?:done|complete|completed)\b""")
        private val PROGRESS_PERCENT = Regex("""(\d{1,3}(?:\.\d+)?)\s*%""")

        /** Distinct progress denominators tracked; bounded. */
        private const val MAX_PROGRESS_MARKS = 32

        /**
         * Storage IO bytes that must accumulate since the last progress
         * mark before IO alone resets the idle window. A child doing
         * real disk work while stdout is silent clears 16KiB quickly;
         * a sleep/poll loop advances read_bytes/write_bytes by nothing
         * (stat and page-cache reads do not count).
         */
        const val MIN_IO_PROGRESS_BYTES = 16_384L

        /**
         * Advancing-counter lines: same template (line with every digit
         * run replaced by '#'), at least one numeric field strictly
         * increasing as a parsed number (never string order: poll 9 ->
         * poll 10 advances) — "poll 11 07:48:50 PM:" after
         * "poll 10 07:48:35 PM:", "step 3", "attempt 2", a bare
         * timestamp. Device 2026-12-23: a poll loop waiting on a
         * background re-apply printed exactly that every 15s and was
         * hang-killed at 180s because ~30-char lines never clear the
         * 512-char bar and carried no fraction/percent form. The
         * counter must come from the work loop and keep changing:
         * an identical repeat never reaches here (novelty hash), a
         * line where no field increases and some field decreases
         * poisons the template for the rest of the command
         * (random/decreasing numbers are not progress), and
         * content-free "heartbeat N" / "elapsed N" lines are excluded
         * by word — elapsed time advancing proves only that time
         * passed. Any-field-increase (not first-field) lets a
         * timestamp roll over (07:48:50 -> 07:49:05, seconds decrease)
         * and a countdown-plus-progress line ("ETA 5m, done 2" ->
         * "ETA 4m, done 3") count on the advancing field, while a
         * decreasing countdown alone never resets. Fake-progress
         * evasion is bounded by the total timeout, as before.
         */
        private val COUNTER_EXCLUDED = Regex("""(?i)\b(?:heartbeat|elapsed)\b""")
        private val DIGIT_RUN = Regex("""\d+""")

        /** Distinct counter templates tracked; bounded. */
        private const val MAX_COUNTER_MARKS = 32
    }

    fun onOutput(chars: Int = 1) {
        if (chars > 0) {
            outputChars.addAndGet(chars.toLong())
            novelOutputChars.addAndGet(chars.toLong())
        }
        lastOutputAt.set(nowMs())
    }

    /**
     * Output with content: only novel lines count toward the meaningful-
     * output bar. A poll loop reprinting the identical status line every
     * 30s accumulates chars but proves nothing new is happening; hashing
     * recent completed lines (bounded window) keeps repeats from resetting
     * the idle window even once they pass 512 chars in aggregate. Lines
     * split on LF or CR (spinner/progress frames); a partial line counts
     * when it completes. [stream] separates stdout/stderr partials.
     */
    fun onOutputText(text: String, stream: Int = 0) {
        if (text.isEmpty()) return
        outputChars.addAndGet(text.length.toLong())
        lastOutputAt.set(nowMs())
        synchronized(noveltyLock) {
            val partial = partialLines.getOrPut(stream) { StringBuilder() }
            var novel = 0L
            for (ch in text) {
                if (ch == '\n' || ch == '\r') {
                    val line = partial.toString()
                    partial.setLength(0)
                    if (line.isBlank()) continue
                    val hash = line.take(512).hashCode()
                    if (recentLineHashes.add(hash)) {
                        novel += line.length + 1
                        noteProgressLine(line)
                        if (recentLineHashes.size > RECENT_LINE_WINDOW) {
                            recentLineHashes.remove(recentLineHashes.first())
                        }
                    }
                } else if (partial.length < 4096) {
                    partial.append(ch)
                }
            }
            if (novel > 0) novelOutputChars.addAndGet(novel)
        }
    }

    /** Caller holds [noveltyLock]; [line] is novel (not a recent repeat). */
    private fun noteProgressLine(line: String) {
        for (regex in listOf(PROGRESS_FRACTION, DONE_FRACTION)) {
            val match = regex.find(line) ?: continue
            val numerator = match.groupValues[1].toLongOrNull() ?: continue
            val denominator = match.groupValues[2].toLongOrNull() ?: continue
            advanceProgress(denominator, numerator)
            return
        }
        val percent = PROGRESS_PERCENT.find(line)
        if (percent != null) {
            val value = percent.groupValues[1].toDoubleOrNull()
            if (value != null && value > 0.0 && value <= 100.0) {
                advanceProgress(10_000L, kotlin.math.round(value * 100).toLong())
                return
            }
        }
        noteCounterLine(line)
    }

    /** Caller holds [noveltyLock]; [line] is novel. See [COUNTER_EXCLUDED]. */
    private fun noteCounterLine(line: String) {
        if (COUNTER_EXCLUDED.containsMatchIn(line)) return
        val values = DIGIT_RUN.findAll(line).map { it.value.toLongOrNull() }.toList()
        if (values.isEmpty() || values.any { it == null }) return
        @Suppress("UNCHECKED_CAST")
        val numbers = values as List<Long>
        val template = DIGIT_RUN.replace(line, "#").take(512)
        val mark = counterMarks[template]
        if (mark == null) {
            // First sighting is only a baseline: one line proves
            // nothing is advancing yet. At the cap, a poisoned template
            // is evicted to make room — random/decreasing noise must
            // not starve a real counter that appears later — but a
            // live (unpoisoned) mark is never evicted, so noise cannot
            // displace the active counter either.
            if (counterMarks.size >= MAX_COUNTER_MARKS) {
                val poisoned = counterMarks.entries.firstOrNull { it.value.poisoned }
                    ?: return
                counterMarks.remove(poisoned.key)
            }
            counterMarks[template] = CounterMark(numbers)
            return
        }
        if (mark.poisoned || mark.values.size != numbers.size) return
        var increased = false
        var decreased = false
        for (i in numbers.indices) {
            if (numbers[i] > mark.values[i]) increased = true
            if (numbers[i] < mark.values[i]) decreased = true
        }
        if (increased) {
            mark.values = numbers
            progressLineAt.set(nowMs())
        } else if (decreased) {
            // No field advanced and some fell: decreasing countdown or
            // random numbers, not a work-loop counter. Poisoned for
            // the rest of the command so a later coincidental rise
            // cannot resurrect it.
            mark.poisoned = true
        }
    }

    private fun advanceProgress(denominator: Long, numerator: Long) {
        if (denominator <= 0 || numerator <= 0 || numerator > denominator) return
        val previous = progressMarks[denominator]
        if (previous != null && numerator <= previous) return
        if (previous == null && progressMarks.size >= MAX_PROGRESS_MARKS) return
        progressMarks[denominator] = numerator
        progressLineAt.set(nowMs())
    }

    fun lastOutputAtMs(): Long = lastOutputAt.get()
    fun outputChars(): Long = outputChars.get()
    fun lastProgressAtMs(): Long = lastProgressAt
    /** When CPU last advanced by a meaningful amount, or null if never proven. */
    fun lastCpuProgressAtMs(): Long? = lastCpuProgressAt
    /** True once a CPU sample succeeded; false means CPU state is unknown, not flat. */
    fun cpuSampled(): Boolean = cpuAtStart != null
    /** Latest sampled group CPU ticks, or null if never sampled. */
    fun totalCpuTicks(): Long? = lastCpuTicks
    fun cpuDeltaTicks(): Long? {
        val ticks = lastCpuTicks ?: pid()?.takeIf { it > 0 }?.let(cpuTicks) ?: return null
        val baseline = cpuAtStart ?: return 0
        return (ticks - baseline).coerceAtLeast(0)
    }

    /** True when the command has made no progress for the whole idle window. */
    fun hung(): Boolean {
        val now = nowMs()
        val progressAt = progressLineAt.get()
        if (progressAt > lastProgressAt) {
            lastProgressAt = progressAt
            outputAtProgress = novelOutputChars.get()
        }
        if (novelOutputChars.get() - outputAtProgress >= MIN_OUTPUT_PROGRESS_CHARS) {
            outputAtProgress = novelOutputChars.get()
            lastProgressAt = maxOf(lastProgressAt, lastOutputAt.get())
        }
        val ticks = pid()?.takeIf { it > 0 }?.let(cpuTicks)
        if (ticks != null) {
            lastCpuTicks = ticks
            if (cpuAtStart == null) cpuAtStart = ticks
            val baseline = cpuAtProgress
            if (baseline == null) {
                cpuAtProgress = ticks
            } else if (ticks - baseline >= MIN_CPU_PROGRESS_TICKS) {
                // Meaningful CPU work since the last progress mark. A
                // sleep/poll loop wakes briefly and burns a tick or two;
                // that must not reset the watchdog forever.
                cpuAtProgress = ticks
                outputAtProgress = novelOutputChars.get()
                lastProgressAt = now
                lastCpuProgressAt = now
            }
        }
        val io = pid()?.takeIf { it > 0 }?.let(ioBytes)
        if (io != null) {
            val baseline = ioAtProgress
            if (baseline == null) {
                ioAtProgress = io
            } else if (io - baseline >= MIN_IO_PROGRESS_BYTES) {
                // Real storage work by the group (a child applying,
                // copying, downloading) while stdout stays silent.
                ioAtProgress = io
                outputAtProgress = novelOutputChars.get()
                lastProgressAt = now
            }
        }
        return now - lastProgressAt >= idleLimitMs
    }
}

/**
 * SIGTERM-then-SIGKILL escalation for a shell process group. SIGKILL-first
 * denies trap/cleanup handlers and can leave device state (network rules,
 * mounts, locks) half-applied; TERM with a bounded grace lets well-behaved
 * commands exit cleanly, and anything still live after the grace gets the
 * full KILL sequence. Polls liveness so a TERM-responsive command returns
 * in milliseconds, keeping cancel responsive; the grace only elapses for
 * a process that ignores TERM.
 */
object KillEscalation {
    const val DEFAULT_GRACE_MS = 2_000L

    /**
     * Runs [signalAll] with SIGTERM, waits up to [graceMs] for [alive] to
     * go false, then runs [signalAll] with SIGKILL if anything remains.
     * Returns true when the KILL phase was needed.
     */
    fun terminate(
        graceMs: Long = DEFAULT_GRACE_MS,
        signalAll: (Int) -> Unit,
        alive: () -> Boolean,
        nowMs: () -> Long = System::currentTimeMillis,
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    ): Boolean {
        if (!alive()) return false
        signalAll(android.system.OsConstants.SIGTERM)
        val deadline = nowMs() + graceMs
        while (nowMs() < deadline) {
            if (!alive()) return false
            sleepMs(minOf(50L, (deadline - nowMs()).coerceAtLeast(1L)))
        }
        if (!alive()) return false
        signalAll(android.system.OsConstants.SIGKILL)
        return true
    }
}
