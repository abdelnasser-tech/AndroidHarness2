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
}

/**
 * Tracks last progress (output or CPU advance) for one running command.
 * Reader threads call [onOutput]; the wait loop calls [check] each poll.
 */
class HangWatchdog(
    private val totalMs: Long,
    private val pid: () -> Int?,
    private val cpuTicks: (Int) -> Long? = { HangGuard.groupCpuTicks(it) },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val startedAt = nowMs()
    private val lastOutputAt = AtomicLong(startedAt)
    private val outputChars = AtomicLong(0)
    private var lastProgressAt = startedAt
    private var outputAtProgress = 0L
    private var cpuAtProgress: Long? = null
    private var cpuAtStart: Long? = null
    private var lastCpuTicks: Long? = null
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
    }

    fun onOutput(chars: Int = 1) {
        if (chars > 0) outputChars.addAndGet(chars.toLong())
        lastOutputAt.set(nowMs())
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
        if (outputChars.get() - outputAtProgress >= MIN_OUTPUT_PROGRESS_CHARS) {
            outputAtProgress = outputChars.get()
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
                outputAtProgress = outputChars.get()
                lastProgressAt = now
                lastCpuProgressAt = now
            }
        }
        return now - lastProgressAt >= idleLimitMs
    }
}
