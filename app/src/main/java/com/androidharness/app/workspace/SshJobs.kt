package com.androidharness.app.workspace

import com.androidharness.app.tools.ToolResult

/** Jobs and logs live with their remote workspace, including across app restarts. */
object SshJobs {
    suspend fun start(fs: SshFs, command: String): ToolResult {
        val id = (java.util.UUID.randomUUID().hashCode() and Int.MAX_VALUE).coerceAtLeast(1)
        val dir = ".harness/ssh-jobs/$id"
        val body = "echo \$\$ > ${sshQuote("$dir/pid")}\n( $command\n)\nec=\$?\nprintf '%s\\n' \"\$ec\" > ${sshQuote("$dir/exit")}\nexit \"\$ec\"\n"
        val r = fs.run(sshJobStartScript(id, dir, body), timeoutMs = 15_000, maxOutput = 4_000)
        return ToolResult(r.exitCode == 0, r.rawOutput + r.rawStderr + "\n" + r.note.orEmpty())
    }
    suspend fun list(fs: SshFs, id: Int? = null, waitSeconds: Int = 0, logTailChars: Int = 4000): ToolResult {
        val tailChars = logTailChars.coerceIn(0, 20_000)
        val script = sshJobListScript(id, waitSeconds, tailChars)
        // The output cap must fit the tail the caller asked for, or the
        // extra chars are silently cut on the way back.
        val r = fs.run(script, timeoutMs = (waitSeconds + 15) * 1000,
            maxOutput = (tailChars + 4_000).coerceAtLeast(16_000))
        return ToolResult(r.exitCode == 0, (r.rawOutput + r.rawStderr).ifBlank { "No remote jobs." })
    }
    suspend fun stop(fs: SshFs, id: Int): ToolResult {
        require(id > 0)
        val dir = ".harness/ssh-jobs/$id"
        // Validate the tracked shell's command line before signaling its group, preventing PID reuse accidents.
        val script = "[ -f '$dir/pid' ] || { echo 'Unknown remote job'; exit 1; }; " +
            "[ ! -f '$dir/exit' ] || { echo 'Already exited'; exit 0; }; " +
            "p=\$(cat '$dir/pid'); case \"\$p\" in ''|*[!0-9]*) exit 1;; esac; " +
            "ps -p \"\$p\" -o args= | grep -F '$dir/run.sh' >/dev/null || { echo 'Job identity changed or process exited; no signal sent'; exit 1; }; " +
            "kill -TERM \"-\$p\" && echo 'Stop signal sent; inspect with bg_list'"
        val r = fs.run(script, timeoutMs = 15_000, maxOutput = 4_000)
        return ToolResult(r.exitCode == 0, r.rawOutput + r.rawStderr)
    }
}

/**
 * The success echo is chained with &&, not separated by ';': a failed
 * mkdir/printf (id collision, unwritable workspace) used to still print
 * "started" and exit 0, so the model waited on a job that never existed.
 */
internal fun sshJobStartScript(id: Int, dir: String, body: String): String =
    "command -v setsid >/dev/null && command -v nohup >/dev/null || { echo 'Install setsid and nohup on the SSH host first'; exit 1; }; " +
        "mkdir -p .harness/ssh-jobs && mkdir ${sshQuote(dir)} && " +
        "printf '%s' ${sshQuote(body)} > ${sshQuote("$dir/run.sh")} && " +
        "{ nohup setsid sh ${sshQuote("$dir/run.sh")} > ${sshQuote("$dir/output.log")} 2>&1 < /dev/null & } && " +
        "echo 'Remote job $id started; inspect with bg_list. Log: $dir/output.log'"

internal fun sshJobListScript(id: Int?, waitSeconds: Int, logTailChars: Int): String {
    // One remote channel: optionally wait for the exit file, then list.
    // Bounded sleep remote-side, no model poll rounds. A named job that
    // does not exist fails fast instead of burning the whole wait budget
    // watching for an exit file that can never appear.
    val guard = if (id != null)
        "[ -d ${sshQuote(".harness/ssh-jobs/$id")} ] || { echo 'No remote job with id $id.'; exit 0; }; "
    else ""
    val wait = if (waitSeconds > 0) {
        val target = if (id != null) ".harness/ssh-jobs/$id/exit" else null
        if (target != null)
            "n=0; while [ ! -f ${sshQuote(target)} ] && [ \$n -lt $waitSeconds ]; do sleep 2; n=\$((n+2)); done; "
        else
            "n=0; while [ \$n -lt $waitSeconds ]; do r=0; for d in .harness/ssh-jobs/[0-9]*; do [ -d \"\$d\" ] && [ ! -f \"\$d/exit\" ] && r=1; done; [ \$r -eq 0 ] && break; sleep 2; n=\$((n+2)); done; "
    } else ""
    val glob = if (id != null) ".harness/ssh-jobs/$id" else ".harness/ssh-jobs/[0-9]*"
    val tail = if (logTailChars > 0) "tail -c $logTailChars \"\$d/output.log\" 2>/dev/null; " else ""
    return guard + wait + "for d in $glob; do [ -d \"\$d\" ] || continue; " +
        "printf '[%s] ' \"\${d##*/}\"; " +
        "if [ -f \"\$d/exit\" ]; then printf 'exited '; cat \"\$d/exit\"; " +
        "elif [ -f \"\$d/pid\" ] && kill -0 \"\$(cat \"\$d/pid\")\" 2>/dev/null; then echo running; " +
        "else echo 'unknown or stopped'; fi; " + tail + "printf '\\n'; done"
}
