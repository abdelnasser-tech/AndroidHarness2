package com.androidharness.app.data.env

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shared process-group plumbing for the two shell tiers (the Shizuku user
 * service and the in-app router): identical copies lived in both classes.
 */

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
    maxMs: Long = 5_000,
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
    val sig = "-$signal"
    runCatching { android.system.Os.kill(-pid, signal) }
    val killBin = if (File("/system/bin/kill").exists()) "/system/bin/kill" else "kill"
    runCatching {
        val k = Runtime.getRuntime().exec(arrayOf(killBin, sig, "-$pid"))
        k.waitFor(100, TimeUnit.MILLISECONDS)
    }
    val pkillBin = if (File("/system/bin/pkill").exists()) "/system/bin/pkill" else "pkill"
    runCatching {
        val pkillS = Runtime.getRuntime().exec(arrayOf(pkillBin, sig, "-s", pid.toString()))
        pkillS.waitFor(100, TimeUnit.MILLISECONDS)
    }
    runCatching {
        val pkillP = Runtime.getRuntime().exec(arrayOf(pkillBin, sig, "-P", pid.toString()))
        pkillP.waitFor(100, TimeUnit.MILLISECONDS)
    }
    runCatching { android.system.Os.kill(pid, signal) }
    runCatching {
        val k = Runtime.getRuntime().exec(arrayOf(killBin, sig, pid.toString()))
        k.waitFor(100, TimeUnit.MILLISECONDS)
    }
}
/**
 * SIGTERM the group, bounded grace, then SIGKILL what remains. A zombie
 * leader does not count as live (groupHasLive skips state Z), so a
 * TERM-responsive command returns immediately instead of burning the
 * whole grace waiting for a reap only the caller can do.
 */
internal fun killProcessGroup(pid: Int, graceMs: Long = KillEscalation.DEFAULT_GRACE_MS) {
    KillEscalation.terminate(
        graceMs = graceMs,
        signalAll = { signal -> signalProcessGroup(pid, signal) },
        alive = { HangGuard.groupHasLive(pid) },
    )
}
