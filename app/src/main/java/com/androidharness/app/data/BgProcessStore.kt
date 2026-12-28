package com.androidharness.app.data

import android.content.Context
import com.androidharness.app.data.env.HangGuard
import com.androidharness.app.data.env.KillEscalation
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.data.env.ShizukuManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class BgProcessEntry(
    val id: Int,
    val command: String,
    val cwd: String,
    val logPath: String,
    /** Shell-uid pid for Shizuku-spawned processes; -1 for app-tier. */
    val pid: Int = -1,
    /** "APP" = child of the app process; "SHIZUKU" = inside Shizuku's server. */
    val source: String = "APP",
    val startedAt: Long = 0L,
    val exitCodePath: String? = null,
    val exitCode: Int? = null,
    val finishedAt: Long? = null,
    val termination: String? = null,
    val ownerSessionId: String? = null,
    /** Cumulative bytes dropped by app-side log rotation (monitor rotations are in the log marker). */
    val logDroppedBytes: Long = 0L,
    val logRotations: Int = 0,
)

/**
 * Registry of detached background shell processes (dev servers, watchers…),
 * persisted to a JSON file so it survives app restarts.
 *
 * When Shizuku is connected, processes are spawned inside Shizuku's server
 * process ([BgProcessEntry.source] = SHIZUKU), so they keep running even if the
 * app is killed, and are re-adopted on the next launch. Without Shizuku they
 * run as plain app children (APP), kept alive by the foreground service +
 * wakelock while the app is running.
 */
class BgProcessStore(
    private val context: Context,
    private val linuxEnv: LinuxEnvironmentManager,
    private val shizuku: ShizukuManager,
    /** App workspace root, so detached logs live under it so file tools can read them. */
    workspaceRoot: File,
    private val privilegedLiveness: suspend (Int) -> Boolean? = shizuku::probeProcessAlive,
    private val deviceAccess: com.androidharness.app.data.env.DeviceAccessManager? = null,
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val storeFile = File(context.filesDir, "bg-processes.json")
    private val entries = ConcurrentHashMap<Int, BgProcessEntry>()
    private val appProcesses = ConcurrentHashMap<Int, Process>()
    private val nextId = AtomicInteger(1)
    private val ioLock = Mutex()
    private val storageLock = Mutex()
    /** Prune/rotation events since the last bg_list; drained there so nothing is deleted silently. */
    private val maintenanceNotes = mutableListOf<String>()

    fun drainMaintenanceNotes(): List<String> = synchronized(maintenanceNotes) {
        val out = maintenanceNotes.toList(); maintenanceNotes.clear(); out
    }

    private fun noteMaintenance(line: String) = synchronized(maintenanceNotes) {
        if (maintenanceNotes.size < 50) maintenanceNotes += line
    }

    suspend fun <T> withIdleStorage(action: suspend () -> T): T = storageLock.withLock {
        check(listLocked().none { it.second }) { "Stop background processes and refresh their list before cleaning storage." }
        action()
    }

    /**
     * Bug 2 fix: unique-per-app-run token inside every log filename. Process
     * ids restart at 1 when the registry state is gone (fresh install, >24h
     * prune), which used to APPEND new output to an old session's log. The
     * token makes log names collision-free across app restarts and lets
     * bg_list flag entries that started in a previous app session.
     */
    private val bootToken: String = java.lang.Long.toString(System.currentTimeMillis(), 36)
    /** When THIS app process started; older entries began in a previous session. */
    val bootAt: Long = System.currentTimeMillis()

    /** Logs for background processes: inside the workspace, readable by both uids and all tools. */
    private val detachedLogDir: File = File(workspaceRoot, ".harness/bg").apply { mkdirs() }

    init {
        if (storeFile.exists()) {
            try {
                val loaded = json.decodeFromString<List<BgProcessEntry>>(storeFile.readText())
                // Detached processes survive app death and may run for more than a day.
                // Only a verified exit (or successful stop) can remove their reference.
                loaded.forEach { entries[it.id] = it }
                nextId.set((entries.keys.maxOrNull() ?: 0) + 1)
            } catch (e: Exception) {
                // A corrupt registry must not be silently overwritten by the
                // next persist(): quarantine it so the detached jobs it named
                // stay recoverable by hand.
                quarantineCorruptBgRegistry(storeFile, System.currentTimeMillis())
            }
        }
    }

    private suspend fun persist() {
        ioLock.withLock {
            withContext(Dispatchers.IO) {
                // Checked write: an ignored renameTo failure used to lose
                // the whole registry (and every detached job it tracked)
                // on the next app restart, with no signal anywhere.
                writeBgRegistryAtomically(
                    storeFile, json.encodeToString(entries.values.sortedBy { it.id }))
            }
        }
    }

    data class Started(val entry: BgProcessEntry, val viaShizuku: Boolean)

    /**
     * Starts [command] in [cwd]. Prefers the Shizuku-detached tier (survives
     * app death) when Shizuku is connected; otherwise an app-child process.
     * May throw when the app tier can't reach [cwd]; callers report that.
     */
    suspend fun start(command: String, cwd: File, sessionId: String? = null): Started = storageLock.withLock { startLocked(command, cwd, sessionId) }

    private suspend fun startLocked(command: String, cwd: File, sessionId: String?): Started {
        val id = nextId.getAndIncrement()
        val bgDir = File(cwd, ".harness/bg").apply { mkdirs() }
        val logName = "$id-$bootToken.log"
        val logFile = File(bgDir, logName).apply {
            runCatching { createNewFile() }
        }.let { if (it.exists() || it.canWrite()) it else File(detachedLogDir, logName).apply { createNewFile() } }
        val exitFile = File(logFile.path + ".exit")
        val monitoredCommand = backgroundCommand(command, exitFile.absolutePath, logFile.absolutePath)

        deviceAccess?.let { access ->
            return startWithAccess(access, id, command, monitoredCommand, cwd, logFile, exitFile, sessionId)
        }

        if (shizuku.isGranted()) {
            // Make sure the shell-user toolchain copy matches the package set
            // tmpProcessEnv() is built for: a copy from an older set is missing
            // the libraries that env names.
            val expected = linuxEnv.deployedTag()
            if (linuxEnv.isReady && !shizuku.isTmpPrefixDeployed(expected)) {
                linuxEnv.ensureShellDeploy(shizuku)
            }
            val toolchainDeployed = shizuku.isTmpPrefixDeployed(expected)
            val (cmd, env) = linuxEnv.privilegedArgv(
                monitoredCommand, toolchainDeployed, deviceAccess?.shizukuUid?.value)
            val pid = shizuku.spawnDetached(cmd, env, cwd.absolutePath, logFile.absolutePath)
            check(pid == null || pid > 0) { "Privileged background start failed or its result is uncertain; it was not replayed." }
            if (pid != null && pid > 0) {
                val entry = BgProcessEntry(
                    id = id, command = command, cwd = cwd.absolutePath,
                    logPath = logFile.absolutePath, pid = pid, source = "SHIZUKU", exitCodePath = exitFile.absolutePath,
                    startedAt = System.currentTimeMillis(), ownerSessionId = sessionId,
                )
                entries[id] = entry
                persist()
                return Started(entry, viaShizuku = true)
            }
            // No dispatch began; the app tier may safely be selected below.
        }

        val process = linuxEnv.backgroundShellProcessBuilder(monitoredCommand)
            .directory(cwd)
            // No stdin channel exists for a background job; an open pipe
            // would hang any command that reads stdin forever.
            .redirectInput(File("/dev/null"))
            .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            .redirectErrorStream(true)
            .start()
        appProcesses[id] = process
        val entry = BgProcessEntry(
            id = id, command = command, cwd = cwd.absolutePath,
            logPath = logFile.absolutePath, pid = -1, source = "APP", exitCodePath = exitFile.absolutePath,
            startedAt = System.currentTimeMillis(), ownerSessionId = sessionId,
        )
        entries[id] = entry
        persist()
        return Started(entry, viaShizuku = false)
    }

    /** Active jobs plus the latest 100 terminal records, persisted across app restarts. */
    private suspend fun startWithAccess(
        access: com.androidharness.app.data.env.DeviceAccessManager,
        id: Int, command: String, monitored: String, cwd: File, log: File, exit: File, sessionId: String?,
    ): Started {
        val result = access.execute(
            appWorkspace = access.pinsAppUser(cwd),
            command = command,
            normal = {
                val process = linuxEnv.backgroundShellProcessBuilder(monitored).directory(cwd)
                    .redirectInput(File("/dev/null"))
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log)).redirectErrorStream(true).start()
                appProcesses[id] = process
                com.androidharness.app.data.env.ShellRunResult(0, false, "APP", "", com.androidharness.app.data.env.ExecutionTier.APP_LINUX, null)
            },
            shizukuRun = {
                if (!shizuku.isServiceReady()) null else {
                    val tag = linuxEnv.deployedTag()
                    if (linuxEnv.isReady && !shizuku.isTmpPrefixDeployed(tag)) linuxEnv.ensureShellDeploy(shizuku)
                    val deployed = shizuku.isTmpPrefixDeployed(tag)
                    val (args, env) = linuxEnv.privilegedArgv(monitored, deployed, access.shizukuUid.value)
                    val pid = shizuku.spawnDetached(args, env, cwd.path, log.path)
                    pid?.let { com.androidharness.app.data.env.ShellRunResult(if (it > 0) 0 else -1, false, it.toString(), "Detached start failed or its result is uncertain; it was not replayed.", com.androidharness.app.data.env.ExecutionTier.PRIVILEGED, null) }
                }
            },
            rootRun = {
                val svc = access.root.service
                if (svc == null) null else {
                    val pid = runCatching { svc.spawnDetached(linuxEnv.backgroundShellProcessBuilder(monitored).command().toTypedArray(),
                        (linuxEnv.processEnv() + mapOf("HARNESS_TMP_LIB" to "${linuxEnv.prefix}/lib", "HARNESS_TMP_BIN" to "${linuxEnv.prefix}/bin"))
                            .map { "${it.key}=${it.value}" }.toTypedArray(), cwd.path, log.path) }.getOrDefault(-1)
                    com.androidharness.app.data.env.ShellRunResult(if (pid > 0) 0 else -1, false, pid.toString(), "Root task start failed or its result is uncertain; it was not replayed.", com.androidharness.app.data.env.ExecutionTier.ROOT, null)
                }
            },
        )
        check(result.exitCode == 0) { result.rawStderr.ifBlank { result.note ?: "Could not start the selected background backend." } }
        val source = when (result.tier) { com.androidharness.app.data.env.ExecutionTier.ROOT -> "ROOT"; com.androidharness.app.data.env.ExecutionTier.PRIVILEGED -> "SHIZUKU"; else -> "APP" }
        val entry = BgProcessEntry(id, command, cwd.path, log.path, result.rawOutput.toIntOrNull() ?: -1,
            source, System.currentTimeMillis(), exit.path, ownerSessionId = sessionId)
        entries[id] = entry
        persist()
        return Started(entry, source == "SHIZUKU")
    }

    private suspend fun rootLiveness(pid: Int): Boolean? = withContext(Dispatchers.IO) {
        val svc = deviceAccess?.root?.service ?: return@withContext null
        runCatching { svc.isProcessAlive(pid) }.getOrNull()
    }
    suspend fun stopPrivilegedTasks(): String {
        val candidates = entries.values.filter { it.finishedAt == null && it.source in setOf("ROOT", "SHIZUKU") }
        var stopped = 0
        candidates.forEach { if (runCatching { kill(it.id) }.getOrDefault(false)) stopped++ }
        return "Detached privileged tasks: $stopped stopped; ${candidates.size - stopped} could not be confirmed."
    }

    suspend fun list(): List<Pair<BgProcessEntry, Boolean>> = storageLock.withLock { listLocked() }

    /** Listing may show an unverified job; storage cleanup must still refuse it. */
    suspend fun listForDisplay(): List<Pair<BgProcessEntry, Boolean>> = storageLock.withLock { listLocked(allowUnverified = true) }

    private suspend fun listLocked(allowUnverified: Boolean = false): List<Pair<BgProcessEntry, Boolean>> {
        val out = mutableListOf<Pair<BgProcessEntry, Boolean>>()
        var changed = false
        entries.values.sortedBy { it.id }.forEach { e ->
            if (e.finishedAt != null) {
                out += e to false
                return@forEach
            }
            val recordedExit = e.exitCodePath?.let { runCatching { File(it).readText().trim().toIntOrNull() }.getOrNull() }
            // Self-daemonizing job: the launcher wrote its exit file and
            // died, but a double-forked child still holds the log (and
            // its port). The in-shell monitor detects the surviving fd
            // holder, keeps capping the log, and refreshes a .daemon
            // marker beside it. Reporting plain "exited" here was false
            // and made bg_kill refuse to stop the daemon.
            val logFile = logFileFor(e)
            val daemonMarker = File(logFile.path + ".daemon")
            val markerAgeMs = if (daemonMarker.exists())
                System.currentTimeMillis() - daemonMarker.lastModified() else null
            val markerFresh = markerAgeMs != null && markerAgeMs <= BG_DAEMON_MARKER_FRESH_MS
            val appHandle = if (e.source == "APP") appProcesses[e.id] else null
            // Same-uid fd holders are directly verifiable for APP jobs;
            // a fresh marker alone must not resurrect a job whose
            // holders a direct scan just proved gone.
            val appHolders = e.source == "APP" &&
                (recordedExit != null || daemonMarker.exists() || appHandle?.isAlive != true) &&
                pidsWithFd(logFile).isNotEmpty()
            val daemonState = when {
                e.source == "APP" -> when {
                    appHolders && !(appHandle?.isAlive == true && recordedExit == null && !daemonMarker.exists()) -> "daemonized"
                    else -> null
                }
                markerFresh -> "daemonized"
                daemonMarker.exists() -> "daemonized-unverified"
                else -> null
            }
            if (daemonState != null) {
                val daemonized = e.copy(
                    exitCode = recordedExit ?: e.exitCode,
                    finishedAt = null, termination = daemonState)
                if (daemonized != e) { entries[e.id] = daemonized; changed = true }
                out += daemonized to true
                return@forEach
            }
            val observed = when (e.source) {
                "ROOT" -> if (recordedExit != null) false else rootLiveness(e.pid)
                "SHIZUKU" -> if (recordedExit != null) false else privilegedLiveness(e.pid)
                else -> when {
                    appHandle != null -> appHandle.isAlive
                    recordedExit != null -> false
                    // Previous app session: no Process handle survives,
                    // but an app-uid child can outlive the app as an
                    // orphan still holding its log (and its port).
                    // Same-uid fd holders are the reachable truth
                    // (handled as daemonized above when present).
                    else -> false
                }
            }
            if (observed == null) {
                check(allowUnverified) { "Cannot verify a ${e.source.lowercase()} background process. Reconnect it before cleaning storage." }
                out += e.copy(termination = "unverified") to true
            } else if (observed) {
                out += e to true
            } else {
                val code = recordedExit ?: appProcesses[e.id]?.let { runCatching { it.exitValue() }.getOrNull() }
                val wasDaemonized = e.termination?.startsWith("daemonized") == true
                if (wasDaemonized) noteMaintenance(
                    "[job ${e.id}: daemonized process no longer holds its log; " +
                        "launcher exit ${code?.toString() ?: "unknown"}, daemon exit unknown]")
                // Verified no holders (APP) or no marker (privileged):
                // a leftover marker must not resurrect the job.
                if (e.source == "APP") runCatching { daemonMarker.delete() }
                val finished = e.copy(exitCode = code, finishedAt = System.currentTimeMillis(),
                    termination = if (wasDaemonized) "exited-after-daemon" else "exited")
                entries[e.id] = finished
                appProcesses.remove(e.id)
                out += finished to false
                changed = true
            }
        }
        // Retention: newest 100 terminal records and nothing finished
        // over 30 days ago. Unverified/running rows are never pruned:
        // their liveness is unknown, so deleting the row could orphan
        // a live process holding a port.
        val now = System.currentTimeMillis()
        val terminal = out.filter { !it.second && it.first.finishedAt != null }
            .sortedByDescending { it.first.finishedAt }
        val expired = (terminal.drop(BG_TERMINAL_RETAINED).map { it.first.id } +
            terminal.filter { (it.first.finishedAt ?: now) < now - BG_TERMINAL_RETENTION_MS }
                .map { it.first.id }).toSet()
        if (expired.isNotEmpty()) {
            // Pruning only the registry row leaked the log and exit files
            // forever. Only files this store created under .harness/bg go.
            var logsDeleted = 0
            out.filter { it.first.id in expired }.forEach { (entry, _) ->
                val log = logFileFor(entry)
                if (log.path.contains("/.harness/bg/")) {
                    if (runCatching { log.delete() }.getOrDefault(false)) logsDeleted++
                    runCatching { File(log.path + ".exit").delete() }
                    runCatching { File(log.path + ".rot").delete() }
                    runCatching { File(log.path + ".rot.2").delete() }
                    runCatching { File(log.path + ".daemon").delete() }
                }
                entry.exitCodePath?.takeIf { it.contains("/.harness/bg/") }
                    ?.let { runCatching { File(it).delete() } }
            }
            expired.forEach(entries::remove)
            changed = true
            noteMaintenance("[pruned ${expired.size} finished background job record(s) " +
                "(ids ${expired.sorted().joinToString(",")}; newest $BG_TERMINAL_RETAINED and " +
                "30 days retained), deleted $logsDeleted log file(s)]")
        }
        // Rotate retained finished logs over the cap (legacy jobs with no
        // in-shell monitor, or monitor overshoot). Running jobs rotate via
        // their monitor; rotating here too would race it. A log written in
        // the last 5s may still have a writer/monitor mid-rotation.
        out.filter { !it.second && it.first.id !in expired }.forEach { (entry, _) ->
            val log = logFileFor(entry)
            if (log.path.contains("/.harness/bg/") && log.length() > BG_LOG_CAP_BYTES &&
                now - log.lastModified() > 5_000L) {
                val rotation = runCatching { rotateBgLogIfNeeded(log) }.getOrNull()
                if (rotation != null) {
                    entries[entry.id] = entry.copy(
                        logDroppedBytes = rotation.droppedTotalBytes,
                        logRotations = entry.logRotations + 1)
                    changed = true
                    noteMaintenance("[rotated log of finished job ${entry.id}: dropped " +
                        "${rotation.droppedThisTimeBytes} bytes from the middle, " +
                        "${rotation.droppedTotalBytes} total; head+tail kept in ${log.path}]")
                } else {
                    noteMaintenance("[log of finished job ${entry.id} is ${log.length()} bytes, " +
                        "over the $BG_LOG_CAP_BYTES-byte cap, and rotation failed; left as-is]")
                }
            }
        }
        // Quarantined corrupt registries and orphaned logs past retention.
        pruneQuarantinedBgRegistries(storeFile.parentFile, now).forEach { noteMaintenance(it) }
        val referenced = entries.values.map { runCatching { logFileFor(it).canonicalPath }
            .getOrDefault(logFileFor(it).absolutePath) }.toSet()
        val orphanDirs = (listOf(detachedLogDir) + entries.values.mapNotNull {
            logFileFor(it).parentFile }).distinctBy { it.absolutePath }
        orphanDirs.forEach { dir ->
            pruneOrphanedBgLogs(dir, referenced, now).forEach { noteMaintenance(it) }
        }
        if (changed) persist()
        return out.filterNot { it.first.id in expired }
            .map { (entry, alive) -> (entries[entry.id] ?: entry) to alive }
    }

    fun get(id: Int): BgProcessEntry? = entries[id]

    /** Stops every background process launched through Harness. */
    suspend fun killAll(): Int {
        val ids = entries.values.filter { it.finishedAt == null }.map { it.id }
        var killed = 0
        for (id in ids) {
            if (runCatching { kill(id) }.getOrDefault(false)) killed++
        }
        return killed
    }

    suspend fun kill(id: Int): Boolean = storageLock.withLock { killLocked(id) }

    private suspend fun killLocked(id: Int): Boolean {
        val e = entries[id] ?: return false
        if (e.finishedAt != null) return false
        if (e.source == "SHIZUKU" && privilegedLiveness(e.pid) == null) return false
        if (e.source == "ROOT" && rootLiveness(e.pid) == null) return false
        val logFile = logFileFor(e)
        // Daemonized: launcher pid is already dead, so wrapper liveness
        // proves nothing about the daemon. The privileged service kills
        // by log-fd holders in that case and its result is the truth;
        // ignoring it reported "killed" while the daemon kept its port.
        val daemonized = e.termination?.startsWith("daemonized") == true ||
            File(logFile.path + ".daemon").exists()
        val ok = when (e.source) {
            "ROOT" -> {
                val result = runCatching {
                    deviceAccess?.root?.service?.killTrackedProcess(e.pid, logFile.absolutePath)
                }.getOrNull() == true
                rootLiveness(e.pid) == false && (!daemonized || result)
            }
            "SHIZUKU" -> {
                val result = shizuku.killProcess(e.pid, logFile.absolutePath)
                // Service already escalated TERM->grace->KILL; any fd
                // holder still reachable from the app uid is a survivor.
                signalPidsWithFd(logFile, KillEscalation.SIGKILL)
                privilegedLiveness(e.pid) == false && (!daemonized || result)
            }
            else -> {
                val p = appProcesses[id]
                if (p != null) {
                    val pid = runCatching {
                        val field = p.javaClass.getDeclaredField("pid")
                        field.isAccessible = true
                        field.getInt(p)
                    }.getOrNull()
                    // Explicit stop escalates: SIGTERM group/children/fd
                    // holders/leader, bounded grace, SIGKILL survivors.
                    // Was SIGKILL-first plus destroyForcibly.
                    // A daemonized child escapes the wrapper's process
                    // group; only its log fd betrays it. Include fd
                    // holders in the alive check (throttled: a /proc
                    // scan every 50ms escalation tick is waste) or a
                    // TERM-ignoring daemon never reaches SIGKILL.
                    var fdCheckAt = 0L
                    var fdAlive = false
                    fun holdersAlive(): Boolean {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - fdCheckAt >= 250L) {
                            fdCheckAt = nowMs
                            fdAlive = pidsWithFd(logFile).isNotEmpty()
                        }
                        return fdAlive
                    }
                    KillEscalation.terminate(
                        signalAll = { signal ->
                            if (pid != null && pid > 0) {
                                runCatching { android.system.Os.kill(-pid, signal) }
                                runCatching {
                                    val pkill = Runtime.getRuntime().exec(
                                        arrayOf("/system/bin/pkill", "-$signal", "-P", pid.toString()))
                                    Thread { runCatching { pkill.inputStream.readBytes() } }
                                        .apply { isDaemon = true; start() }
                                    Thread { runCatching { pkill.errorStream.readBytes() } }
                                        .apply { isDaemon = true; start() }
                                    if (!pkill.waitFor(100, TimeUnit.MILLISECONDS)) {
                                        pkill.destroyForcibly()
                                    }
                                }
                                runCatching { android.system.Os.kill(pid, signal) }
                            }
                            signalPidsWithFd(logFile, signal)
                            if (signal == KillEscalation.SIGKILL) p.destroyForcibly()
                            else p.destroy()
                        },
                        alive = {
                            p.isAlive || (pid != null && pid > 0 && HangGuard.groupHasLive(pid)) ||
                                holdersAlive()
                        },
                    )
                    p.waitFor(2, TimeUnit.SECONDS)
                    !p.isAlive && pidsWithFd(logFile).isEmpty()
                } else {
                    // No local Process handle (previous app session): the
                    // fd holders are all we can reach; same escalation.
                    KillEscalation.terminate(
                        signalAll = { signal -> signalPidsWithFd(logFile, signal) },
                        alive = { pidsWithFd(logFile).isNotEmpty() },
                    )
                    // Report what is actually left, not assumed success:
                    // a survivor still holds its port.
                    pidsWithFd(logFile).isEmpty()
                }
            }
        }
        if (!ok) return false
        // Prefer the real status: local Process, else the monitor's exit
        // file (written when the wrapper shell survives long enough).
        // TERM-responsive stops now exit 128+15, not always 128+9, so an
        // unrecorded privileged stop is unknown rather than assumed 137.
        // For a daemonized job the exit file holds the launcher's code,
        // not the daemon's; reporting it as the killed job's exit code
        // would be false. Daemon exit stays unknown.
        val exitCode = if (daemonized) null
            else appProcesses[id]?.let { runCatching { it.exitValue() }.getOrNull() }
                ?: e.exitCodePath?.let { runCatching { File(it).readText().trim().toIntOrNull() }.getOrNull() }
        runCatching { File(logFile.path + ".daemon").delete() }
        appProcesses.remove(id)
        entries[id] = e.copy(finishedAt = System.currentTimeMillis(), exitCode = exitCode, termination = "killed")
        persist()
        return ok
    }

    /** Resolves an entry's log file across the layouts older builds wrote. */
    fun logFileFor(entry: BgProcessEntry): File =
        File(entry.cwd, entry.logPath).takeIf { it.exists() }
            ?: File(entry.logPath).let { if (it.isAbsolute) it else File(detachedLogDir.parentFile, entry.logPath) }

    fun tail(entry: BgProcessEntry, chars: Int = 2_000): String {
        if (chars <= 0) return ""
        val f = logFileFor(entry)
        if (!f.exists()) return ""
        // Seek the last bytes instead of reading a multi-MB log whole
        // on every poll. 4 bytes per char covers UTF-8 worst case;
        // heartbeat filtering may shrink it further, never grow it.
        val want = (chars.toLong() * 4 + 4096).coerceAtMost(f.length())
        val seek = f.length() - want
        val raw = java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(seek)
            val buf = ByteArray(want.toInt())
            raf.readFully(buf)
            String(buf, Charsets.UTF_8)
        }
        // Seeking can land mid-character: drop the replacement chars that
        // decoding the partial sequence produced at the head.
        val text = if (seek > 0) raw.dropWhile { it == '\uFFFD' } else raw
        return bgLogTailText(text, chars, headTruncated = seek > 0)
    }

    /** Rotation marker from the log's first line, if it was ever rotated. */
    fun logRotationNotice(entry: BgProcessEntry): String? = runCatching {
        val f = logFileFor(entry)
        if (!f.exists()) null else java.io.RandomAccessFile(f, "r").use { raf ->
            val buf = ByteArray(minOf(512L, raf.length()).toInt())
            raf.readFully(buf)
            bgLogRotationNotice(String(buf, Charsets.UTF_8).lineSequence().firstOrNull().orEmpty())
        }
    }.getOrNull()

    /** True while the in-shell monitor is refreshing the daemon marker. */
    fun daemonMonitorFresh(entry: BgProcessEntry): Boolean {
        val marker = File(logFileFor(entry).path + ".daemon")
        return marker.exists() &&
            System.currentTimeMillis() - marker.lastModified() <= BG_DAEMON_MARKER_FRESH_MS
    }

    /** Pids holding [logFile] open (same-uid visible only). */
    private fun pidsWithFd(logFile: File): List<Int> {
        if (!logFile.exists()) return emptyList()
        val canonTarget = runCatching { logFile.canonicalPath }.getOrDefault(logFile.absolutePath)
        val proc = File("/proc")
        val pidDirs = proc.listFiles { f -> f.isDirectory && f.name.all { it.isDigit() } } ?: return emptyList()
        val out = mutableListOf<Int>()
        for (dir in pidDirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            // Never signal ourselves: the app can momentarily hold the log
            // open (a concurrent bg_list tail), and signalPidsWithFd kills
            // the holder's whole process group.
            if (pid <= 1 || pid == android.os.Process.myPid()) continue
            val fds = runCatching { File(dir, "fd").listFiles() }.getOrNull() ?: continue
            for (fd in fds) {
                val link = runCatching { android.system.Os.readlink(fd.absolutePath) }.getOrNull()
                if (link == canonTarget || link == logFile.absolutePath) {
                    out += pid
                    break
                }
            }
        }
        return out
    }

    private fun signalPidsWithFd(logFile: File, signal: Int) {
        for (pid in pidsWithFd(logFile)) {
            runCatching { android.system.Os.kill(-pid, signal) }
            runCatching { android.system.Os.kill(pid, signal) }
        }
    }
}

internal fun bgShellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

/**
 * Per-job log cap. bg_list shows at most 20000 chars of one log and a
 * 24000-char aggregate, so the file only needs enough for grep/file
 * inspection: 1 MiB trigger, rotated down to 512 KiB (128 KiB head for
 * the startup banner/port, the rest tail for recent output), which
 * also bounds 100 retained terminal logs to ~100 MiB worst case.
 */
internal const val BG_LOG_CAP_BYTES = 1_048_576L
internal const val BG_LOG_KEEP_BYTES = 524_288L
internal const val BG_LOG_HEAD_BYTES = 131_072L
internal const val BG_LOG_ROTATE_POLL_SECONDS = 15
/** Monitor refreshes the .daemon marker at least every 5s; 90s = dead monitor. */
internal const val BG_DAEMON_MARKER_FRESH_MS = 90_000L
internal const val BG_TERMINAL_RETAINED = 100
internal const val BG_TERMINAL_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
internal const val BG_QUARANTINE_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
internal const val BG_ORPHAN_LOG_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

internal fun bgLogRotationMarker(droppedTotalBytes: Long, capBytes: Long): String =
    "[log rotated: dropped $droppedTotalBytes bytes from the middle; kept head+tail, " +
        "cap $capBytes bytes - do not claim anything is absent from this log]"

private val BG_LOG_ROTATION_MARKER =
    Regex("""^\[log rotated: dropped (\d+) bytes from the middle;.*]$""")

/** The marker line itself when [firstLine] is one, else null. */
internal fun bgLogRotationNotice(firstLine: String): String? =
    firstLine.trim().takeIf { BG_LOG_ROTATION_MARKER.matches(it) }

internal fun bgLogDroppedBytes(firstLine: String): Long =
    BG_LOG_ROTATION_MARKER.matchEntire(firstLine.trim())?.groupValues?.get(1)?.toLongOrNull() ?: 0L

data class BgLogRotation(
    val droppedThisTimeBytes: Long,
    val droppedTotalBytes: Long,
    val newSizeBytes: Long,
)

/**
 * Rotate [file] in place to marker + head + tail when over [capBytes].
 * In place (same inode) because writers hold the log open O_APPEND and
 * keep appending at the new EOF; renaming would strand them on the old
 * inode and the visible log would falsely look empty. Bytes written
 * during the rewrite window can be lost; the marker's absence warning
 * covers that. Returns null when under the cap.
 */
internal fun rotateBgLogIfNeeded(
    file: File,
    capBytes: Long = BG_LOG_CAP_BYTES,
    keepBytes: Long = BG_LOG_KEEP_BYTES,
    headBytes: Long = BG_LOG_HEAD_BYTES,
): BgLogRotation? {
    require(keepBytes in 1 until capBytes && headBytes in 1 until keepBytes)
    val size = file.length()
    if (size <= capBytes) return null
    val tailBytes = keepBytes - headBytes
    var head: ByteArray
    var tail: ByteArray
    java.io.RandomAccessFile(file, "r").use { raf ->
        head = ByteArray(headBytes.toInt()).also { raf.readFully(it) }
        raf.seek(size - tailBytes)
        tail = ByteArray(tailBytes.toInt()).also { raf.readFully(it) }
    }
    // Prefer whole lines at both cuts when a newline is nearby.
    val headCut = head.lastIndexOf('\n'.code.toByte())
    if (headCut > head.size / 2) head = head.copyOf(headCut + 1)
    val tailCut = tail.indexOf('\n'.code.toByte())
    if (tailCut in 0 until tail.size / 2) tail = tail.copyOfRange(tailCut + 1, tail.size)
    val middle = "\n[log rotated: middle dropped]\n".toByteArray(Charsets.UTF_8)
    val prevDropped = bgLogDroppedBytes(
        String(head, Charsets.UTF_8).lineSequence().firstOrNull().orEmpty())
    val droppedThisTime = size - (head.size + middle.size + tail.size)
    val marker = (bgLogRotationMarker(prevDropped + droppedThisTime, capBytes) + "\n")
        .toByteArray(Charsets.UTF_8)
    java.io.RandomAccessFile(file, "rw").use { raf ->
        raf.seek(0)
        raf.write(marker); raf.write(head); raf.write(middle); raf.write(tail)
        raf.setLength((marker.size + head.size + middle.size + tail.size).toLong())
    }
    return BgLogRotation(droppedThisTime, prevDropped + droppedThisTime, file.length())
}

/**
 * POSIX sh helpers for the in-shell monitor, shared by local jobs and
 * the SSH list script so both tiers cap identically. Written for
 * Android's mksh + toybox (and dash/bash/busybox on SSH hosts): no
 * bashisms, no `local`, no arrays, integer-only sleep, and every
 * external command is either probed with `command -v` or its failure
 * aborts the rotation BEFORE the log is truncated. That last point
 * matters: `missing-cmd > log` truncates the log before the shell
 * reports the missing command, so an unguarded final `cat > log` on a
 * toybox build without cat would destroy the log it meant to cap.
 * Size comes from stat (toybox/GNU -c %s, BSD -f %z) with wc as the
 * fallback, so a poll need not read the whole log where wc lacks an
 * fstat shortcut. The previous dropped-bytes total is parsed with
 * pure shell instead of sed, and `tr -d ' '` replaces `tr -d ' \t'`
 * (whether toybox tr expands \t is build-dependent; wc pads with
 * spaces, never tabs, when reading stdin).
 * Requires an O_APPEND writer (local appendTo, SSH >>) for the same
 * inode reason as [rotateBgLogIfNeeded]. Sets _hbg_sz to the log size
 * it last saw (post-rotation size after a successful rotation) so the
 * monitor can adapt its poll interval.
 */
internal fun bgLogRotateShellFunction(
    capBytes: Long = BG_LOG_CAP_BYTES,
    keepBytes: Long = BG_LOG_KEEP_BYTES,
    headBytes: Long = BG_LOG_HEAD_BYTES,
): String {
    val tailBytes = keepBytes - headBytes
    return "harness_bg_size() { _s=\$(stat -c %s \"\$1\" 2>/dev/null); " +
        "case \"\$_s\" in ''|*[!0-9]*) _s=\$(stat -f %z \"\$1\" 2>/dev/null);; esac; " +
        "case \"\$_s\" in ''|*[!0-9]*) _s=\$(wc -c < \"\$1\" 2>/dev/null | tr -d ' ');; esac; " +
        "case \"\$_s\" in ''|*[!0-9]*) _s='';; esac; printf '%s' \"\$_s\"; }\n" +
        "harness_bg_rotate() { _log=\"\$1\"; _hbg_sz=0; " +
        "_sz=\$(harness_bg_size \"\$_log\"); " +
        "case \"\$_sz\" in ''|*[!0-9]*) return 1;; esac; _hbg_sz=\$_sz; " +
        "[ \"\$_sz\" -gt $capBytes ] || return 0; " +
        "for _c in head tail cat rm; do command -v \"\$_c\" >/dev/null 2>&1 || return 1; done; " +
        "_prev=0; _first=''; IFS= read -r _first < \"\$_log\" 2>/dev/null; " +
        "case \"\$_first\" in '[log rotated: dropped '*) " +
        "_rest=\${_first#'[log rotated: dropped '}; _prev=\${_rest%% *}; " +
        "case \"\$_prev\" in ''|*[!0-9]*) _prev=0;; esac;; esac; " +
        "_tmp=\"\$_log.rot\"; " +
        "head -c $headBytes \"\$_log\" > \"\$_tmp\" 2>/dev/null && " +
        "printf '\\n[log rotated: middle dropped]\\n' >> \"\$_tmp\" && " +
        "tail -c $tailBytes \"\$_log\" >> \"\$_tmp\" 2>/dev/null || " +
        "{ rm -f \"\$_tmp\"; return 1; }; " +
        "_new=\$(harness_bg_size \"\$_tmp\"); " +
        "case \"\$_new\" in ''|*[!0-9]*) rm -f \"\$_tmp\"; return 1;; esac; " +
        "_dropped=\$((_prev + _sz - _new)); " +
        "{ printf '[log rotated: dropped %s bytes from the middle; kept head+tail, cap %s bytes - do not claim anything is absent from this log]\\n' \"\$_dropped\" $capBytes; " +
        "cat \"\$_tmp\"; } > \"\$_tmp.2\" 2>/dev/null && cat \"\$_tmp.2\" > \"\$_log\" 2>/dev/null; " +
        "_rc=\$?; rm -f \"\$_tmp\" \"\$_tmp.2\"; " +
        "[ \$_rc -eq 0 ] && _hbg_sz=\$_new; return \$_rc; }"
}

/**
 * True when some process holds "$1" open, via /proc fd symlinks. The
 * monitor runs as the job's own uid (app, shell, or root), so the
 * daemon's fd is visible to it even when the app cannot see it.
 * Primary path is one ls+grep; the subshell swallows ls's exit code
 * (permission-denied fd dirs make ls fail even with good output, and
 * pipefail would otherwise turn a match into a miss). Fallback is a
 * readlink loop when ls/grep are absent. No /proc (macOS SSH host)
 * means no detection: holders report absent, as before this check.
 */
internal fun bgLogHoldersShellFunction(): String =
    "harness_bg_holders() { " +
        "if command -v ls >/dev/null 2>&1 && command -v grep >/dev/null 2>&1; then " +
        "( ls -l /proc/[0-9]*/fd 2>/dev/null; exit 0 ) | grep -F -e \" -> \$1\" >/dev/null 2>&1; " +
        "return \$?; fi; " +
        "command -v readlink >/dev/null 2>&1 || return 1; " +
        "for _fd in /proc/[0-9]*/fd/*; do _tgt=\$(readlink \"\$_fd\" 2>/dev/null); " +
        "case \"\$_tgt\" in \"\$1\"|\"\$1 (deleted)\") return 0;; esac; done; return 1; }"

/**
 * Background monitor keeping the log capped while the job runs, so a
 * dev server nobody lists for days still cannot fill storage. Watches
 * the wrapper shell ($$ in the launching shell) and the exit file;
 * holds no log fd except during a rotation, so fd-holder liveness and
 * kill escalation see only the job itself.
 *
 * Self-daemonizing jobs: when the launcher exits but a double-forked
 * child still holds the log, the monitor stays alive, keeps rotating,
 * and refreshes "<log>.daemon" every poll so bg_list can report the
 * daemon truthfully instead of plain "exited" (and bg_kill can still
 * reach it). The marker is removed when no holder remains; a stale
 * marker means the monitor itself died.
 *
 * Poll overshoot: the first recheck is after ~3s (not a full base
 * poll) so the growth rate is learned early, then the interval adapts
 * to headroom/rate and to size tiers near the cap, bounded by
 * [pollSeconds]. Sleeps are sub-polled every <=5s so launcher exit
 * (and daemon detection) is noticed promptly instead of up to a full
 * base poll late. A burst faster than any poll can still overshoot
 * between checks; the cap is a rotation trigger, not a hard limit.
 */
internal fun bgLogRotateMonitorScript(
    logPath: String,
    exitPath: String,
    capBytes: Long = BG_LOG_CAP_BYTES,
    keepBytes: Long = BG_LOG_KEEP_BYTES,
    headBytes: Long = BG_LOG_HEAD_BYTES,
    pollSeconds: Int = BG_LOG_ROTATE_POLL_SECONDS,
): String {
    val base = pollSeconds.coerceAtLeast(1)
    val nearCapPoll = maxOf(1, base / 5)
    val midPoll = maxOf(1, base / 3)
    val firstPoll = minOf(3, base)
    return bgLogRotateShellFunction(capBytes, keepBytes, headBytes) + "\n" +
        bgLogHoldersShellFunction() + "\n" +
        "( _log=${bgShellQuote(logPath)}; _exit=${bgShellQuote(exitPath)}; " +
        "_marker=\"\$_log.daemon\"; " +
        // Fd symlink targets are canonical; a relative or symlinked log
        // path would never match them. Resolve the directory once.
        "_dir=\${_log%/*}; _base=\${_log##*/}; " +
        "case \"\$_dir\" in \"\$_log\") _dir=.;; '') _dir=/;; esac; " +
        "_real=\$(cd \"\$_dir\" 2>/dev/null && pwd -P 2>/dev/null); " +
        "case \"\$_real\" in /*) _log=\"\$_real/\$_base\"; _marker=\"\$_log.daemon\";; esac; " +
        // Without sleep the loop would spin; one check, then give up.
        "command -v sleep >/dev/null 2>&1 || { harness_bg_rotate \"\$_log\"; exit 0; }; " +
        "_daemon=0; _prev=0; _slept=0; _first=1; " +
        "while :; do " +
        "harness_bg_rotate \"\$_log\"; _rc=\$?; _sz=\${_hbg_sz:-0}; " +
        "if [ -f \"\$_exit\" ] || ! kill -0 \$\$ 2>/dev/null; then " +
        "_n=0; while kill -0 \$\$ 2>/dev/null && [ \$_n -lt 5 ]; do sleep 1; _n=\$((_n+1)); done; " +
        "if harness_bg_holders \"\$_log\"; then _daemon=1; " +
        "printf '%s\\n' 'daemonized: launcher exited; a process still holds this log' > \"\$_marker\" 2>/dev/null; " +
        "else rm -f \"\$_marker\" 2>/dev/null; break; fi; fi; " +
        "_poll=$base; " +
        "if [ \$_first -eq 1 ]; then _poll=$firstPoll; _first=0; " +
        "elif [ \$_rc -eq 0 ]; then " +
        "if [ \$_sz -gt ${capBytes * 3 / 4} ]; then _poll=$nearCapPoll; " +
        "elif [ \$_sz -gt ${capBytes / 2} ]; then _poll=$midPoll; fi; " +
        "if [ \$_slept -gt 0 ] && [ \$_sz -gt \$_prev ] && [ \$_sz -lt $capBytes ]; then " +
        "_rate=\$(((_sz - _prev) / _slept)); " +
        "if [ \$_rate -gt 0 ]; then _eta=\$((($capBytes - _sz) / _rate / 2)); " +
        "[ \$_eta -lt 2 ] && _eta=2; [ \$_eta -lt \$_poll ] && _poll=\$_eta; fi; fi; fi; " +
        "if [ \$_daemon -eq 1 ] && [ \$_poll -gt $midPoll ]; then _poll=$midPoll; fi; " +
        "[ \$_poll -lt 1 ] && _poll=1; [ \$_poll -gt $base ] && _poll=$base; " +
        "_prev=\$_sz; _n=0; " +
        "while [ \$_n -lt \$_poll ]; do _step=\$((_poll - _n)); " +
        "[ \$_step -gt $midPoll ] && _step=$midPoll; " +
        "sleep \$_step; _n=\$((_n + _step)); " +
        "[ -f \"\$_exit\" ] && break; kill -0 \$\$ 2>/dev/null || break; done; " +
        "_slept=\$_n; done ) >/dev/null 2>&1 </dev/null &"
}

/** Delete quarantined corrupt registries past retention; one note per file. */
internal fun pruneQuarantinedBgRegistries(
    dir: File?,
    now: Long,
    retentionMs: Long = BG_QUARANTINE_RETENTION_MS,
): List<String> {
    if (dir == null) return emptyList()
    val files = dir.listFiles { f ->
        f.isFile && f.name.startsWith("bg-processes.json.corrupt-")
    } ?: return emptyList()
    return files.filter { now - it.lastModified() > retentionMs }.map { f ->
        if (runCatching { f.delete() }.getOrDefault(false))
            "[pruned quarantined corrupt bg registry ${f.name} (older than 30 days)]"
        else "[could not prune quarantined corrupt bg registry ${f.name}; left as-is]"
    }
}

private val BG_LOG_FILE_NAME =
    Regex("""^\d+(-[0-9a-z]+)?\.log(\.exit|\.daemon|\.rot(\.2)?)?$""")

/**
 * Delete our own log/exit/rotation files in [dir] that no registry row
 * references and that are past retention. Anything not matching our
 * naming scheme is user data and is never touched.
 */
internal fun pruneOrphanedBgLogs(
    dir: File,
    referencedLogPaths: Set<String>,
    now: Long,
    retentionMs: Long = BG_ORPHAN_LOG_RETENTION_MS,
): List<String> {
    val files = dir.listFiles { f -> f.isFile && BG_LOG_FILE_NAME.matches(f.name) }
        ?: return emptyList()
    return files.filter { f ->
        val base = File(dir, f.name.removeSuffix(".exit").removeSuffix(".daemon")
            .removeSuffix(".rot.2").removeSuffix(".rot"))
        val basePath = runCatching { base.canonicalPath }.getOrDefault(base.absolutePath)
        basePath !in referencedLogPaths && now - f.lastModified() > retentionMs
    }.map { f ->
        if (runCatching { f.delete() }.getOrDefault(false))
            "[pruned orphaned bg log file ${f.path} (no registry row, older than 7 days)]"
        else "[could not prune orphaned bg log file ${f.path}; left as-is]"
    }
}

/** Run in a subshell so `exit`, exec and parse failures still produce a terminal record. */
internal fun backgroundCommand(
    command: String,
    exitPath: String,
    logPath: String? = null,
    logCapBytes: Long = BG_LOG_CAP_BYTES,
    logKeepBytes: Long = BG_LOG_KEEP_BYTES,
    logHeadBytes: Long = BG_LOG_HEAD_BYTES,
    rotatePollSeconds: Int = BG_LOG_ROTATE_POLL_SECONDS,
): String {
    val monitor = if (logPath == null) "" else
        bgLogRotateMonitorScript(logPath, exitPath, logCapBytes, logKeepBytes,
            logHeadBytes, rotatePollSeconds) + "\n"
    return "trap '' INT\n" + monitor + "(\ntrap '' INT\neval ${bgShellQuote(command)}\n)\nharness_bg_exit=\$?\nprintf '%s\\n' \"\$harness_bg_exit\" > ${bgShellQuote(exitPath)}\nexit \"\$harness_bg_exit\""
}

/** Write [text] to [file] via a sibling temp file; false when nothing landed. */
internal fun writeBgRegistryAtomically(file: File, text: String): Boolean {
    val tmp = File(file.parentFile, file.name + ".tmp")
    return runCatching {
        tmp.writeText(text)
        if (tmp.renameTo(file)) true
        else {
            // renameTo can refuse over an existing destination on some
            // filesystems; a direct write still beats losing the registry.
            file.writeText(text)
            tmp.delete()
            true
        }
    }.getOrDefault(false)
}

/** Move a corrupt registry aside instead of letting the next persist erase it. */
internal fun quarantineCorruptBgRegistry(file: File, stamp: Long): File? = runCatching {
    if (!file.exists()) null
    else {
        val dest = File(file.parentFile, file.name + ".corrupt-" + stamp)
        if (file.renameTo(dest)) dest
        else {
            file.copyTo(dest, overwrite = false)
            file.delete()
            dest
        }
    }
}.getOrNull()

private val BG_HEARTBEAT_LINE =
    Regex("""(?i)^\[?(?:bg\s+)?heartbeat(?:\s+\d+(?:/\d+)?)?\]?$""")

/**
 * Only the bare tick lines a background script prints as a heartbeat are
 * noise. A sentence merely mentioning heartbeat ("ERROR heartbeat failed:
 * connection refused") is real output and must survive the tail.
 */
internal fun isBgHeartbeatLine(line: String): Boolean =
    BG_HEARTBEAT_LINE.matches(line.trim())

/** Heartbeat-filtered, surrogate-safe log tail of at most [chars] chars. */
internal fun bgLogTailText(text: String, chars: Int, headTruncated: Boolean): String {
    if (chars <= 0) return ""
    val filtered = text.lines()
        .filterNot { isBgHeartbeatLine(it) }
        .joinToString("\n")
    if (filtered.length <= chars && !headTruncated) return filtered
    val start = com.androidharness.app.core.ToolOutputText
        .safeTailStart(filtered, filtered.length - chars)
    return "…\n" + filtered.substring(start)
}
