package com.androidharness.app.data.env

import android.content.Context
import androidx.annotation.Keep
import com.androidharness.app.IHarnessService
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The IHarnessService implementation. Shizuku's server loads this class into
 * its own process (running as the shell uid, or root with Sui) and calls its
 * methods directly; the app never runs this code in its own process.
 *
 * Both the implicit no-arg constructor (Shizuku v12) and the Context
 * constructor (v13) are required. [Keep] stops R8 from stripping the class.
 */
@Keep
class HarnessUserService() : IHarnessService.Stub() {


    @Keep
    constructor(context: Context?) : this()

    private val pidToLog = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val pidToDir = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val pidStart = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val commandLock = Any()
    @Volatile private var acceptingCommands = true

    init {
        // PR_SET_CHILD_SUBREAPER (36) so orphaned descendants reparent to this service instead of PID 1
        runCatching {
            val method = android.system.Os::class.java.getMethod(
                "prctl",
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            )
            method.invoke(null, 36, 1L, 0L, 0L, 0L)
        }

        // Background daemon thread to continuously reap any defunct/zombie children
        Thread {
            while (true) {
                try {
                    Thread.sleep(1000)
                    reapZombies()
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "ZombieReaper"
            start()
        }
    }

    override fun spawnDetached(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        logPath: String,
    ): Int = synchronized(commandLock) {
        if (!acceptingCommands) return@synchronized -1
        try {
            val wrappedCmd = if (File("/system/bin/setsid").exists()) {
                val shBin = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "sh"
                arrayOf(
                    "/system/bin/setsid",
                    shBin,
                    "-c",
                    ToolchainPathExports.ld() + "; exec \"\$@\"",
                    "sh",
                    *cmd,
                )
            } else {
                cmd
            }
            val pb = ProcessBuilder(*wrappedCmd)
            pb.directory(dir?.let { File(it) })
            run {
                val e = pb.environment()
                if (env != null) {
                    for (entry in env) {
                        val i = entry.indexOf('=')
                        if (i > 0) e[entry.substring(0, i)] = entry.substring(i + 1)
                    }
                }
                // Non-interactive defaults even when the caller passed no
                // env (probes, installs): tty prompt openers must fail
                // fast, not hang. Caller values win.
                for ((k, v) in LinuxEnvironmentManager.NON_INTERACTIVE_ENV) e.putIfAbsent(k, v)
            }
            val log = File(logPath)
            log.parentFile?.mkdirs()
            log.createNewFile()
            val canonLog = runCatching { log.canonicalPath }.getOrDefault(logPath)
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            pb.redirectErrorStream(true)
            val p = pb.start()
            val pid = pidOf(p) ?: -1
            if (pid > 0) {
                pidToLog[pid] = canonLog
                processStart(pid)?.let { pidStart[pid] = it }
                dir?.let { pidToDir[pid] = runCatching { File(it).canonicalPath }.getOrDefault(it) }
            }
            pid
        } catch (e: Exception) {
            -1
        }
    }

    override fun isProcessAlive(pid: Int): Boolean =
        runCatching { android.system.Os.kill(pid, 0); true }.getOrDefault(false)

    override fun killProcess(pid: Int): Boolean =
        runCatching {
            // Never signal an unrelated/reused PID, even when running as root.
            val expected = pidStart[pid]
            if (android.os.Process.myUid() == 0 && expected == null) return@runCatching false
            if (expected != null && processStart(pid)?.let { it != expected } == true) return@runCatching false
            val logPath = pidToLog.remove(pid)
            pidToDir.remove(pid)
            pidStart.remove(pid)

            // Explicit stop escalates like every other kill path: SIGTERM
            // the group, children, log-fd holders and leader, bounded
            // grace for trap/cleanup handlers, SIGKILL only survivors.
            // Was SIGKILL-first, denying cleanup and risking half-applied
            // device state from a routine bg_kill.
            val associated = associatedPids(pid, logPath)
            KillEscalation.terminate(
                signalAll = { signal ->
                    runCatching { android.system.Os.kill(-pid, signal) }
                    runCatching {
                        val pkill = Runtime.getRuntime().exec(
                            arrayOf("/system/bin/pkill", "-$signal", "-P", pid.toString()))
                        pkill.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    for (targetPid in associated) signalTree(targetPid, signal)
                    runCatching { android.system.Os.kill(pid, signal) }
                },
                alive = {
                    HangGuard.groupHasLive(pid) ||
                        associated.any { HangGuard.groupHasLive(it) || processLive(it) }
                },
            )
            reapZombies()
            true
        }.getOrDefault(false)

    /** Live and not a zombie (a zombie leader must not burn the grace). */
    private fun processLive(pid: Int): Boolean = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        stat.substringAfterLast(") ").split(' ').firstOrNull() != "Z"
    }.getOrDefault(false)

    fun stopDetachedCommands(): Int = pidToLog.keys.toList().count { killProcess(it) }

    override fun killTrackedProcess(pid: Int, logPath: String): Boolean = runCatching {
        val start = processStart(pid) ?: return@runCatching false
        val canonical = File(logPath).canonicalPath
        val descriptors = File("/proc/$pid/fd").listFiles().orEmpty()
        if (descriptors.none { runCatching { android.system.Os.readlink(it.path) == canonical }.getOrDefault(false) }) return@runCatching false
        // Capture identity before adopting the recovered job; killProcess checks it again.
        pidStart[pid] = start
        pidToLog[pid] = canonical
        killProcess(pid)
    }.getOrDefault(false)

    private fun processStart(pid: Int): String? = runCatching {
        File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19]
    }.getOrNull()

    /** Descendants-by-parent and log-fd holders of [rootPid], discovered once before signalling. */
    private fun associatedPids(rootPid: Int, logPath: String?): Set<Int> {
        val proc = File("/proc")
        val pidDirs = proc.listFiles { f -> f.isDirectory && f.name.all { it.isDigit() } } ?: return emptySet()
        val matchedPids = mutableSetOf<Int>()

        for (pDir in pidDirs) {
            val p = pDir.name.toIntOrNull() ?: continue
            if (p <= 1 || p == rootPid) continue

            // 1. Check parent PID from /proc/<p>/stat
            val statFile = File(pDir, "stat")
            val statContent = runCatching { statFile.readText() }.getOrNull()
            if (statContent != null) {
                val lastParen = statContent.lastIndexOf(')')
                if (lastParen > 0 && lastParen + 2 < statContent.length) {
                    val rest = statContent.substring(lastParen + 2).trimStart()
                    val tokens = rest.split(' ')
                    if (tokens.size >= 2) {
                        val ppid = tokens[1].toIntOrNull()
                        if (ppid == rootPid) {
                            matchedPids += p
                        }
                    }
                }
            }

            // 2. Check open file descriptors in /proc/<p>/fd
            if (!logPath.isNullOrBlank()) {
                val fdDir = File(pDir, "fd")
                val fds = runCatching { fdDir.listFiles() }.getOrNull()
                if (fds != null) {
                    for (fd in fds) {
                        val link = runCatching { android.system.Os.readlink(fd.absolutePath) }.getOrNull()
                        if (link == logPath || link == "$logPath (deleted)") {
                            matchedPids += p
                            break
                        }
                    }
                }
            }
        }
        return matchedPids
    }

    /** Signal [targetPid]'s descendants, its process group, and itself, with [signal]. */
    private fun signalTree(targetPid: Int, signal: Int) {
        runCatching { signalDescendants(targetPid, signal) }
        runCatching { android.system.Os.kill(-targetPid, signal) }
        runCatching { android.system.Os.kill(targetPid, signal) }
    }

    private fun signalDescendants(rootPid: Int, signal: Int) {
        val proc = File("/proc")
        val pidDirs = proc.listFiles { f -> f.isDirectory && f.name.all { it.isDigit() } } ?: return
        val allProcs = mutableListOf<Triple<Int, Int, Pair<Int, Int>>>()
        for (dir in pidDirs) {
            val p = dir.name.toIntOrNull() ?: continue
            if (p <= 1 || p == rootPid) continue
            val statFile = File(dir, "stat")
            val statContent = runCatching { statFile.readText() }.getOrNull() ?: continue
            val lastParen = statContent.lastIndexOf(')')
            if (lastParen > 0 && lastParen + 2 < statContent.length) {
                val rest = statContent.substring(lastParen + 2).trimStart()
                val tokens = rest.split(' ')
                if (tokens.size >= 4) {
                    val ppid = tokens[1].toIntOrNull() ?: -1
                    val pgrp = tokens[2].toIntOrNull() ?: -1
                    val session = tokens[3].toIntOrNull() ?: -1
                    allProcs.add(Triple(p, ppid, Pair(pgrp, session)))
                }
            }
        }
        val toSignal = mutableSetOf<Int>()
        val targetRoots = mutableSetOf(rootPid)
        var changed = true
        while (changed) {
            changed = false
            for ((p, ppid, pgSid) in allProcs) {
                val (pgrp, session) = pgSid
                if (p !in toSignal && (ppid in targetRoots || pgrp in targetRoots || session in targetRoots)) {
                    toSignal.add(p)
                    targetRoots.add(p)
                    changed = true
                }
            }
        }
        for (child in toSignal) {
            // Explicit numeric validation: refuse to ever signal PID 0/1 or a
            // negative value, even though `toSignal` is already built solely
            // from confirmed descendants of rootPid.
            if (child <= 1) continue
            val killBin = if (File("/system/bin/kill").exists()) "/system/bin/kill" else "kill"
            runCatching {
                val k1 = Runtime.getRuntime().exec(arrayOf(killBin, "-$signal", "-$child"))
                k1.waitFor(200, TimeUnit.MILLISECONDS)
            }
            runCatching {
                val k2 = Runtime.getRuntime().exec(arrayOf(killBin, "-$signal", child.toString()))
                k2.waitFor(200, TimeUnit.MILLISECONDS)
            }
            runCatching { android.system.Os.kill(-child, signal) }
            runCatching { android.system.Os.kill(child, signal) }
        }
    }

    private val waitpidMethod by lazy {
        runCatching {
            android.system.Os::class.java.methods.firstOrNull { it.name == "waitpid" }
        }.getOrNull()
    }

    private fun reapZombies() {
        val method = waitpidMethod ?: return
        val paramTypes = method.parameterTypes
        val dummyStatus = if (paramTypes.size >= 2 && paramTypes[1] != Int::class.javaPrimitiveType) {
            runCatching { paramTypes[1].getDeclaredConstructor().newInstance() }.getOrNull()
        } else null

        val wnohang = 1 // WNOHANG constant
        while (true) {
            val res = runCatching {
                if (paramTypes.size == 3) {
                    (method.invoke(null, -1, dummyStatus, wnohang) as? Number)?.toInt() ?: 0
                } else if (paramTypes.size == 2) {
                    (method.invoke(null, -1, wnohang) as? Number)?.toInt() ?: 0
                } else 0
            }.getOrDefault(0)
            if (res <= 0) break
        }
    }

    /** java.lang.ProcessImpl keeps the pid in a private field. */
    private fun pidOf(p: Process): Int? = runCatching {
        val f = p.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        f.getInt(p)
    }.getOrNull()

    override fun destroy() {
        System.exit(0)
    }

    override fun exit() {
        destroy()
    }

    private val activeCommands = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
    // Protected by commandLock, including signalling: never interrupt a reused Binder worker.
    private val registeredCommands = mutableMapOf<String, Thread?>()

    /** Live per-command progress for diagnostics polling; see commandProgress. */
    private class CommandProgressState {
        @Volatile var pid: Int? = null
        val outputChars = java.util.concurrent.atomic.AtomicLong(0)
        val lastOutputAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    }
    private val commandProgressStates =
        java.util.concurrent.ConcurrentHashMap<String, CommandProgressState>()

    override fun registerCommand(): String = synchronized(commandLock) {
        check(acceptingCommands) { "Privileged access is paused." }
        java.util.UUID.randomUUID().toString().also { registeredCommands[it] = null }
    }

    override fun cancelCommand(id: String) { synchronized(commandLock) {
        registeredCommands.remove(id)?.interrupt()
    } }

    override fun execRegistered(id: String, cmd: Array<String>, env: Array<String>?, dir: String?, maxBytes: Int, timeoutMs: Int): String {
        synchronized(commandLock) {
            if (!registeredCommands.containsKey(id)) return "exit=-130\ntimeout=0\n$STDERR_SEPARATOR\nCancelled by user."
            registeredCommands[id] = Thread.currentThread()
        }
        val progress = CommandProgressState()
        commandProgressStates[id] = progress
        return try { execInternal(cmd, env, dir, maxBytes, timeoutMs, progress) }
        finally {
            commandProgressStates.remove(id)
            synchronized(commandLock) {
                registeredCommands.remove(id)
                Thread.interrupted()
            }
        }
    }

    override fun commandProgress(id: String): String {
        val state = commandProgressStates[id] ?: return ""
        val pid = state.pid
        return ServiceCommandProgress(
            pid = pid,
            outputBytes = state.outputChars.get(),
            lastOutputAgeMs = (System.currentTimeMillis() - state.lastOutputAt.get()).coerceAtLeast(0),
            cpuTicks = pid?.let { HangGuard.groupCpuTicks(it) },
            alive = pid?.let { runCatching { android.system.Os.kill(it, 0); true }.getOrDefault(false) },
        ).format()
    }

    override fun getUid(): Int = android.os.Process.myUid()
    override fun rootList(path: String, offset: Int): String = synchronized(commandLock) {
        check(acceptingCommands) { "Privileged access is paused." }; RootFileOperations.list(path, offset)
    }
    override fun rootRead(path: String): String = synchronized(commandLock) {
        check(acceptingCommands) { "Privileged access is paused." }; RootFileOperations.read(path)
    }
    override fun rootWrite(path: String, expectedHash: String, text: String): String = synchronized(commandLock) {
        check(acceptingCommands) { "Privileged access is paused." }; RootFileOperations.write(path, expectedHash, text)
    }
    override fun activeCommandCount(): Int = activeCommands.size
    override fun cancelActive(): Int {
        val running = synchronized(commandLock) { acceptingCommands = false; activeCommands.toList() }
        running.forEach { it.interrupt() }
        stopDetachedCommands()
        return running.size
    }
    override fun resumeCommands() { synchronized(commandLock) { acceptingCommands = true } }

    override fun exec(cmd: Array<String>, env: Array<String>?, dir: String?, maxBytes: Int, timeoutMs: Int): String =
        execInternal(cmd, env, dir, maxBytes, timeoutMs, null)

    private fun execInternal(
        cmd: Array<String>, env: Array<String>?, dir: String?, maxBytes: Int, timeoutMs: Int,
        progress: CommandProgressState?,
    ): String {
        val thread = Thread.currentThread()
        synchronized(commandLock) {
            // Readiness probes remain available while execution is paused.
            val identityProbe = cmd.contentEquals(arrayOf("/system/bin/sh", "-c", "id -u"))
            if (!acceptingCommands && !identityProbe) return "exit=-130\ntimeout=0\n$STDERR_SEPARATOR\nPrivileged access is paused."
            activeCommands.add(thread)
        }
        return try { executeTracked(cmd, env, dir, maxBytes, timeoutMs, progress) }
        catch (_: InterruptedException) { "exit=-130\ntimeout=0\n$STDERR_SEPARATOR\nCancelled by user." }
        finally { activeCommands.remove(thread); Thread.interrupted() }
    }

    private fun executeTracked(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        maxBytes: Int,
        timeoutMs: Int,
        progress: CommandProgressState? = null,
    ): String {
        val process = try {
            val wrappedCmd = if (File("/system/bin/setsid").exists()) {
                val shBin = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "sh"
                arrayOf(
                    "/system/bin/setsid",
                    shBin,
                    "-c",
                    ToolchainPathExports.ld() + "; " + ToolchainPathExports.bin() + "; exec \"\$@\"",
                    "sh",
                    *cmd,
                )
            } else {
                cmd
            }
            val pb = ProcessBuilder(*wrappedCmd)
            pb.directory(dir?.let { File(it) })
            run {
                val e = pb.environment()
                if (env != null) {
                    for (entry in env) {
                        val i = entry.indexOf('=')
                        if (i > 0) e[entry.substring(0, i)] = entry.substring(i + 1)
                    }
                }
                // Non-interactive defaults even when the caller passed no
                // env (probes, installs): tty prompt openers must fail
                // fast, not hang. Caller values win.
                for ((k, v) in LinuxEnvironmentManager.NON_INTERACTIVE_ENV) e.putIfAbsent(k, v)
            }
            pb.start()
        } catch (e: Exception) {
            return "exit=-1\ntimeout=0\nfailed to launch: ${e.message}"
        }

        progress?.pid = pidOf(process)
        val limit = maxBytes.coerceIn(1024, 512_000)
        val stdout = StringBuffer()
        val stderr = StringBuffer()
        // Close stdin immediately: a command reading stdin must get EOF,
        // not hang until the idle watchdog kills it.
        runCatching { process.outputStream.close() }
        val watchdog = HangWatchdog(timeoutMs.toLong(), { pidOf(process) })
        fun onText(stream: Int): (String) -> Unit = { text ->
            watchdog.onOutputText(text, stream)
            progress?.let {
                it.outputChars.addAndGet(text.length.toLong())
                it.lastOutputAt.set(System.currentTimeMillis())
            }
        }
        val out = Thread { gobble(process.inputStream, stdout, limit, onText(0)) }
        val err = Thread { gobble(process.errorStream, stderr, limit, onText(1)) }
        listOf(out, err).forEach { it.isDaemon = true; it.start() }

        val startedAt = System.currentTimeMillis()
        var timedOut = false
        var idleTimedOut = false
        var exit = -1
        try {
            while (true) {
                if (process.waitFor(50, TimeUnit.MILLISECONDS)) {
                    exit = process.exitValue()
                    break
                }
                if (System.currentTimeMillis() - startedAt > timeoutMs) {
                    timedOut = true
                    break
                }
                if (watchdog.hung()) {
                    timedOut = true
                    idleTimedOut = true
                    break
                }
            }
        } catch (e: InterruptedException) {
            // The compatibility transport can cancel one request without stopping
            // the service or other commands. Reuse the existing group cleanup.
            pidOf(process)?.let(::killGroup)
            process.destroyForcibly()
            runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
            reapZombies()
            throw e
        }

        val pid = pidOf(process)
        if (pid != null && pid > 0) {
            if (timedOut) {
                killGroup(pid)
                process.destroyForcibly()
                process.waitFor(200, TimeUnit.MILLISECONDS)
            } else {
                // Command finished normally: clean up any detached/orphan grandchildren in this process group
                cleanOrphanGroup(pid)
            }
        }
        reapZombies()

        out.join(300)
        err.join(300)
        reapZombies()

        return buildString {
            append("exit=").append(exit).append('\n')
            // timeout=2 is the hang watchdog: no output and no CPU progress.
            append("timeout=").append(if (idleTimedOut) 2 else if (timedOut) 1 else 0).append('\n')
            append(stdout)
            if (stdout.isNotEmpty() && !stdout.endsWith("\n")) append('\n')
            append(STDERR_SEPARATOR).append('\n')
            append(stderr)
        }
    }

    private fun gobble(stream: java.io.InputStream, into: StringBuffer, max: Int, onText: ((String) -> Unit)? = null) {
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

    /** Every kill mechanism we have, for one signal: group, session, children, leader. */
    private fun signalGroup(pid: Int, signal: Int) {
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
    private fun killGroup(pid: Int, graceMs: Long = KillEscalation.DEFAULT_GRACE_MS) {
        KillEscalation.terminate(
            graceMs = graceMs,
            signalAll = { signal -> signalGroup(pid, signal) },
            alive = { HangGuard.groupHasLive(pid) },
        )
    }

    private fun cleanOrphanGroup(pid: Int) {
        // Leader finished normally; any group member left is an orphan.
        // Shorter grace: this runs on the happy path of every command, and
        // only elapses when an orphan actually ignores TERM.
        killGroup(pid, graceMs = 500)
    }

    companion object {
        /** Marks where captured stdout ends and stderr begins in exec() results. */
        const val STDERR_SEPARATOR = "<<<HARNESS_STDERR>>>"
    }
}

/**
 * Exports for the wrapper that runs a privileged command. The deployed prefix
 * paths come from the request environment, because the service runs inside
 * Shizuku's process and cannot tell which build sent the command. A request
 * without them is a system-tools script (the UID probe, the deploy, the auth
 * sync): it must get the stock PATH, or a broken deployed copy shadows
 * /system/bin and takes `id`, `mkdir` and `tar` down with it (#189).
 */
internal object ToolchainPathExports {
    fun ld(): String =
        "if [ -n \"\${HARNESS_TMP_LIB:-}\" ]; then " +
            "export LD_LIBRARY_PATH=\"\${LD_LIBRARY_PATH:+\$LD_LIBRARY_PATH:}\$HARNESS_TMP_LIB\"; fi"

    fun bin(): String =
        "if [ -n \"\${HARNESS_TMP_BIN:-}\" ]; then export PATH=\"\$HARNESS_TMP_BIN:\$PATH\"; fi"
}
