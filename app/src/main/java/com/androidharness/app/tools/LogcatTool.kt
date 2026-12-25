package com.androidharness.app.tools

import com.androidharness.app.data.env.ShizukuManager
import com.androidharness.app.data.env.ShizukuState
import com.androidharness.app.data.env.UserServiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Built-in agent tool to read Android system and application logs.
 * When Shizuku is connected and granted, queries run under the shell UID (2000),
 * allowing full access to logs across all apps, system services, and crashes.
 * In fallback mode (no Shizuku), runs as the app UID (best-effort, app's own logs).
 */
class ReadLogcatTool(
    private val shizuku: ShizukuManager? = null,
    runner: LogcatRunner? = null,
    private val router: com.androidharness.app.data.env.ShellTierRouter? = null,
) : Tool {
    private val runner: LogcatRunner = runner ?: DefaultLogcatRunner(shizuku, router)
    override val name = "read_logcat"
    override val description =
        "Read recent Android logcat logs with optional filtering by log level, tag, package name, buffer, or keyword. " +
        "Useful for debugging Android app crashes, ANRs, runtime exceptions, and system events. " +
        "When Shizuku is running and granted, captures device-wide logs; otherwise captures logs available to the app."

    override val parametersSchema = Schema.obj(
        mapOf(
            "lines" to Schema.integer("Number of recent log lines to retrieve (default 100, max 1000)."),
            "level" to Schema.string("Minimum log level: V (Verbose), D (Debug), I (Info), W (Warn), E (Error), F (Fatal). Default is V."),
            "tag" to Schema.string("Filter logs by specific tag (e.g., 'AndroidRuntime', 'ActivityManager', or custom app tag)."),
            "package_name" to Schema.string("Filter logs by Android package name (e.g., 'com.example.app'). Resolves its PID if running or filters matching log lines."),
            "buffer" to Schema.string("Logcat ring buffer to read from: 'main', 'system', 'crash', 'events', 'radio', 'all', or 'default'. Default is 'default' (main, system, crash)."),
            "filter" to Schema.string("Case-insensitive keyword/substring to filter the output lines."),
        ),
    )

    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val requestedLines = args["lines"]?.jsonPrimitive?.intOrNull ?: 100
            if (requestedLines < 1) throw ToolFailure("lines must be greater than 0.")
            val linesCount = requestedLines.coerceAtMost(MAX_LINES)
            val level = parseLevel(args["level"]?.jsonPrimitive?.content)
            val tag = args["tag"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            val pkg = args["package_name"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            val buffer = args["buffer"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            val filter = args["filter"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }

            val query = LogcatQuery(
                lines = linesCount,
                level = level,
                tag = tag,
                packageName = pkg,
                buffer = buffer,
                filter = filter,
            )

            val runResult = runner.runLogcat(query)
            if (!runResult.ok) {
                return@withContext ToolResult(false, runResult.output)
            }

            var outputLines = runResult.output.lines()

            // Filter in-memory if substring requested or if package_name was provided but no PID was available
            if (!filter.isNullOrBlank()) {
                outputLines = outputLines.filter { it.contains(filter, ignoreCase = true) }
            }
            if (!pkg.isNullOrBlank() && runResult.pid == null) {
                // If we couldn't resolve PID, do best-effort text matching for package name
                outputLines = outputLines.filter { it.contains(pkg, ignoreCase = true) }
            }

            // Cap lines to requested count after post-filtering
            val finalLines = if (outputLines.size > linesCount) {
                outputLines.takeLast(linesCount)
            } else {
                outputLines
            }

            val truncatedOutput = finalLines.joinToString("\n").trim()
            val prefixNote = buildString {
                if (requestedLines > MAX_LINES) append("[Requested $requestedLines lines; limited to $MAX_LINES. Narrow the filters for more specific results.]\n")
                if (runResult.tierNote != null) {
                    append(runResult.tierNote)
                    append("\n")
                }
                if (pkg != null) {
                    if (runResult.pid != null) {
                        append("[filtered by PID ${runResult.pid} for package $pkg]\n")
                    } else {
                        append("[package $pkg is not currently running; matched text occurrences]\n")
                    }
                }
            }

            val finalOutput = if (truncatedOutput.isBlank()) {
                "${prefixNote}No matching logcat entries found for query: lines=$linesCount, level=$level" +
                    (if (tag != null) ", tag=$tag" else "") +
                    (if (pkg != null) ", package=$pkg" else "") +
                    (if (buffer != null) ", buffer=$buffer" else "") +
                    (if (filter != null) ", filter='$filter'" else "")
            } else {
                prefixNote + truncatedOutput
            }

            ToolResult(true, if (finalOutput.length <= MAX_OUTPUT_CHARS) finalOutput else
                finalOutput.take(MAX_OUTPUT_CHARS) + "\n[Output limited to $MAX_OUTPUT_CHARS characters; narrow the filters or requested lines.]")
        }

    private fun parseLevel(raw: String?): String {
        val upper = raw?.trim()?.uppercase() ?: return "V"
        return when (upper) {
            "V", "VERBOSE" -> "V"
            "D", "DEBUG" -> "D"
            "I", "INFO" -> "I"
            "W", "WARN", "WARNING" -> "W"
            "E", "ERROR" -> "E"
            "F", "FATAL" -> "F"
            else -> throw ToolFailure("Invalid log level '$raw'. Use V, D, I, W, E, or F.")
        }
    }

    companion object {
        const val MAX_LINES = 1000
        const val MAX_OUTPUT_CHARS = 65536
    }
}

data class LogcatQuery(
    val lines: Int,
    val level: String,
    val tag: String? = null,
    val packageName: String? = null,
    val buffer: String? = null,
    val filter: String? = null,
)

data class LogcatRunResult(
    val ok: Boolean,
    val output: String,
    val pid: String? = null,
    val tierNote: String? = null,
)

interface LogcatRunner {
    suspend fun runLogcat(query: LogcatQuery): LogcatRunResult
}

class DefaultLogcatRunner(
    private val shizuku: ShizukuManager?,
    private val router: com.androidharness.app.data.env.ShellTierRouter? = null,
) : LogcatRunner {

    override suspend fun runLogcat(query: LogcatQuery): LogcatRunResult {
        if (router?.deviceAccess != null) {
            fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
            val cwd = java.io.File("/")
            val pidResolution = query.packageName?.let { pkg ->
                val pidof = router.run("/system/bin/pidof ${quote(pkg)}", cwd, 3_000, 1024)
                logcatPidofVerdict(pidof.exitCode, pidof.timedOut, pidof.rawOutput, pidof.rawStderr)
            } ?: LogcatPidResolution(null, null)
            val cmdArgs = buildLogcatArgs(query, pidResolution.pid)
            val result = router.run(cmdArgs.joinToString(" ", transform = ::quote), cwd, 15_000, ReadLogcatTool.MAX_OUTPUT_CHARS)
            return logcatRunResult(
                exitCode = result.exitCode, timedOut = result.timedOut,
                stdout = result.rawOutput, stderr = result.rawStderr,
                pid = pidResolution.pid, pidProblem = pidResolution.problem,
                tierNote = result.note,
                expectedPipeline = cmdArgs.firstOrNull() == "/system/bin/sh",
                captureTruncated = result.stdoutTruncated || result.stderrTruncated,
            )
        }
        val isPrivileged = shizuku != null &&
            shizuku.state.value == ShizukuState.GRANTED &&
            shizuku.serviceState.value.isReady

        // Resolve PID for package if specified. Only pidof exit 1 with
        // no pid means "not running"; any other failure leaves the PID
        // unknown and the result partial, never a false not-running.
        val pidResolution = if (!query.packageName.isNullOrBlank()) {
            resolvePid(query.packageName, isPrivileged)
        } else LogcatPidResolution(null, null)

        val cmdArgs = buildLogcatArgs(query, pidResolution.pid)

        return if (isPrivileged) {
            runPrivilegedLogcat(cmdArgs, pidResolution)
        } else {
            runLocalLogcat(cmdArgs, pidResolution)
        }
    }

    private suspend fun resolvePid(packageName: String, isPrivileged: Boolean): LogcatPidResolution {
        val pidCmd = arrayOf("/system/bin/pidof", packageName)
        if (isPrivileged) {
            val result = shizuku?.runPrivileged(pidCmd, env = null, dir = null, timeoutMs = 3_000, maxBytes = 256)
                ?: return LogcatPidResolution(null,
                    "pidof runner unavailable; package PID unknown")
            return logcatPidofVerdict(result.exitCode, result.timedOut, result.output, result.stderr)
        }
        return runCatching {
            val result = runLocalProcessBounded(pidCmd.toList(), timeoutMs = 2_000, maxChars = 256)
            logcatPidofVerdict(result.exitCode ?: -1, result.timedOut, result.stdout, result.stderr)
        }.getOrElse {
            LogcatPidResolution(null, "pidof could not run (${it.message}); package PID unknown")
        }
    }

    internal fun buildLogcatArgs(query: LogcatQuery, pid: String?, binDir: String = "/system/bin"): List<String> {
        val hasFilters = !query.tag.isNullOrBlank() ||
            query.level != "V" ||
            !query.filter.isNullOrBlank() ||
            !query.packageName.isNullOrBlank()

        if (!hasFilters) {
            val args = mutableListOf("$binDir/logcat", "-d", "-t", query.lines.toString())
            if (!query.buffer.isNullOrBlank() && query.buffer != "default") {
                args.addAll(listOf("-b", query.buffer))
            }
            return args
        }

        val logcatArgs = mutableListOf("$binDir/logcat", "-d")
        if (!query.buffer.isNullOrBlank() && query.buffer != "default") {
            logcatArgs.addAll(listOf("-b", query.buffer))
        }
        if (pid != null) {
            logcatArgs.add("--pid=$pid")
        }
        val filterspec = when {
            !query.tag.isNullOrBlank() -> listOf("${query.tag}:${query.level}", "*:S")
            query.level != "V" -> listOf("*:${query.level}")
            else -> emptyList()
        }
        logcatArgs.addAll(filterspec)

        val f1 = query.filter.orEmpty()
        val f2 = if (pid == null && !query.packageName.isNullOrBlank()) query.packageName else ""

        // Per-stage status, not just logcat's: the old epilogue exited
        // PIPESTATUS[0], so a grep error (2) or tail failure was masked
        // by a healthy logcat. PIPESTATUS is captured in one expansion
        // (mksh and bash both provide it; the inner shell is always
        // /system/bin/sh), reported on stderr under a marker the Kotlin
        // side parses, and the script exit is the first bad stage.
        // A grep exit 1 is no-matches, informational like the shell
        // tool's final-grep rule. No PIPESTATUS at all is unknown
        // stage status and fails instead of masking.
        val script = "lines=\$1; f1=\$2; f2=\$3; shift 3; " +
            "if [ -n \"\$f1\" ] && [ -n \"\$f2\" ]; then names='logcat grep grep tail'; " +
            "\"\$@\" | $binDir/grep -F -i -- \"\$f1\" | $binDir/grep -F -i -- \"\$f2\" | $binDir/tail -n \"\$lines\"; " +
            "elif [ -n \"\$f1\" ]; then names='logcat grep tail'; " +
            "\"\$@\" | $binDir/grep -F -i -- \"\$f1\" | $binDir/tail -n \"\$lines\"; " +
            "elif [ -n \"\$f2\" ]; then names='logcat grep tail'; " +
            "\"\$@\" | $binDir/grep -F -i -- \"\$f2\" | $binDir/tail -n \"\$lines\"; " +
            "else names='logcat tail'; " +
            "\"\$@\" | $binDir/tail -n \"\$lines\"; " +
            "fi; " +
            "set -- \"\${PIPESTATUS[@]}\"; " +
            "if [ \$# -eq 0 ]; then printf '%s\\n' '$LOGCAT_STAGE_MARKER unknown' >&2; exit 1; fi; " +
            "status=''; verdict=0; " +
            "for name in \$names; do code=\${1:-unknown}; if [ \$# -gt 0 ]; then shift; fi; " +
            "status=\"\$status \$name:\$code\"; " +
            "case \"\$name:\$code\" in grep:1) ;; *:0) ;; *) " +
            "if [ \$verdict -eq 0 ]; then case \"\$code\" in ''|*[!0-9]*) verdict=1;; *) verdict=\$code;; esac; fi;; esac; done; " +
            "if [ \$# -gt 0 ]; then status=\"\$status extra:\$*\"; if [ \$verdict -eq 0 ]; then verdict=1; fi; fi; " +
            "printf '$LOGCAT_STAGE_MARKER%s\\n' \"\$status\" >&2; exit \$verdict"

        return listOf(
            "/system/bin/sh",
            "-c",
            script,
            "_",
            query.lines.toString(),
            f1,
            f2,
        ) + logcatArgs
    }

    private suspend fun runPrivilegedLogcat(
        args: List<String>, pidResolution: LogcatPidResolution,
    ): LogcatRunResult {
        val result = shizuku?.runPrivileged(
            args.toTypedArray(),
            env = null,
            dir = null,
            timeoutMs = 15_000,
            maxBytes = ReadLogcatTool.MAX_OUTPUT_CHARS,
        ) ?: return LogcatRunResult(false, "Shizuku runner returned no result.")
        return logcatRunResult(
            exitCode = result.exitCode, timedOut = result.timedOut,
            stdout = result.output, stderr = result.stderr,
            pid = pidResolution.pid, pidProblem = pidResolution.problem,
            tierNote = null,
            expectedPipeline = args.firstOrNull() == "/system/bin/sh",
            captureTruncated = result.stdoutTruncated || result.stderrTruncated,
        )
    }

    private fun runLocalLogcat(args: List<String>, pidResolution: LogcatPidResolution): LogcatRunResult {
        return try {
            val result = runLocalProcessBounded(
                args, timeoutMs = 15_000, maxChars = ReadLogcatTool.MAX_OUTPUT_CHARS)
            logcatRunResult(
                exitCode = result.exitCode ?: -1, timedOut = result.timedOut,
                stdout = result.stdout, stderr = result.stderr,
                pid = pidResolution.pid, pidProblem = pidResolution.problem,
                tierNote = "[note: running without Shizuku privileges; modern Android only permits reading this app's own logs. Connect Shizuku in Settings → Terminal for device-wide logcat]",
                expectedPipeline = args.firstOrNull() == "/system/bin/sh",
                captureTruncated = result.stdoutTruncated || result.stderrTruncated,
            )
        } catch (e: Exception) {
            LogcatRunResult(
                ok = false,
                output = "Failed to run logcat: ${e.message}",
            )
        }
    }
}

internal const val LOGCAT_STAGE_MARKER = "__AH2_LOGCAT_STAGES__"

internal data class LogcatPidResolution(val pid: String?, val problem: String?)

/**
 * pidof honesty: exit 0 with a pid is running, exit 1 with no pid is
 * not running, everything else (other codes, timeout, exit 0 with no
 * pid, a pid printed on a failing exit) is unknown. Unknown must not
 * be reported as "not currently running".
 */
internal fun logcatPidofVerdict(
    exitCode: Int, timedOut: Boolean, stdout: String, stderr: String,
): LogcatPidResolution {
    val pid = stdout.trim().split(Regex("\\s+"))
        .firstOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
    return when {
        !timedOut && exitCode == 0 && pid != null -> LogcatPidResolution(pid, null)
        !timedOut && exitCode == 1 && pid == null -> LogcatPidResolution(null, null)
        else -> LogcatPidResolution(null,
            "pidof ${if (timedOut) "timed out" else "exited $exitCode"}" +
                (if (pid != null) " after printing pid $pid" else "") +
                "; package PID unknown, output is text-matched and may be " +
                "incomplete or misattributed" +
                stderr.trim().takeIf { it.isNotEmpty() }
                    ?.let { " (pidof stderr: ${it.take(200)})" }.orEmpty())
    }
}

internal data class LogcatStageStatus(val name: String, val code: Int?)

/** Last stage-marker line in stderr, plus stderr with marker lines removed. */
internal fun parseLogcatStageStatus(stderr: String): Pair<List<LogcatStageStatus>, String> {
    var stages: List<LogcatStageStatus> = emptyList()
    val kept = mutableListOf<String>()
    for (line in stderr.lines()) {
        val trimmed = line.trim()
        if (trimmed.startsWith(LOGCAT_STAGE_MARKER)) {
            stages = trimmed.removePrefix(LOGCAT_STAGE_MARKER).trim()
                .split(Regex("\\s+")).filter { it.isNotEmpty() }.map { token ->
                    val name = token.substringBefore(':')
                    LogcatStageStatus(name, token.substringAfter(':', "").toIntOrNull())
                }
        } else {
            kept += line
        }
    }
    return stages to kept.joinToString("\n").trim()
}

/** grep exit 1 is no-matches (informational); any other nonzero or unknown stage fails. */
internal fun logcatStageFailed(stage: LogcatStageStatus): Boolean =
    !(stage.code == 0 || (stage.name == "grep" && stage.code == 1))

/**
 * One verdict for every logcat route. Partial (not ok) when the
 * runner timed out, exited nonzero, a pipeline stage failed, the
 * expected stage marker is missing, or pidof left the PID unknown.
 * Partial output keeps stdout and the cleaned stderr: the old code
 * dropped stderr whenever stdout was non-blank, hiding exactly the
 * stage error that made the result partial.
 */
internal fun logcatRunResult(
    exitCode: Int,
    timedOut: Boolean,
    stdout: String,
    stderr: String,
    pid: String?,
    pidProblem: String?,
    tierNote: String?,
    expectedPipeline: Boolean,
    captureTruncated: Boolean = false,
): LogcatRunResult {
    val (stages, cleanStderr) = parseLogcatStageStatus(stderr)
    val failedStages = stages.filter(::logcatStageFailed)
    val reasons = mutableListOf<String>()
    if (timedOut) reasons += "logcat timed out"
    if (failedStages.isNotEmpty()) {
        reasons += "pipeline stage failure (" +
            stages.joinToString(", ") { "${it.name}=${it.code?.toString() ?: "unknown"}" } + ")"
    } else if (exitCode != 0) {
        reasons += "logcat exited $exitCode"
    }
    if (expectedPipeline && stages.isEmpty() && !timedOut) {
        reasons += "pipeline stage status unknown (no stage marker)"
    }
    pidProblem?.let { reasons += it }
    val truncatedNote = if (captureTruncated)
        "[note: logcat capture was capped; some log lines were dropped]" else null
    if (reasons.isEmpty()) {
        return LogcatRunResult(
            ok = true, output = stdout, pid = pid,
            tierNote = listOfNotNull(tierNote, truncatedNote)
                .joinToString("\n").ifBlank { null },
        )
    }
    val body = buildString {
        append(stdout.trimEnd())
        if (cleanStderr.isNotEmpty()) {
            if (isNotEmpty()) append("\n")
            append("[stderr]\n").append(cleanStderr)
        }
        truncatedNote?.let {
            if (isNotEmpty()) append("\n")
            append(it)
        }
    }
    return LogcatRunResult(
        ok = false,
        output = "[partial: ${reasons.joinToString("; ")}; output may be incomplete]" +
            if (body.isEmpty()) "" else "\n$body",
        pid = pid,
        tierNote = tierNote,
    )
}

internal data class LocalProcessResult(
    val exitCode: Int?,
    val timedOut: Boolean,
    val stdout: String,
    val stderr: String,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
)

/**
 * Bounded local process: stdout and stderr drain concurrently on
 * daemon threads (the old reader left stderr undrained, so a chatty
 * stderr deadlocked against the pipe buffer, and breaking at the
 * stdout cap left the child blocked on a full pipe with no destroy).
 * Storage is capped per stream but draining continues past the cap.
 * On timeout the child is destroyed, then forcibly, each wait
 * bounded; drainer joins are bounded too.
 */
internal fun runLocalProcessBounded(
    args: List<String>, timeoutMs: Long, maxChars: Int,
): LocalProcessResult {
    val process = ProcessBuilder(args).start()
    runCatching { process.outputStream.close() }
    class Drain(val text: StringBuilder = StringBuilder()) {
        @Volatile var truncated: Boolean = false
    }
    fun drainer(stream: java.io.InputStream, drain: Drain): Thread =
        Thread {
            runCatching {
                BufferedReader(InputStreamReader(stream)).use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        synchronized(drain.text) {
                            val room = maxChars - drain.text.length
                            if (room >= read) {
                                drain.text.append(buffer, 0, read)
                            } else {
                                if (room > 0) drain.text.append(buffer, 0, room)
                                drain.truncated = true
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    val outDrain = Drain()
    val errDrain = Drain()
    val outThread = drainer(process.inputStream, outDrain)
    val errThread = drainer(process.errorStream, errDrain)
    var finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    val timedOut = !finished
    if (!finished) {
        process.destroy()
        finished = process.waitFor(500, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            finished = process.waitFor(500, TimeUnit.MILLISECONDS)
        }
    }
    outThread.join(500)
    errThread.join(500)
    return LocalProcessResult(
        exitCode = if (timedOut || !finished) null else runCatching { process.exitValue() }.getOrNull(),
        timedOut = timedOut,
        stdout = synchronized(outDrain.text) { outDrain.text.toString() },
        stderr = synchronized(errDrain.text) { errDrain.text.toString() },
        stdoutTruncated = outDrain.truncated,
        stderrTruncated = errDrain.truncated,
    )
}
