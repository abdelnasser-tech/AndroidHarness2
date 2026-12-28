package com.androidharness.app.tools

import com.androidharness.app.data.BgProcessStore
import com.androidharness.app.data.env.LinuxEnvironmentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ShellBackgroundTool(
    private val store: BgProcessStore,
    private val linuxEnv: LinuxEnvironmentManager,
    private val router: com.androidharness.app.data.env.ShellTierRouter? = null,
) : Tool {
    override val name = "shell_background"
    override val description =
        "Start a long-running shell command in the background (e.g. a dev server). " +
        "When a privileged shell is connected (Shizuku, Shevery or the app's built-in Wireless ADB) the process runs inside it and survives the app " +
        "being minimized or even killed; otherwise it runs as an app child kept alive by the " +
        "foreground service. App-workspace development uses the app UID by default; access=\"shizuku\" explicitly selects the privileged shell. In Both mode other background commands use the privileged shell and " +
        "access=\"root\" uses the direct root service, which lasts only while that connection " +
        "survives. Output goes to a log file. " +
        "Output logs are capped at 1 MiB per job (rotated to head+tail with a dropped-bytes marker). Returns immediately. If you need the result, call bg_list once with id and wait_seconds to block until it finishes; do not poll bg_list or sleep. bg_kill stops it. pipefail is on where the shell supports it."
    override val parametersSchema = Schema.obj(
        mapOf("command" to Schema.string("The shell command to run in the background."),
            "access" to Schema.string("auto (default), shizuku, or root. App-workspace development uses the app UID by default. Choose shizuku for Android system commands; this explicitly pins the privileged shell (Shizuku, Shevery or the app's built-in Wireless ADB) and never falls back to root or the app UID. In Both mode auto uses the privileged shell and root uses the direct root service. Root requires a verified backend and project permission.")),
        required = listOf("command"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val rawCommand = bgStringArg(args, "command")
                ?: throw ToolFailure("Missing required argument: command")
            if (rawCommand.isBlank()) throw ToolFailure("command must not be blank")
            val remote = ctx.workspace as? com.androidharness.app.workspace.SshFs
            validateShellAccess(bgStringArg(args, "access"), remote != null)
            if (remote != null) {
                val deny = if (ctx.sandboxOff) null else ShellPolicy.denyReason(rawCommand, java.io.File(remote.root), java.io.File(remote.root))
                if (deny != null) return@withContext ToolResult(false, deny)
                return@withContext com.androidharness.app.workspace.SshJobs.start(
                    remote, ShellPipefail.wrap(ShellScriptSyntaxGuard.prepare(rawCommand, null)))
            }
            val cwd = ctx.workspace.shellRoot
                ?: throw ToolFailure(
                    "This workspace has no real filesystem path, so background processes cannot " +
                        "start here. Switch to a device folder or the app workspace.",
                )

            // Full access skips the denylist re-check; the engine already
            // gated this call against the same policy.
            val deny = if (ctx.sandboxOff) null else ShellPolicy.denyReason(rawCommand, cwd, cwd, ctx.skills?.folders().orEmpty())
            if (deny != null) {
                return@withContext ToolResult(false, deny)
            }

            // Auto-append --no-bin-links for npm install on shared storage (symlinks unsupported).
            val (afterNpm, npmNote) = NpmOnSharedStorage.prepare(rawCommand, cwd)
            // Same syntax-check guard as the foreground shell tool.
            val command = ShellScriptSyntaxGuard.prepare(afterNpm, cwd)

            try {
                val started = store.start(PluginBinPath.prefix(ctx, ShellPipefail.wrap(command)), cwd, ctx.sessionId)
                val notes = StringBuilder()
                npmNote?.let { notes.append(it).append('\n') }
                started.note?.let { notes.append(it).append('\n') }
                if (started.entry.source == "ROOT") notes.append("[note: running via direct root; tied to this root service/app session]\n")
                if (started.viaShizuku) {
                    notes.append("[note: running under the privileged shell (Shizuku or Wireless ADB): survives the app being minimized or killed]\n")
                }
                ToolResult(
                    true,
                    notes.toString() +
                        "Started background process ${started.entry.id}: ${command.take(80)}\n" +
                        "Wait for it with bg_list: id=${started.entry.id}, wait_seconds=60 " +
                        "(checkpoint cap ${BG_WAIT_CHECKPOINT_SECONDS}s, returns early on exit or " +
                        "${BG_WAIT_STALL_SECONDS}s with no log growth). Do not poll, and do not verify " +
                        "or mutate state this job is changing while it runs.\n" +
                        "Log: ${started.entry.logPath}",
                )
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                // App-tier background processes run as the app uid, which may
                // not reach folders outside its own; a privileged shell is needed for those.
                val hint =
                    if (router?.deviceAccess != null) "[note: check access mode, connection readiness and project root permission in Settings → Terminal & device.]"
                    else "[note: without a privileged shell, background processes run as the app user and could not " +
                        "start in $cwd. Connect Shizuku or Wireless ADB (Settings → Terminal) to run servers anywhere, " +
                        "or move the project into the app workspace or a folder the app can reach directly.]"
                ToolResult(false, hint + "\nFailed to start background process: ${e.message}")
            }
        }
}

class BgListTool(
    private val store: BgProcessStore,
) : Tool {
    override val name = "bg_list"
    override val description =
        "List background jobs owned by this chat by default. Use scope=workspace or scope=all to inspect earlier or other chats before starting another server. " +
        "Pass id to inspect one job regardless of scope or owner. Pass wait_seconds (up to 300) to block until the job (or every in-scope running job) finishes or the wait expires, then return its final status and log tail in this one call; use that instead of polling or sleeping. " +
        "Jobs whose backend is disconnected (status unknown) are not waited on. Includes working directories, ownership and previous-app-session labels. Log rotation (1 MiB cap, head+tail kept) and pruning of finished/stale job records are reported in the output, never silent."
    override val parametersSchema = Schema.obj(mapOf(
        "scope" to Schema.string("chat (default), workspace, or all. Older jobs without chat ownership are shown only in workspace/all."),
        "id" to Schema.integer("Only this background process id."),
        "wait_seconds" to Schema.integer("Block up to this many seconds (0-300, default 0) until the job finishes. Returns early on exit."),
        "log_tail_chars" to Schema.integer("Log tail chars per job (default 4000, max 20000, 0 = status only). Listing many jobs shares a 24000-char total log budget, newest first; pass id for one job's full tail. Raise instead of re-running when the tail was cut."),
    ))
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            // Garbage-typed args must fail loudly: silently treating
            // id="5" as "no id" listed every job and waited on all of them.
            val id = bgIntArg(args, "id")
            val requestedWait = bgIntArg(args, "wait_seconds")
            // Checkpoint cap, not the schema's 300: one blind 300s wait
            // burned the full budget on a long mutating job, after which
            // state was verified in parallel with the still-running job.
            // Returning at the checkpoint with a log-growth heartbeat
            // lets the caller re-wait shorter or do unrelated work.
            // Result-note/behavior only; description/schema untouched so
            // the cached tool prefix stays byte-identical.
            val waitSeconds = bgEffectiveWaitSeconds(requestedWait)
            val requestedTail = bgIntArg(args, "log_tail_chars")
            val logTailChars = (requestedTail ?: 4000).coerceIn(0, 20_000)
            val clampNotes = listOfNotNull(
                bgWaitCapNote(requestedWait, waitSeconds),
                requestedTail?.takeIf { it !in 0..20_000 }
                    ?.let { "[note: log_tail_chars=$it clamped to $logTailChars]\n" },
            ).joinToString("")
            (ctx.workspace as? com.androidharness.app.workspace.SshFs)?.let {
                val remote = com.androidharness.app.workspace.SshJobs.list(it, id, waitSeconds, logTailChars)
                val warning = bgRemoteStillRunningWarning(remote.output)
                return@withContext remote.copy(
                    // The remote list script exits 0 for a failed,
                    // unknown, or missing single job; downgrade from
                    // its anchored status line, like the local path.
                    ok = remote.ok && (id == null || !bgRemoteSingleJobFailed(remote.output, id)),
                    output = clampNotes + remote.output +
                        (warning?.let { "\n" + it } ?: ""),
                )
            }
            val scope = bgStringArg(args, "scope")?.trim()?.lowercase() ?: "chat"
            if (scope !in setOf("chat", "workspace", "all")) {
                throw ToolFailure("scope must be chat, workspace or all")
            }
            val startedWait = System.currentTimeMillis()
            val heartbeat = BgWaitHeartbeat(startedWait)
            var stallSuspected = false
            if (waitSeconds > 0) {
                // One blocking wait instead of a poll per model round.
                // Cancellable delay, no lock held: steer/stop still work.
                // Unverified jobs (backend disconnected) are not waitable:
                // their liveness is unknown, so waiting the full budget
                // and then claiming "still running" was a false report.
                // Log size/mtime are sampled on the same 2s tick: growth
                // proves progress, and a full stall window with no growth
                // returns early instead of burning the whole wait on a
                // hung or silently-blocked job.
                val deadline = startedWait + waitSeconds * 1000L
                while (System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    val running = store.listForDisplay().filter { (entry, alive) ->
                        bgWaitable(entry, alive) && bgListMatches(entry, scope, ctx, id)
                    }
                    if (running.isEmpty()) break
                    heartbeat.sample(running.map { (entry, _) -> bgLogSample(store, entry) }, now)
                    if (waitSeconds > BG_WAIT_STALL_SECONDS &&
                        heartbeat.stalled(now)
                    ) {
                        stallSuspected = true
                        break
                    }
                    kotlinx.coroutines.delay(minOf(2_000L, (deadline - System.currentTimeMillis()).coerceAtLeast(1L)))
                }
            }
            val all = store.listForDisplay()
            val inScope = all.filter { (entry, _) -> bgListMatches(entry, scope, ctx, id) }
            // Jobs that finished before this app session started can't hold a port or be killed;
            // listing each with its log only crowds the answer. scope=all still shows them.
            val (stale, entries) = inScope.partition { (e, alive) ->
                scope != "all" && id == null && !alive && e.termination != "unverified" && e.startedAt < store.bootAt
            }
            val hidden = if (id != null) 0 else all.size - inScope.size
            val sb = StringBuilder(clampNotes)
            // Prune/rotation events since the last listing: deletions are
            // reported here, not done silently behind the model's back.
            store.drainMaintenanceNotes().forEach { sb.append(it).append('\n') }
            // Final heartbeat sample covers growth up to exit/expiry,
            // including a job that finished between ticks.
            heartbeat.sample(
                entries.filter { (entry, alive) ->
                    bgWaitable(entry, alive) || heartbeat.hasSeen(entry.id)
                }.map { (entry, _) -> bgLogSample(store, entry) },
                System.currentTimeMillis(),
            )
            val stillRunning = entries.any { (e, alive) -> bgWaitable(e, alive) }
            if (waitSeconds > 0) {
                val now = System.currentTimeMillis()
                val unknown = entries.any {
                    it.first.termination == "unverified" || it.first.termination == "daemonized-unverified"
                }
                sb.append(bgWaitResultNote(
                    waitedSeconds = (now - startedWait) / 1000,
                    requestedWait = requestedWait,
                    effectiveWait = waitSeconds,
                    noMatchingJob = entries.isEmpty() && stale.isEmpty(),
                    stillRunning = stillRunning,
                    unknown = unknown,
                    stallSuspected = stallSuspected && stillRunning,
                    heartbeat = heartbeat,
                    nowMs = now,
                )).append('\n')
            } else if (stillRunning) {
                // Even a status-only listing must not invite parallel
                // verification of state the running job is mutating.
                sb.append(BG_STILL_RUNNING_WARNING).append('\n')
            }
            if (entries.isEmpty() && hidden == 0 && stale.isEmpty()) {
                sb.append(if (id != null) "No background process with id $id."
                    else "No tracked background jobs.")
                return@withContext ToolResult(id == null, sb.toString().trimEnd())
            }
            if (entries.isEmpty()) sb.append("No running or current jobs in this scope.\n")
            if (stale.isNotEmpty()) sb.append("${stale.size} job(s) that finished in earlier app sessions are not shown; use scope=all to list them.\n")
            if (hidden > 0) sb.append("$hidden job(s) outside this scope; use scope=workspace or scope=all to inspect possible port conflicts.\n")
            // Aggregate log budget: 100 retained jobs x 20000 chars was a
            // 2M-char tool result. Newest jobs keep their full tail first.
            val tailAllocations = bgLogTailAllocations(logTailChars, entries.size)
            if (tailAllocations.any { it < logTailChars }) {
                sb.append("[log tails trimmed to a $BG_LIST_LOG_BUDGET-char total, newest first; pass id=<id> for one job's full tail]\n")
            }
            entries.forEachIndexed { index, (e, alive) ->
                val uptime = (((e.finishedAt ?: System.currentTimeMillis()) - e.startedAt) / 1000)
                    .coerceAtLeast(0)
                sb.append("[${e.id}] ")
                    .append(when {
                        e.termination == "unverified" -> "status unknown (reconnect ${e.source.lowercase()})"
                        // Launcher exit code is not the daemon's; label it.
                        e.termination == "daemonized" ->
                            "daemonized: launcher exited (exit ${e.exitCode?.toString() ?: "unknown"}), " +
                                "a process still holds the log" +
                                if (store.daemonMonitorFresh(e)) " (monitor capping it; bg_kill stops it)"
                                else " (log monitor not running; log may grow past the cap; bg_kill stops it)"
                        e.termination == "daemonized-unverified" ->
                            "daemonized?: launcher exited (exit ${e.exitCode?.toString() ?: "unknown"}), " +
                                "monitor heartbeat stale so the daemon may have ended; bg_kill tries its log holders"
                        e.termination == "exited-after-daemon" ->
                            "daemonized process ended (launcher exit ${e.exitCode?.toString() ?: "unknown"}; daemon exit unknown)"
                        alive -> "running"
                        else -> "${e.termination ?: "exited"} (exit ${e.exitCode?.toString() ?: "unknown"})"
                    })
                    .append(" (${uptime}s, via ").append(e.source.lowercase()).append(")")
                    .append(if (e.startedAt < store.bootAt) " [prev app session]" else "")
                    .append(" ")
                    .append(e.command.take(100)).append('\n')
                sb.append("  cwd: ").append(e.cwd).append('\n')
                sb.append("  owner: ").append(when {
                    e.ownerSessionId == null -> "unknown (legacy job)"
                    e.ownerSessionId == ctx.sessionId -> "this chat"
                    else -> "another chat (${e.ownerSessionId})"
                }).append('\n')
                // An unbounded dev-server log fills storage silently; surface
                // its size once it is large enough to matter.
                val logBytes = runCatching { store.logFileFor(e).length() }.getOrDefault(0L)
                store.logRotationNotice(e)?.let { sb.append("  ").append(it).append('\n') }
                if (logBytes > 1_000_000L) {
                    sb.append("  log: ${e.logPath} (${logBytes / 1_000_000} MB${if (alive) ", growing while it runs" else ""})\n")
                }
                val allocation = tailAllocations[index]
                // Background am/appops binder failure is a route
                // failure, not target-state proof: name the foreground
                // fallback instead of a same-route retry. Checked even
                // on a status-only listing (allocation 0).
                val log = store.tail(e, maxOf(allocation, 4000))
                if (allocation > 0 && log.isNotBlank()) {
                    sb.append(log.takeLast(allocation).trimEnd()).append('\n')
                }
                ShellErrorClassifier.binderTransactionNote(
                    e.command, log, background = true)
                    ?.let { sb.append(it).append('\n') }
            }
            // Listing many jobs is a successful list even when some failed;
            // asking for one job that failed, is unverified, or ended
            // with an unknown exit is not success.
            val singleFailed = id != null && entries.any { (e, alive) ->
                bgSingleJobFailed(e, alive)
            }
            ToolResult(!singleFailed, sb.toString().trimEnd())
        }
}

class BgKillTool(
    private val store: BgProcessStore,
) : Tool {
    override val name = "bg_kill"
    override val description = "Kill a background shell process by its id."
    override val parametersSchema = Schema.obj(
        mapOf("id" to Schema.integer("The process id returned by shell_background.")),
        required = listOf("id"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val id = bgIntArg(args, "id")
                ?: throw ToolFailure("Missing required argument: id")
            (ctx.workspace as? com.androidharness.app.workspace.SshFs)?.let {
                return@withContext com.androidharness.app.workspace.SshJobs.stop(it, id)
            }
            // listForDisplay, not list(): list() throws on an unverified
            // privileged job instead of reporting that it needs reconnecting.
            val entry = store.listForDisplay().firstOrNull { it.first.id == id }?.first
            when {
                entry == null -> ToolResult(false, "No background process with id $id.")
                entry.termination == "unverified" -> ToolResult(false,
                    "Cannot kill background process $id: its ${entry.source.lowercase()} backend is disconnected, so its status is unknown. Reconnect it, then retry bg_kill.")
                entry.finishedAt != null -> ToolResult(true, "Background process $id already ${entry.termination ?: "exited"} (exit ${entry.exitCode?.toString() ?: "unknown"}).")
                store.kill(id) -> ToolResult(true, "Killed background process $id.")
                else -> ToolResult(false, "Failed to kill process $id; it may still be running. Check bg_list id=$id.")
            }
        }
}

internal fun backgroundJobMatches(entry: com.androidharness.app.data.BgProcessEntry, scope: String, ctx: ToolContext): Boolean = when (scope) {
    "all" -> true
    "workspace" -> ctx.workspace.shellRoot?.let { root ->
        java.io.File(entry.cwd).canonicalFile.toPath().startsWith(root.canonicalFile.toPath())
    } == true
    else -> ctx.sessionId != null && entry.ownerSessionId == ctx.sessionId
}

/**
 * Single-job bg_list honesty. Unknown is not success: a finished job
 * with no recorded exit code, a daemon that ended after daemonizing
 * (launcher code is not the daemon's), and unverified states are
 * not ok. The old check coerced a missing exit code to 0. A verified
 * running or freshly daemonized job stays ok, like a running job:
 * its exit is pending, not unknown. Listing many jobs never uses
 * this; only an explicit id does.
 */
internal fun bgSingleJobFailed(
    entry: com.androidharness.app.data.BgProcessEntry, alive: Boolean,
): Boolean = when {
    entry.termination == "unverified" ||
        entry.termination == "daemonized-unverified" -> true
    entry.termination == "exited-after-daemon" -> true
    entry.finishedAt != null -> entry.exitCode == null || entry.exitCode != 0
    entry.termination == "daemonized" -> !alive
    !alive -> true
    else -> false
}

/**
 * Same verdict for the SSH listing, whose script exits 0 even for a
 * failed or missing single job. Anchored to that job's status line
 * so log-tail text cannot spoof it; no status line is unknown.
 * Running and freshly daemonized stay ok (exit pending).
 */
internal fun bgRemoteSingleJobFailed(output: String, id: Int): Boolean {
    if (output.contains("No remote job with id $id.")) return true
    val status = Regex("""(?m)^\[$id] (.*)$""").find(output)?.groupValues?.get(1)
        ?: return true
    return when {
        status.startsWith("running") -> false
        status.startsWith("daemonized:") -> false
        status.startsWith("daemonized?:") -> true
        status.startsWith("exited") ->
            status.removePrefix("exited").trim().toIntOrNull() != 0
        else -> true
    }
}

/** An explicit id inspects that one job regardless of scope or owner. */
internal fun bgListMatches(
    entry: com.androidharness.app.data.BgProcessEntry, scope: String, ctx: ToolContext, id: Int?,
): Boolean = if (id != null) entry.id == id else backgroundJobMatches(entry, scope, ctx)

/** Only a verified-live job is worth blocking a wait on. A daemonized
 * job with a fresh monitor heartbeat is verified-live; a stale one is not. */
internal fun bgWaitable(entry: com.androidharness.app.data.BgProcessEntry, alive: Boolean): Boolean =
    alive && entry.termination != "unverified" && entry.termination != "daemonized-unverified"

internal const val BG_LIST_LOG_BUDGET = 24_000

/** Longest single bg_list wait: a checkpoint, not a blind burn. The
 * schema still advertises 0-300 (changing it would break the cached
 * tool prefix); requests above the cap are clamped with a loud note. */
internal const val BG_WAIT_CHECKPOINT_SECONDS = 90

/** No log growth for this long during a longer wait returns early as a
 * possible stall/silent phase instead of burning the rest of the wait. */
internal const val BG_WAIT_STALL_SECONDS = 45

internal const val BG_STILL_RUNNING_WARNING =
    "[still running: do not verify or mutate state this job is changing until it " +
        "finishes — that races its writes; wait 30-60s with bg_list or do unrelated work]"

internal fun bgEffectiveWaitSeconds(requested: Int?): Int =
    (requested ?: 0).coerceIn(0, BG_WAIT_CHECKPOINT_SECONDS)

internal fun bgWaitCapNote(requested: Int?, effective: Int): String? = when {
    requested == null -> null
    requested > BG_WAIT_CHECKPOINT_SECONDS ->
        "[note: wait_seconds=$requested capped to a ${effective}s checkpoint, not a " +
            "${requested}s blind wait; if still running, the result reports log growth " +
            "so you can re-wait 30-60s or do unrelated work]\n"
    requested < 0 -> "[note: wait_seconds=$requested clamped to 0]\n"
    else -> null
}

/** Warning for the SSH listing, whose running state is only in its text.
 * Daemonized-unverified ("daemonized?:") is excluded: liveness unknown. */
internal fun bgRemoteStillRunningWarning(output: String): String? =
    if (output.contains("] running") || output.contains("] daemonized:"))
        BG_STILL_RUNNING_WARNING else null

internal data class BgLogSample(
    val id: Int,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val droppedBytes: Long,
)

internal fun bgLogSample(
    store: BgProcessStore,
    entry: com.androidharness.app.data.BgProcessEntry,
): BgLogSample {
    val file = runCatching { store.logFileFor(entry) }.getOrNull()
    return BgLogSample(
        id = entry.id,
        sizeBytes = runCatching { file?.length() ?: 0L }.getOrDefault(0L),
        modifiedMs = runCatching { file?.lastModified() ?: 0L }.getOrDefault(0L),
        droppedBytes = entry.logDroppedBytes,
    )
}

/**
 * Log-growth heartbeat over one bg_list wait. Any size/mtime/dropped
 * change is activity (rotation can shrink the file while the job is
 * actively writing, so a shrink is progress, not a stall); growth
 * counts only positive size plus rotation-dropped deltas.
 */
internal class BgWaitHeartbeat(private val startedAtMs: Long) {
    var growthBytes: Long = 0L
        private set
    var totalLogBytes: Long = 0L
        private set
    var lastActivityAtMs: Long = startedAtMs
        private set
    var lastOutputAtMs: Long? = null
        private set
    private val previous = mutableMapOf<Int, BgLogSample>()

    fun hasSeen(id: Int): Boolean = id in previous

    val sampled: Boolean get() = previous.isNotEmpty()

    fun sample(samples: List<BgLogSample>, nowMs: Long) {
        totalLogBytes = samples.sumOf { it.sizeBytes }
        for (sample in samples) {
            if (sample.sizeBytes > 0 && sample.modifiedMs > 0) {
                lastOutputAtMs = maxOf(lastOutputAtMs ?: 0L, sample.modifiedMs)
            }
            val before = previous.put(sample.id, sample) ?: continue
            if (sample != before) {
                lastActivityAtMs = nowMs
                growthBytes += (sample.sizeBytes - before.sizeBytes).coerceAtLeast(0L) +
                    (sample.droppedBytes - before.droppedBytes).coerceAtLeast(0L)
            }
        }
    }

    fun stalled(nowMs: Long): Boolean =
        nowMs - lastActivityAtMs >= BG_WAIT_STALL_SECONDS * 1000L

    fun silentSeconds(nowMs: Long): Long =
        ((nowMs - lastActivityAtMs) / 1000).coerceAtLeast(0L)
}

internal fun bgWaitResultNote(
    waitedSeconds: Long,
    requestedWait: Int?,
    effectiveWait: Int,
    noMatchingJob: Boolean,
    stillRunning: Boolean,
    unknown: Boolean,
    stallSuspected: Boolean,
    heartbeat: BgWaitHeartbeat,
    nowMs: Long,
): String {
    val heartbeatText = when {
        // Job already finished before the first tick: no baseline, so
        // claim no growth figure at all rather than a false zero.
        !heartbeat.sampled -> ""
        heartbeat.totalLogBytes == 0L && heartbeat.growthBytes == 0L ->
            "no log output yet"
        else -> {
            val age = heartbeat.lastOutputAtMs
                ?.let { ", last output ${((nowMs - it) / 1000).coerceAtLeast(0L)}s ago" }
                .orEmpty()
            "log +${heartbeat.growthBytes} bytes during wait " +
                "(${heartbeat.totalLogBytes} bytes total$age)"
        }
    }
    val capped = if ((requestedWait ?: 0) > effectiveWait)
        " of requested ${requestedWait}s (checkpoint cap)" else ""
    return "[waited ${waitedSeconds}s$capped; " + when {
        noMatchingJob -> "no matching job"
        stillRunning && stallSuspected ->
            "still running but no log growth for ${heartbeat.silentSeconds(nowMs)}s " +
                "($heartbeatText) — possible stall or silent phase; inspect the log tail " +
                "below before waiting again, and if you do, wait 30-60s. " +
                "Do not verify or mutate state this job is changing until it finishes"
        stillRunning ->
            "still running, $heartbeatText" +
                (if (heartbeat.growthBytes > 0) " (active)" else "") +
                "; do not verify or mutate state this job is changing until it finishes " +
                "— that races its writes; wait again 30-60s with bg_list or do unrelated work"
        unknown ->
            "status unknown (backend disconnected or daemon monitor heartbeat stale); " +
                "reconnect/check instead of waiting again"
        else -> "finished" + if (heartbeatText.isEmpty()) "" else ", $heartbeatText"
    } + "]"
}

/**
 * Per-job log-tail allocations in display order, sharing one aggregate
 * budget newest-first so the most recent jobs keep their full tail.
 */
internal fun bgLogTailAllocations(requestedPerJob: Int, entryCount: Int): List<Int> {
    if (entryCount <= 0) return emptyList()
    val perJob = requestedPerJob.coerceIn(0, 20_000)
    var remaining = BG_LIST_LOG_BUDGET
    val newestFirst = List(entryCount) {
        val allocation = minOf(perJob, remaining)
        remaining -= allocation
        allocation
    }
    return newestFirst.reversed()
}

/**
 * Integer tool argument that also accepts a numeric string (a common
 * model slip) and rejects anything else loudly instead of treating it
 * as absent.
 */
internal fun bgIntArg(args: JsonObject, name: String): Int? {
    val element = args[name] ?: return null
    val primitive = element as? JsonPrimitive
        ?: throw ToolFailure("$name must be an integer")
    return primitive.content.trim().toIntOrNull()
        ?: throw ToolFailure("$name must be an integer, got: ${primitive.content.take(40)}")
}

/** String tool argument; a non-string JSON value is an error, not a coercion. */
internal fun bgStringArg(args: JsonObject, name: String): String? {
    val element = args[name] ?: return null
    val primitive = element as? JsonPrimitive
    if (primitive == null || !primitive.isString) throw ToolFailure("$name must be a string")
    return primitive.content
}
