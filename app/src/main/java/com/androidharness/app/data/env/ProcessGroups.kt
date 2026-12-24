package com.androidharness.app.data.env

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shared process-group plumbing for the two shell tiers (the Shizuku user
 * service and the in-app router): identical copies lived in both classes.
 */

internal fun gobbleStream(stream: java.io.InputStream, into: StringBuffer, max: Int, onText: ((String) -> Unit)? = null) {
    try {
        val buf = CharArray(4096)
        stream.bufferedReader().use { reader ->
            while (true) {
                val n = reader.read(buf)
                if (n <= 0) break
                onText?.invoke(String(buf, 0, n))
                synchronized(into) {
                    if (into.length < max) {
                        val toAppend = minOf(n, max - into.length)
                        into.append(buf, 0, toAppend)
                    }
                }
            }
        }
    } catch (_: Exception) {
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
