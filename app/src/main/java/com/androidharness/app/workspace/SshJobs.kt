package com.androidharness.app.workspace

import com.androidharness.app.data.BG_LOG_CAP_BYTES
import com.androidharness.app.data.bgLogRotateMonitorScript
import com.androidharness.app.data.bgLogRotateShellFunction
import com.androidharness.app.tools.ToolResult

/** Jobs and logs live with their remote workspace, including across app restarts. */
object SshJobs {
    suspend fun start(fs: SshFs, command: String): ToolResult {
        val id = (java.util.UUID.randomUUID().hashCode() and Int.MAX_VALUE).coerceAtLeast(1)
        val dir = ".harness/ssh-jobs/$id"
        // The monitor caps output.log while the job runs (same cap and
        // marker as local jobs); it watches this shell and the exit file.
        val monitor = bgLogRotateMonitorScript("$dir/output.log", "$dir/exit")
        val body = "echo \$\$ > ${sshQuote("$dir/pid")}\n$monitor\n( $command\n)\nec=\$?\nprintf '%s\\n' \"\$ec\" > ${sshQuote("$dir/exit")}\nexit \"\$ec\"\n"
        val r = fs.run(sshJobStartScript(id, dir, body), timeoutMs = 15_000, maxOutput = 4_000)
        return ToolResult(r.exitCode == 0, r.rawOutput + r.rawStderr + "\n" + r.note.orEmpty())
    }
    suspend fun list(fs: SshFs, id: Int? = null, waitSeconds: Int = 0, logTailChars: Int = 4000): ToolResult {
        val tailChars = logTailChars.coerceIn(0, 20_000)
        val script = sshJobListScript(id, waitSeconds, tailChars)
        // The output cap must fit the tail the caller asked for, or the
        // extra chars are silently cut on the way back. A full listing
        // shares the same 24000-char aggregate log budget as local
        // bg_list; the headroom covers status/prune/rotation lines.
        val logBudget = if (id == null) 24_000 else tailChars
        val r = fs.run(script, timeoutMs = (waitSeconds + 15) * 1000,
            maxOutput = logBudget + 16_000)
        return ToolResult(r.exitCode == 0, (r.rawOutput + r.rawStderr).ifBlank { "No remote jobs." })
    }
    suspend fun stop(fs: SshFs, id: Int): ToolResult {
        require(id > 0)
        val dir = ".harness/ssh-jobs/$id"
        val r = fs.run(sshJobStopScript(dir), timeoutMs = 15_000, maxOutput = 4_000)
        return ToolResult(r.exitCode == 0, r.rawOutput + r.rawStderr)
    }
}

/**
 * The success echo is chained with &&, not separated by ';': a failed
 * mkdir/printf (id collision, unwritable workspace) used to still print
 * "started" and exit 0, so the model waited on a job that never existed.
 * output.log is opened >> (O_APPEND), not >: log rotation truncates in
 * place, and an offset-based writer would resume at its old offset and
 * leave a sparse hole the size of the unrotated log.
 */
internal fun sshJobStartScript(id: Int, dir: String, body: String): String =
    "command -v setsid >/dev/null && command -v nohup >/dev/null || { echo 'Install setsid and nohup on the SSH host first'; exit 1; }; " +
        "mkdir -p .harness/ssh-jobs && mkdir ${sshQuote(dir)} && " +
        "printf '%s' ${sshQuote(body)} > ${sshQuote("$dir/run.sh")} && " +
        "{ nohup setsid sh ${sshQuote("$dir/run.sh")} >> ${sshQuote("$dir/output.log")} 2>&1 < /dev/null & } && " +
        "echo 'Remote job $id started; inspect with bg_list. Log: $dir/output.log'"

/**
 * Validate the tracked shell's command line before signaling its
 * group, preventing PID reuse accidents. A self-daemonizing job's
 * launcher is already dead (exit file present, daemon marker beside
 * the log): only processes still holding this job's unique log are
 * signalled, which is the identity check for the daemon.
 */
internal fun sshJobStopScript(dir: String): String =
    "[ -f '$dir/pid' ] || { echo 'Unknown remote job'; exit 1; }; " +
        "p=\$(cat '$dir/pid'); case \"\$p\" in ''|*[!0-9]*) exit 1;; esac; " +
        "if [ -f '$dir/exit' ] && [ ! -f '$dir/output.log.daemon' ]; then echo 'Already exited'; exit 0; fi; " +
        "if ps -p \"\$p\" -o args= 2>/dev/null | grep -F '$dir/run.sh' >/dev/null; then " +
        "kill -TERM \"-\$p\" && echo 'Stop signal sent; inspect with bg_list'; exit \$?; fi; " +
        "_log=\"\$(pwd -P)/$dir/output.log\"; found=0; " +
        "for f in /proc/[0-9]*/fd/*; do t=\$(readlink \"\$f\" 2>/dev/null); " +
        "case \"\$t\" in \"\$_log\"|\"\$_log (deleted)\") hp=\${f#/proc/}; hp=\${hp%%/*}; " +
        "case \"\$hp\" in ''|*[!0-9]*|1|\$\$) continue;; esac; " +
        "kill -TERM \"-\$hp\" 2>/dev/null; kill -TERM \"\$hp\" 2>/dev/null; found=1;; esac; done; " +
        "if [ \$found -eq 1 ]; then echo 'Stop signal sent to daemonized log holder(s); inspect with bg_list'; " +
        "elif [ -f '$dir/output.log.daemon' ]; then echo 'Daemonized process already ended; no signal sent'; " +
        "else echo 'Job identity changed or process exited; no signal sent'; exit 1; fi"

/** Exited remote jobs kept; older ones and anything past a week go. */
internal const val SSH_JOBS_RETAINED_EXITED = 50
internal const val SSH_JOB_EXITED_RETENTION_MINUTES = 7 * 24 * 60
/** Grace before a dead-pid/orphan dir is pruned, so its status can be seen first. */
internal const val SSH_JOB_DEAD_GRACE_MINUTES = 24 * 60

internal fun sshJobListScript(
    id: Int?,
    waitSeconds: Int,
    logTailChars: Int,
    retainedExited: Int = SSH_JOBS_RETAINED_EXITED,
    exitedRetentionMinutes: Int = SSH_JOB_EXITED_RETENTION_MINUTES,
    deadGraceMinutes: Int = SSH_JOB_DEAD_GRACE_MINUTES,
    // Mirrors BG_WAIT_STALL_SECONDS in BgShell.kt (no import: tools
    // already depends on this package). Parameterized for tests.
    stallSeconds: Int = 45,
): String {
    // One remote channel: optionally wait for the exit file, then prune,
    // rotate finished logs, and list newest first sharing one aggregate
    // log budget. A named job that does not exist fails fast instead of
    // burning the whole wait budget watching for an exit file that can
    // never appear, and is never pruned by its own listing.
    val guard = if (id != null)
        "[ -d ${sshQuote(".harness/ssh-jobs/$id")} ] || { echo 'No remote job with id $id.'; exit 0; }; "
    else ""
    val wait = if (waitSeconds > 0) {
        val target = if (id != null) ".harness/ssh-jobs/$id/exit" else null
        // Log-growth heartbeat on the same 2s tick, mirroring local
        // bg_list: any byte-count change (growth or rotation shrink)
        // is activity; a full stall window with no change returns
        // early instead of burning the rest of the wait.
        val logGlob = if (id != null) ".harness/ssh-jobs/$id/output.log"
            else ".harness/ssh-jobs/[0-9]*/output.log"
        val sample = "_now_bytes=\$(_hbg_bytes); " +
            "if [ \"\$_now_bytes\" != \"\$_last_bytes\" ]; then _last_bytes=\$_now_bytes; _silent=0; " +
            "else _silent=\$((_silent+2)); fi; " +
            if (waitSeconds > stallSeconds)
                "if [ \$_silent -ge $stallSeconds ]; then _stalled=1; break; fi; "
            else ""
        val prefix = "_hbg_bytes() { _t=0; for _f in $logGlob; do [ -f \"\$_f\" ] || continue; " +
            "_s=\$(wc -c < \"\$_f\" 2>/dev/null | tr -d ' '); " +
            "case \"\$_s\" in ''|*[!0-9]*) _s=0;; esac; _t=\$((_t+_s)); done; echo \$_t; }; " +
            "n=0; _silent=0; _stalled=0; _start_bytes=\$(_hbg_bytes); _last_bytes=\$_start_bytes; "
        val suffix = "_now_bytes=\$(_hbg_bytes); " +
            "printf '[waited %ss; log bytes %s -> %s' \"\$n\" \"\$_start_bytes\" \"\$_now_bytes\"; " +
            "if [ \$_stalled -eq 1 ]; then " +
            "echo \"; no log growth for \${_silent}s — if still running below, possible stall or silent phase; inspect the log tail before waiting again (30-60s)]\"; " +
            "else echo ']'; fi; "
        val loop = if (target != null)
            // A fresh daemon marker means the launcher exited but a
            // daemonized child still runs: keep waiting on it.
            "while [ \$n -lt $waitSeconds ]; do " +
                "if [ -f ${sshQuote(target)} ] && [ -z \"\$(find ${sshQuote(".harness/ssh-jobs/$id/output.log.daemon")} -mmin -2 2>/dev/null)\" ]; then break; fi; " +
                "sleep 2; n=\$((n+2)); " + sample + "done; "
        else
            "while [ \$n -lt $waitSeconds ]; do r=0; for d in .harness/ssh-jobs/[0-9]*; do [ -d \"\$d\" ] || continue; " +
                "if [ -n \"\$(find \"\$d/output.log.daemon\" -mmin -2 2>/dev/null)\" ]; then r=1; " +
                "elif [ ! -f \"\$d/exit\" ] && [ -f \"\$d/pid\" ] && kill -0 \"\$(cat \"\$d/pid\" 2>/dev/null)\" 2>/dev/null; then r=1; fi; done; " +
                "[ \$r -eq 0 ] && break; sleep 2; n=\$((n+2)); " + sample + "done; "
        prefix + loop + suffix
    } else ""
    val only = id?.toString() ?: ""
    val tailSegment = if (logTailChars > 0)
        "if [ \$alloc -gt 0 ]; then tail -c \$alloc \"\$d/output.log\" 2>/dev/null; fi; " else ""
    // Prune rules, each reported: exited past retention or beyond the
    // newest retainedExited; dead pid with no exit record past the
    // grace day; orphan dir (no pid, no exit) past the grace day.
    // Running and recent dirs are never touched, and only numeric dirs
    // under .harness/ssh-jobs are eligible at all.
    return guard + wait + bgLogRotateShellFunction() + "; " +
        "only='$only'; budget=24000; remaining=\$budget; trimmed=0; kept_exited=0; " +
        "for d in \$(ls -td .harness/ssh-jobs/[0-9]* 2>/dev/null); do [ -d \"\$d\" ] || continue; " +
        "b=\${d##*/}; case \"\$b\" in ''|*[!0-9]*) continue;; esac; " +
        "if [ -n \"\$only\" ] && [ \"\$b\" != \"\$only\" ]; then continue; fi; " +
        "state=unknown; p=''; " +
        "if [ -n \"\$(find \"\$d/output.log.daemon\" -mmin -2 2>/dev/null)\" ]; then state=daemonized; " +
        "elif [ -f \"\$d/output.log.daemon\" ]; then state=daemonized-unverified; " +
        "elif [ -f \"\$d/exit\" ]; then state=exited; " +
        "elif [ -f \"\$d/pid\" ]; then p=\$(cat \"\$d/pid\" 2>/dev/null); " +
        "case \"\$p\" in ''|*[!0-9]*) state=orphan;; *) " +
        "if kill -0 \"\$p\" 2>/dev/null; then state=running; else state=dead; fi;; esac; " +
        "else state=orphan; fi; " +
        "prune=''; " +
        "if [ -z \"\$only\" ]; then " +
        "if [ \"\$state\" = exited ]; then kept_exited=\$((kept_exited+1)); " +
        "if [ -n \"\$(find \"\$d/exit\" -mmin +$exitedRetentionMinutes 2>/dev/null)\" ]; then prune='exited over 7 days ago'; " +
        "elif [ \$kept_exited -gt $retainedExited ]; then prune='exited, beyond newest $retainedExited retained'; fi; " +
        "elif [ \"\$state\" = dead ] && [ -n \"\$(find \"\$d/pid\" -mmin +$deadGraceMinutes 2>/dev/null)\" ]; then prune=\"dead pid \$p, no exit record, over 1 day old\"; " +
        "elif [ \"\$state\" = orphan ] && [ -n \"\$(find \"\$d\" -maxdepth 0 -mmin +$deadGraceMinutes 2>/dev/null)\" ]; then prune='orphaned job dir (no pid or exit record), over 1 day old'; fi; " +
        "fi; " +
        "if [ -n \"\$prune\" ]; then " +
        "if rm -rf -- \"\$d\" 2>/dev/null; then echo \"[pruned remote job \$b: \$prune]\"; " +
        "else echo \"[could not prune remote job \$b (\$prune); left as-is]\"; fi; continue; fi; " +
        "if [ \"\$state\" != running ] && [ \"\$state\" != daemonized ]; then harness_bg_rotate \"\$d/output.log\"; fi; " +
        "printf '[%s] ' \"\$b\"; " +
        "if [ \"\$state\" = daemonized ]; then printf 'daemonized: launcher exited '; cat \"\$d/exit\" 2>/dev/null || echo unknown; echo 'a process still holds the log (monitor capping it; bg_kill stops it)'; " +
        "elif [ \"\$state\" = daemonized-unverified ]; then printf 'daemonized?: launcher exited '; cat \"\$d/exit\" 2>/dev/null || echo unknown; echo 'monitor heartbeat stale so the daemon may have ended; bg_kill tries its log holders'; " +
        "elif [ \"\$state\" = exited ]; then printf 'exited '; cat \"\$d/exit\"; " +
        "elif [ \"\$state\" = running ]; then echo running; " +
        "elif [ \"\$state\" = dead ]; then echo \"unknown or stopped (pid \$p not running, no exit record)\"; " +
        "else echo 'unknown or stopped'; fi; " +
        "m=\$(head -n 1 \"\$d/output.log\" 2>/dev/null); " +
        "case \"\$m\" in '[log rotated: dropped '*) printf '%s\\n' \"\$m\";; esac; " +
        "sz=\$(wc -c < \"\$d/output.log\" 2>/dev/null | tr -d ' \\t'); " +
        "case \"\$sz\" in ''|*[!0-9]*) sz=0;; esac; " +
        "if [ \"\$sz\" -gt $BG_LOG_CAP_BYTES ]; then echo \"[log: \$sz bytes, over the $BG_LOG_CAP_BYTES-byte cap]\"; fi; " +
        "alloc=$logTailChars; " +
        "if [ -z \"\$only\" ]; then if [ \$alloc -gt \$remaining ]; then alloc=\$remaining; fi; " +
        "if [ \$alloc -lt $logTailChars ]; then trimmed=1; fi; remaining=\$((remaining-alloc)); fi; " +
        tailSegment +
        "printf '\\n'; done; " +
        "if [ \$trimmed -eq 1 ]; then echo '[log tails trimmed to a 24000-char total, newest first; pass id=<id> for the full tail of one job]'; fi"
}
