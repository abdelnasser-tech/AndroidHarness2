package com.androidharness.app.data.env

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shared process-group plumbing for the two shell tiers (the Shizuku user
 * service and the in-app router): identical copies lived in both classes.
 */

/**
 * Per-command shell isolation. Every foreground/background shell already
 * starts under setsid, so it owns a session and process group that Stop and
 * timeout can reap with SIGTERM then SIGKILL. The wrapper also ignores
 * SIGINT before exec: ignored dispositions survive exec, so a provider or
 * child process signalling its old session cannot interrupt the tool shell
 * itself (device incident: stopping MediaProvider SIGINTed the root shell
 * and the loop breaker then blocked recovery). Explicit Stop still works
 * because it signals the child process group with TERM/KILL, never INT.
 */
internal object ShellIsolation {
    const val IGNORE_SIGINT = "trap '' INT"

    /** Wrapper body for `setsid sh -c <body> sh <argv...>`. */
    fun wrapperBody(prefix: String = "", execCommand: String = "exec \"\$@\""): String =
        listOf(IGNORE_SIGINT, prefix.trim().trimEnd(';'), execCommand)
            .filter { it.isNotBlank() }
            .joinToString("; ")

    /** Toybox fallback has no separate argv to exec; wrap the command text.
     *  Without setsid the SIGINT ignore still applies; only the private
     *  process group is unavailable, so Stop falls back to child/leader
     *  signalling instead of -pgid. */
    fun toyboxArgv(setsid: String?, command: String): List<String> =
        listOfNotNull(setsid, "sh", "-c", "$IGNORE_SIGINT; exec sh -c \"\$@\"", "sh", command)

    /** Full argv for a wrapped command; setsid omitted only when absent. */
    fun argv(
        setsid: String?,
        shBin: String,
        prefix: String,
        command: List<String>,
        execCommand: String = "exec \"\$@\"",
    ): List<String> = listOfNotNull(setsid, shBin, "-c", wrapperBody(prefix, execCommand), "sh") + command
}

/** Live capture accounting for one gobbler thread. */
internal class GobbleState {
    /** Total chars read, including any dropped past the cap. */
    @Volatile var totalChars: Long = 0L
    /** True once output past the cap was dropped. */
    @Volatile var truncated: Boolean = false
}

/**
 * Capture up to [max] chars keeping head AND tail. Head-only capture
 * silently dropped the end of long output — exactly where build
 * errors, final counts and dumpsys summaries live (device: repeated
 * identical head blocks, tail never seen) — and the downstream
 * truncation marker then reported the capped length as the total.
 * Overflow keeps the first half, a marker with the true total, and a
 * rolling last half. The stream is always fully drained so the
 * producer never blocks or SIGPIPEs on a full pipe. [state] gets
 * live totals for joinGobblers and the capture-capped flag.
 */
internal fun gobbleStream(
    stream: java.io.InputStream,
    into: StringBuffer,
    max: Int,
    onText: ((String) -> Unit)? = null,
    state: GobbleState? = null,
) {
    val headCap = max / 2
    val tailCap = max - headCap
    val tail = StringBuilder()
    var total = 0L
    try {
        val buf = CharArray(4096)
        stream.bufferedReader().use { reader ->
            while (true) {
                val n = reader.read(buf)
                if (n <= 0) break
                onText?.invoke(String(buf, 0, n))
                total += n
                state?.let { it.totalChars += n }
                synchronized(into) {
                    if (into.length < headCap) {
                        var toAppend = minOf(n, headCap - into.length)
                        // Never leave a lone high surrogate at the
                        // head cut: it serializes differently per
                        // wire, so committed bytes would not replay
                        // identically.
                        if (toAppend < n && toAppend > 0 &&
                            buf[toAppend - 1].isHighSurrogate() &&
                            buf[toAppend].isLowSurrogate()
                        ) toAppend--
                        into.append(buf, 0, toAppend)
                        if (toAppend < n) tail.append(buf, toAppend, n - toAppend)
                    } else {
                        tail.append(buf, 0, n)
                    }
                    if (tail.length > tailCap) {
                        tail.delete(0, tail.length - tailCap)
                        // Rolling cut must not leave a lone low surrogate.
                        if (tail.isNotEmpty() && tail[0].isLowSurrogate()) tail.deleteCharAt(0)
                    }
                }
            }
        }
    } catch (_: Exception) {
    }
    if (total > max) {
        state?.truncated = true
        synchronized(into) {
            if (into.isNotEmpty() && into[into.length - 1].isHighSurrogate()) {
                into.deleteCharAt(into.length - 1)
            }
            into.append("\n[output capped: showing first $headCap and last $tailCap of $total chars; middle omitted]\n")
            into.append(tail)
        }
    } else if (tail.isNotEmpty()) {
        synchronized(into) { into.append(tail) }
    }
}

/**
 * Wait for gobbler threads to drain the pipe after process exit.
 *
 * A fixed join(300) made the captured tail scheduler-dependent:
 * under CPU pressure the gobbler could still be draining buffered
 * output when the snapshot was taken, cutting the result at an
 * arbitrary point that the truncation marker then reported as the
 * exact total. Drain while output is still arriving instead, and
 * give up only after [idleMs] with no new chars (an orphan holding
 * the pipe open silently) or [maxMs] overall (an orphan writing
 * forever). Both bounds keep the old worst case for a silent pipe.
 */
internal fun joinGobblers(
    gobblers: List<Pair<Thread, GobbleState>>,
    idleMs: Long = 300,
    maxMs: Long = 1_500,
) {
    val deadline = System.currentTimeMillis() + maxMs
    var lastTotal = gobblers.sumOf { it.second.totalChars }
    var lastGrowthAt = System.currentTimeMillis()
    while (gobblers.any { it.first.isAlive }) {
        val now = System.currentTimeMillis()
        if (now >= deadline) return
        val total = gobblers.sumOf { it.second.totalChars }
        if (total != lastTotal) {
            lastTotal = total
            lastGrowthAt = now
        } else if (now - lastGrowthAt >= idleMs) {
            return
        }
        gobblers.forEach { it.first.join(25) }
    }
}
internal fun signalProcessGroup(pid: Int, signal: Int) {
    // Primary route: one -pgid signal. The setsid wrapper makes the
    // leader pid the pgid, so this reaches the whole command tree.
    // Fallback helpers still run: Os.kill can succeed for the group
    // leader while a member in another uid/session escapes it, and
    // Stop is rare enough to afford the bounded helper sequence.
    runCatching { android.system.Os.kill(-pid, signal) }
    val sig = "-$signal"
    val killBin = if (File("/system/bin/kill").exists()) "/system/bin/kill" else "kill"
    fun boundedExec(argv: Array<String>) {
        runCatching {
            val proc = Runtime.getRuntime().exec(argv)
            // Drain both pipes so a chatty helper cannot block on a full
            // pipe and stall Stop; waits stay short and bounded.
            Thread { runCatching { proc.inputStream.readBytes() } }.apply { isDaemon = true; start() }
            Thread { runCatching { proc.errorStream.readBytes() } }.apply { isDaemon = true; start() }
            if (!proc.waitFor(500, TimeUnit.MILLISECONDS)) proc.destroyForcibly()
        }
    }
    // procps kill needs -- before a negative pgid; toybox accepts the
    // plain form. Try both, bounded either way.
    boundedExec(arrayOf(killBin, sig, "--", "-$pid"))
    boundedExec(arrayOf(killBin, sig, "-$pid"))
    val pkillBin = if (File("/system/bin/pkill").exists()) "/system/bin/pkill" else "pkill"
    boundedExec(arrayOf(pkillBin, sig, "-s", pid.toString()))
    boundedExec(arrayOf(pkillBin, sig, "-P", pid.toString()))
    runCatching { android.system.Os.kill(pid, signal) }
    boundedExec(arrayOf(killBin, sig, pid.toString()))
}
/**
 * SIGTERM the group, bounded grace, then SIGKILL what remains. A zombie
 * leader does not count as live (groupHasLive skips state Z), so a
 * TERM-responsive command returns immediately instead of burning the
 * whole grace waiting for a reap only the caller can do.
 */
data class PgidReapStatus(val pid: Int, val neededKill: Boolean, val groupLiveAfter: Boolean) {
    fun note(): String = "[pgid reap: pid=$pid needed_sigkill=$neededKill group_live_after=$groupLiveAfter]"
}
internal fun killProcessGroup(pid: Int, graceMs: Long = KillEscalation.DEFAULT_GRACE_MS): PgidReapStatus {
    val neededKill = KillEscalation.terminate(
        graceMs = graceMs.coerceIn(300L, 500L),
        signalAll = { signal -> signalProcessGroup(pid, signal) },
        alive = { HangGuard.groupHasLive(pid) },
    )
    if (neededKill) {
        // Bounded post-KILL reap check: Stop must not report done while
        // a group member is still live, and must not hang on an
        // uninterruptible (D-state) survivor either.
        val deadline = System.currentTimeMillis() + 500L
        while (HangGuard.groupHasLive(pid) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L)
        }
    }
    return PgidReapStatus(pid, neededKill, HangGuard.groupHasLive(pid))
}
