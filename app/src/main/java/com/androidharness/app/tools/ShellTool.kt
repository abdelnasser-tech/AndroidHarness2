package com.androidharness.app.tools

import com.androidharness.app.data.env.ExecutionTier
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.data.env.ShellTierRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

private const val MAX_OUTPUT_CHARS = 100_000

class ShellTool(
    private val linuxEnv: LinuxEnvironmentManager,
    private val router: ShellTierRouter,
) : Tool {
    override val name = "shell"
    override val description =
        "Run a shell command on the device. Uses SSH for an SSH workspace; " +
        "otherwise follows the selected Auto, Normal, Shizuku, Root or Both access mode: " +
        "a full Linux userspace (bash, git, python, node…) as the app when installed, " +
        "Shizuku/Shevery or the app's built-in Wireless ADB shell (same ADB-shell privileges plus the same toolchain) when connected, " +
        "or direct root when requested. App-workspace development uses the app UID by default. Choose access=\"shizuku\" for Android system commands; it pins Shizuku, Shevery or the built-in Wireless ADB shell. In Both mode other ordinary commands use the privileged shell and " +
        "access=\"root\" uses the direct root service, so both can be used in the same task. " +
        "If the active workspace is a picked folder (SAF), the command runs in the app's shell " +
        "workspace and a note is added. Returns the exit code plus captured stdout and stderr " +
        "as separate sections; output written before a timeout is preserved. " +
        "Long or network commands must print substantial novel progress output (unbuffered, e.g. python3 -u): " +
        "an advancing progress fraction or percent (progress: 10/100, 25%) or a few hundred chars of new output " +
        "per minute. A short repeated heartbeat line alone does not reset the hang guard. For network scripts " +
        "expected over ~60s prefer shell_background and wait; a command with no meaningful output and no CPU " +
        "progress is hang-killed well before its timeout. " +
        "pipefail is on where the shell supports it, so a pipeline fails if any stage fails; set +o pipefail opts out. " +
        "Exit 141 (SIGPIPE) with captured stdout from a truncating pipe consumer (head, grep -m) is reported as success with truncated output, not a failure. " +
        "A final grep/rg stage finding no matches (exit 1, or exit 2 with no grep error on stderr) is likewise informational success, not a failure of earlier output; no need to append || true for that. " +
        "Never run bare dumpsys or dumpsys | head: full dumpsys took 48.9s on device. Scope it: dumpsys package <pkg>, dumpsys activity activities, dumpsys window windows, or dumpsys <service> with a grep -m limit."
    override val parametersSchema = Schema.obj(
        mapOf(
            "command" to Schema.string("The shell command to run."),
            "access" to Schema.string("auto (default), shizuku, or root. App-workspace development uses the app UID by default. Choose shizuku for Android system commands; this explicitly pins the privileged shell (Shizuku, Shevery or the app's built-in Wireless ADB) and never falls back to root or the app UID. In Both mode auto uses the privileged shell and root uses the direct root service. Root requires a verified root-capable backend and project permission; it never falls back to non-root execution."),
            "cwd" to Schema.string(
                "Working directory relative to the workspace root (default: the root). " +
                    "Use it instead of 'cd dir && …' chains.",
            ),
            "timeout_seconds" to Schema.integer("Kill the command after this many seconds. Defaults to 120, max 600."),
        ),
        required = listOf("command"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val rawCommand = args["command"]?.jsonPrimitive?.content
                ?: throw ToolFailure("Missing required argument: command")
            val remote = ctx.workspace as? com.androidharness.app.workspace.SshFs
            validateShellAccess(args["access"]?.jsonPrimitive?.content, remote != null)
            val root = remote?.root?.let { File(it) } ?: ctx.workspace.shellRoot
                ?: throw ToolFailure(
                    "This workspace has no real filesystem path, so the shell cannot run here. " +
                        "Switch to a device folder or the app workspace (Settings → Workspace).",
                )
            val cwd =
                if (remote != null) File(remote.commandPath(args["cwd"]?.jsonPrimitive?.content ?: "."))
                else resolveShellWorkingDirectory(args["cwd"]?.jsonPrimitive?.content, root, ctx.sandboxOff)

            // Full access skips the denylist re-check; the engine already
            // gated this call against the same policy.
            val deny = if (ctx.sandboxOff) null else ShellPolicy.denyReason(rawCommand, root, cwd, ctx.skills?.folders().orEmpty())
            if (deny != null) {
                return@withContext ToolResult(false, deny)
            }

            val requestedTimeout = args["timeout_seconds"]?.jsonPrimitive?.intOrNull
            val timeoutSec = (requestedTimeout ?: 120).coerceIn(1, 600)

            // Auto-append --no-bin-links for npm install on shared storage (symlinks unsupported).
            val (command, notes) = if (remote != null) {
                // Syntax-check guard runs on the remote host too; shebang
                // lookup is local-only, so cwd is null there.
                ShellScriptSyntaxGuard.prepare(rawCommand, null) to null
            } else run {
                val (afterNpm, npmNote) = NpmOnSharedStorage.prepare(rawCommand, cwd)
                // Bug 4 fix: retarget workspace tar extractions to the
                // exec-capable scratch dir so symlinks/exec bits survive.
                val (afterTar, tarNote) = ExecScratchRouting.prepare(afterNpm, cwd)
                // Block executing a shell script whose syntax is broken
                // (e.g. inline # comment mid-case) instead of running it.
                val guarded = ShellScriptSyntaxGuard.prepare(afterTar, cwd)
                guarded to listOfNotNull(npmNote, tarNote).joinToString("\n").ifBlank { null }
            }

            val piped = ShellPipefail.wrap(command)
            ctx.onToolProgress(com.androidharness.app.agent.ToolProgressInfo(
                if (remote != null) "SSH shell starting" else "Shell starting", processAlive = null))
            val res = if (remote != null) remote.run(piped, cwd.path, timeoutSec * 1000, MAX_OUTPUT_CHARS * 2, ctx.onToolProgress)
                else router.run(PluginBinPath.prefix(ctx, piped), cwd, timeoutSec * 1000, MAX_OUTPUT_CHARS * 2, ctx.onToolProgress)

            val isSymlink = rawCommand.contains("ln ") && (rawCommand.contains("-s") || rawCommand.contains("--symbolic"))
            val hasSymlinkError = isSymlink && (res.exitCode != 0 || res.rawOutput.contains("Permission denied", true) || res.rawStderr.contains("Permission denied", true) || res.rawOutput.contains("Operation not permitted", true) || res.rawStderr.contains("Operation not permitted", true))

            // Cleanup only for a single ln invocation: a compound command
            // (; && || | newline) may have created that file itself, and
            // deleting on a guessed last token could remove real work.
            val singleLn = !rawCommand.any { it in ";|\n" } && "&&" !in rawCommand && "||" !in rawCommand
            if (isSymlink && remote == null && singleLn && hasSymlinkError) {
                val tokens = ShellPolicy.extractTokens(rawCommand)
                val lastToken = tokens.lastOrNull()?.trim()
                if (!lastToken.isNullOrEmpty() && !lastToken.startsWith("-")) {
                    val destFile = if (lastToken.startsWith("/")) File(lastToken) else File(cwd, lastToken)
                    if (destFile.exists() && destFile.isFile && destFile.length() == 0L && hasSymlinkError) {
                        destFile.delete()
                    }
                }
            }

            val sb = StringBuilder()
            shellTimeoutNote(requestedTimeout)?.let { sb.append(it) }
            notes?.let { sb.append(it).append('\n') }
            res.note?.let { sb.append(it).append('\n') }
            if (hasSymlinkError) {
                sb.append("[note: symlink creation failed: symlink not supported/allowed on this filesystem]\n")
            }
            // Access refusals come back as an unstarted toybox result (exit -1, nothing on stdout);
            // they are policy, not a broken bash, so they get no fallback note.
            val refused = res.exitCode == -1 && res.rawOutput.isEmpty() && !res.timedOut
            if (res.tier == ExecutionTier.TOYBOX && !refused && linuxEnv.bashExecutable() != null) {
                sb.append("[note: fell back to toybox sh, launching the Linux bash failed on this device]\n")
            }
            if (res.tier == ExecutionTier.PRIVILEGED) {
                sb.append("[note: ran through the privileged shell; the access receipt identifies the provider and verified UID]\n")
            }
            if (res.idleTimedOut) sb.append(
                "[hang guard: killed after no output and no CPU progress for " +
                "${com.androidharness.app.data.env.HangGuard.idleLimitMs(timeoutSec * 1000L) / 1000}s " +
                "(total timeout was ${timeoutSec}s); output below is what was written before the kill. " +
                "Do not retry unchanged: add substantial progress output (short heartbeats alone do not reset it), " +
                "use one shorter bounded check, " +
                (longSleepSeconds(rawCommand)?.let {
                    "split the ${it}s sleep sampling into chunks of at most 60s " +
                        "with an advancing progress: elapsed/total line and the " +
                        "sample between chunks, "
                } ?: "") +
                "or run it with shell_background and wait once with bg_list wait_seconds]\n")
            else if (res.timedOut) sb.append(if (res.tier == ExecutionTier.TERMUX_SSH)
                "[SSH channel closed after ${timeoutSec}s timeout; inspect Termux before retrying modifying commands]\n"
                else "[killed after ${timeoutSec}s timeout; output below is what was written before the kill]\n")
            val sigpipeTruncated = shellSigpipeTruncated(
                rawCommand, res.exitCode, res.rawOutput, res.timedOut)
            if (sigpipeTruncated) sb.append(shellSigpipeNote(rawCommand)).append('\n')
            // A final grep/rg matching nothing is informational, not a
            // failure of the compound command before it (device: raw
            // "exit code: 2" after fine output). The exit code line
            // stays truthful; only ok and the plain note change.
            val noMatch = shellExitNoMatchInformational(
                rawCommand, res.exitCode, res.rawStderr, res.timedOut)
            sb.append("exit code: ").append(if (res.timedOut) "killed (timeout)" else if (hasSymlinkError && res.exitCode == 0) 1 else res.exitCode).append('\n')
            if (!res.timedOut && !sigpipeTruncated) {
                exitCodeExplanation(res.exitCode, rawCommand, res.rawStderr, cwd.absolutePath)
                    ?.let { sb.append(it).append('\n') }
            }
            // Unconditional chains (; / newline / heredoc follow-ups)
            // keep running after a stage fails; name that instead of
            // letting later missing-file errors read as new failures.
            // Result-tail annotation only: no execution-semantics or
            // tool-description (cache-prefix) change.
            var maskedChainFailure = false
            if (!res.timedOut && !sigpipeTruncated && !noMatch) {
                shellChainFailureNote(rawCommand, res.exitCode, res.rawStderr, res.rawOutput)
                    ?.let { note ->
                        maskedChainFailure = res.exitCode == 0 && !note.contains("masked and unknown")
                        sb.append(note).append('\n')
                    }
            }
            val out = res.rawOutput.trimEnd()
            val err = res.rawStderr.trimEnd()
            // Capture itself is capped per stream (head+tail, middle
            // dropped by the gobbler; byte limiters drop the tail),
            // so a capped stream's true total is not the captured
            // length. Runners now report truncation + true totals;
            // the length heuristic remains only for runners that
            // report neither (an old user-service process).
            val outCaptured = shellCaptureFloor(
                res.stdoutTruncated, res.stdoutTotalChars, res.rawOutput.length, MAX_OUTPUT_CHARS * 2)
            val errCaptured = shellCaptureFloor(
                res.stderrTruncated, res.stderrTotalChars, res.rawStderr.length, MAX_OUTPUT_CHARS * 2)
            if (out.isNotEmpty()) sb.append("stdout (JSON string): ").append(kotlinx.serialization.json.JsonPrimitive(out.truncated(outCaptured))).append('\n')
            if (err.isNotEmpty()) sb.append("stderr (JSON string): ").append(kotlinx.serialization.json.JsonPrimitive(err.truncated(errCaptured))).append('\n')
            val stderrFooter = stderrErrorFooter(res.exitCode, err)
            if (stderrFooter != null) sb.append(stderrFooter).append('\n')
            // v4.1-152 structured errors: a wrapper exit 0 never masks a
            // non-zero child stage (python_rc=1 and friends), and a
            // classified failure names transient vs terminal plus the
            // safest next read-only probe. Result tail only.
            val maskedChild = if (res.timedOut) null else
                ShellErrorClassifier.maskedChildFailure(res.exitCode, out, err, rawCommand)
            if (maskedChild != null) sb.append(maskedChild).append('\n')
            val classified = if (res.timedOut || sigpipeTruncated || noMatch) null else
                ShellErrorClassifier.classify(
                    rawCommand, if (maskedChild != null) 1 else res.exitCode, out, err)
            if (classified != null &&
                (res.exitCode != 0 || maskedChild != null)) {
                sb.append(classified.note()).append('\n')
            }
            // FileNotFoundError typo suggestion fires even on exit 0:
            // a trailing command (date, echo) can mask the traceback.
            if (!res.timedOut) {
                ShellErrorClassifier.fileNotFoundTypoNote(rawCommand, out, err)
                    ?.let { sb.append(it).append('\n') }
            }
            if (out.isEmpty() && err.isEmpty()) sb.append("(no output)")
            val automationVerdict = AutomationValidity.inspect(
                rawCommand, out + "\n" + err)
            automationVerdict?.lines?.forEach { sb.append('\n').append(it) }
            val shellOk = automationVerdict == null && maskedChild == null && shellResultOk(
                timedOut = res.timedOut, exitCode = res.exitCode,
                sigpipeTruncated = sigpipeTruncated, noMatch = noMatch,
                hasSymlinkError = hasSymlinkError,
                maskedChainFailure = maskedChainFailure, stderr = err)
            ToolResult(
                ok = shellOk,
                output = sb.toString().trimEnd(),
                error = if (shellOk) null else ToolError(
                    if (res.timedOut) "timeout" else "shell_exit",
                    classified?.retryability ?: ToolRetryability.AFTER_CHANGE,
                    "change the command, arguments, or state before retrying"),
            )
        }

    private fun String.truncated(capturedChars: Int?): String =
        shellOutputTruncated(this, MAX_OUTPUT_CHARS, capturedChars)
}

/**
 * Shell stdout/stderr cap with a loud marker. The bare "[truncated]"
 * it replaced let the model claim an entry was missing from output it
 * had only seen part of (device, 4.1-78: a truncated APPS line read as
 * a missing package, burning a card + verification segment). Counts
 * plus the exact-count instruction make absence claims checkable.
 */
/**
 * Exit 141 = 128+SIGPIPE. With pipefail on, `dumpsys … | head` reports
 * 141 even though head got exactly what was asked for and stdout holds
 * the useful prefix (device: 48.9s, hits=0 plus PlayerActivity intent
 * handlers, reported as failure). That is truncated success, not a
 * deterministic failure: ok=true keeps it out of the loop breaker.
 * Conservative: only when stdout was captured, no timeout, and the
 * command pipes into a consumer that closes early (head, grep -m).
 * A bare 141, empty stdout, or a non-truncating pipeline stays failure.
 */
internal fun shellSigpipeTruncated(
    command: String,
    exitCode: Int,
    stdout: String,
    timedOut: Boolean,
): Boolean {
    if (exitCode != 141 || timedOut || stdout.isBlank()) return false
    // (?<!\|) as well as (?!\|): with only the lookahead, the second
    // "|" of "false || head -1 file" still matched as a pipe into
    // head, turning a fallback command into truncated success.
    return Regex("""(?<!\|)\|(?!\|)\s*(?:\S+/)?head\b""").containsMatchIn(command) ||
        Regex("""(?<!\|)\|(?!\|)\s*(?:\S+/)?grep\b[^|;]*\s(?:-m\s*\d+|--max-count[= ]\d+|-[a-zA-Z]*m\d+)""")
            .containsMatchIn(command)
}

internal fun shellSigpipeNote(command: String): String =
    "[note: exit 141 is SIGPIPE — the downstream pipe consumer (head/grep -m) " +
        "closed after taking its share, so stdout above is truncated success, not a failure. " +
        "Do not claim anything is absent beyond the shown prefix; narrow the producer instead of widening head." +
        (if (Regex("""\bdumpsys\b""").containsMatchIn(command))
            " Scope dumpsys to one service (dumpsys package <pkg>, dumpsys activity activities, " +
                "dumpsys window windows) — bare/full dumpsys took 48.9s on device."
        else "") + "]"

/**
 * Floor for a stream's true total when capture dropped output, or
 * null when nothing was dropped. A reported truncation flag is
 * authoritative — trailing-newline trimming can pull captured text
 * far under the cap, which is exactly where the old length
 * heuristic claimed an exact total. The floor is the true total
 * when the runner counted chars, else the pre-trim captured length
 * (the total provably exceeds it). Without a flag, fall back to
 * captured length at the cap (the -1 covers a surrogate pair
 * dropped at the capture cut).
 */
internal fun shellCaptureFloor(
    truncated: Boolean,
    totalChars: Long?,
    capturedLength: Int,
    captureCap: Int,
): Int? = when {
    truncated -> (totalChars ?: capturedLength.toLong())
        .coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    capturedLength >= captureCap - 1 -> captureCap
    else -> null
}

internal fun shellOutputTruncated(
    text: String,
    maxChars: Int,
    capturedChars: Int? = null,
): String {
    if (text.length <= maxChars && capturedChars == null) return text
    // Head+tail: the end of long output carries the result (final
    // counts, last errors); head-only truncation threw it away and
    // the model re-ran variants hunting for it. Never split a
    // surrogate pair at either cut: a lone surrogate serializes
    // differently per provider/wire, so replayed bytes would not
    // match the bytes first sent.
    val headCap = maxChars * 3 / 5
    val head = com.androidharness.app.core.ToolOutputText.safeHeadEnd(text, headCap)
    val tailStart = com.androidharness.app.core.ToolOutputText.safeTailStart(
        text, text.length - (maxChars - headCap))
    val tail = text.length - tailStart
    // When capture hit its own cap the captured length is only a
    // floor for the true total; claiming it as exact repeats the
    // absence-claim failure the marker exists to prevent, one
    // layer down.
    val total = if (capturedChars != null) "at least $capturedChars" else "${text.length}"
    val tailNote = if (capturedChars != null)
        " Capture was capped and the middle beyond it was dropped, not saved." else ""
    if (text.length <= maxChars) {
        return text + "\n[TRUNCATED: showing ${text.length} of $total chars — do not claim " +
            "anything is absent from this output; verify with an exact count/grep.$tailNote]"
    }
    return text.substring(0, head) +
        "\n[TRUNCATED: showing first $head and last $tail of $total chars — do not claim " +
        "anything is absent from this output; verify with an exact count/grep.$tailNote]\n" +
        text.substring(tailStart)
}

/**
 * Longest single `sleep` over 60s in a command, in seconds, or null.
 * One long silent sleep is exactly what the hang guard kills; the
 * fix named in the hang note is <=60s chunks with advancing
 * progress between samples, not a longer timeout.
 */
internal fun longSleepSeconds(command: String): Int? =
    Regex("""\bsleep\s+(\d+(?:\.\d+)?)([smh])?\b""")
        .findAll(command)
        .map { match ->
            val value = match.groupValues[1].toDouble()
            val factor = when (match.groupValues[2]) {
                "m" -> 60.0
                "h" -> 3600.0
                else -> 1.0
            }
            (value * factor).toInt()
        }
        .filter { it > 60 }
        .maxOrNull()

/** Loud clamp: a silently coerced timeout misleads long-command planning. */
internal fun shellTimeoutNote(requested: Int?): String? = when {
    requested == null -> null
    requested > 600 -> "[note: timeout_seconds=$requested clamped to max 600; " +
        "use shell_background + bg_list wait_seconds for longer work]\n"
    requested < 1 -> "[note: timeout_seconds=$requested clamped to min 1]\n"
    else -> null
}

/** A pinned Android transport must never silently execute on an SSH host. */
internal fun validateShellAccess(access: String?, remote: Boolean) {
    require(access in listOf(null, "auto", "shizuku", "root")) { "access must be auto, shizuku or root" }
    require(!remote || access == null || access == "auto") {
        "Shizuku and direct root are Android-local. Select a local workspace for this access request; SSH commands require access=auto."
    }
}

internal fun resolveShellWorkingDirectory(raw: String?, root: File, sandboxOff: Boolean): File {
    val path = raw?.trim()?.removePrefix("./")?.takeIf { it.isNotEmpty() } ?: return root
    val canonical = (if (path.startsWith('/')) File(path) else File(root, path)).canonicalFile
    if (!sandboxOff && !canonical.toPath().startsWith(root.canonicalFile.toPath())) {
        throw ToolFailure("cwd is outside the workspace and was blocked: $path")
    }
    if (!canonical.exists()) throw ToolFailure("cwd does not exist: $path")
    if (!canonical.isDirectory) throw ToolFailure("cwd is not a directory: $path")
    return canonical
}

/**
 * Footer warning when a command exits 0 but stderr carries a hard error
 * (Traceback, No such file, Permission denied, CANNOT LINK): exit 0 is
 * only the final stage's and must not read as clean success.
 */
/**
 * Whether a shell result counts as success. Exit 0 stays success even
 * when stderr carries an expected "No such file" or "Permission
 * denied" from an intentional confirmation check (proving a retired
 * file is gone); the footer still warns. Only hard crashes on stderr
 * (Traceback, CANNOT LINK) flip exit 0 to failure, alongside the
 * existing timeout, sigpipe, no-match, symlink, and masked-chain
 * rules. Nonzero exit is unchanged failure unless sigpipe/no-match.
 */
internal fun shellResultOk(
    timedOut: Boolean,
    exitCode: Int,
    sigpipeTruncated: Boolean,
    noMatch: Boolean,
    hasSymlinkError: Boolean,
    maskedChainFailure: Boolean,
    stderr: String,
): Boolean {
    val stderr = stripHarnessAdvisoryLines(stderr)
    val hardCrash = exitCode == 0 &&
        (stderr.lineSequence().any { it.startsWith("Traceback (most recent call last)") } ||
            "CANNOT LINK" in stderr)
    return !timedOut && (exitCode == 0 || sigpipeTruncated || noMatch) &&
        !hasSymlinkError && !maskedChainFailure && !hardCrash
}

internal fun stderrErrorFooter(exitCode: Int, stderr: String): String? {
    val stderr = stripHarnessAdvisoryLines(stderr)
    if (exitCode != 0 || stderr.isBlank()) return null
    // Traceback anchors at line start so prose mentioning the word
    // does not false-warn; other markers stay substring.
    val hit = when {
        stderr.lineSequence().any { it.startsWith("Traceback (most recent call last)") } -> "Traceback"
        "No such file" in stderr -> "No such file"
        "Permission denied" in stderr -> "Permission denied"
        "CANNOT LINK" in stderr -> "CANNOT LINK"
        else -> return null
    }
    return "[stderr warning: exit code 0 but stderr contains '$hit'; " +
        "verify live state before treating this as clean success.]"
}
