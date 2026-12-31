package com.androidharness.app.tools

/**
 * Plain explanation for shell exit codes models routinely misread.
 * Device cases: exit 141 (SIGPIPE) from piping dumpsys into head was
 * treated as a command failure; the producer was fine, the consumer
 * closed the pipe. A compound command whose final grep found no
 * matches came back as a raw "exit code: 2" even though the output
 * before it was fine, and read as a failure of the whole command.
 * 126/127 are shell conventions, 130/137/141 are 128+signal.
 * Returns null for ordinary/ambiguous codes so output stays lean:
 * a bare exit 1 or 255 means too many different things to gloss
 * without knowing which command produced it.
 */
internal fun exitCodeExplanation(code: Int): String? = when (code) {
    2 -> "[exit 2 = likely misuse: bad option/argument or syntax error; " +
        "read stderr above and fix the command, do not retry unchanged]"
    124 -> "[exit 124 = likely a timeout expired (GNU timeout or a tool limit): " +
        "the command was stopped and output above is partial]"
    125 -> "[exit 125 = likely the timeout/docker wrapper itself failed to run " +
        "the command, not the command's own result; check stderr above]"
    126 -> "[exit 126 = found but not executable: check permissions/shebang, " +
        "or invoke via its interpreter; do not retry unchanged]"
    127 -> "[exit 127 = command not found: verify the name/path or install it; " +
        "do not retry unchanged]"
    128 -> "[exit 128 = likely a git fatal error if this was git (repository, " +
        "auth, or ref problem; stderr above says which), otherwise an invalid " +
        "exit argument; do not retry unchanged]"
    130 -> "[exit 130 = SIGINT (128+2): interrupted, e.g. Ctrl+C or a cancel; " +
        "output above is partial]"
    137 -> "[exit 137 = SIGKILL (128+9): force-killed — OOM, hang guard, or " +
        "system reclaim; output above is partial, retry smaller/background]"
    141 -> "[exit 141 = SIGPIPE (128+13): the downstream consumer (head/grep -m) " +
        "closed the pipe early; the producer did not necessarily fail and output " +
        "above is truncated by the consumer. To see everything, redirect to a " +
        "file and read it, or drop the early-closing pipe stage]"
    else -> null
}


/**
 * Harness advisory lines echoed into stderr ([note: ...] from
 * preflight guards, [stderr warning: ...], [chain note: ...]) are
 * not command output. Classifiers must never scan them: the Python
 * nullable note contains "AttributeError: 'NoneType'..." verbatim,
 * so scanning raw stderr self-triggered masked-failure and
 * deterministic-error classification on clean exit-0 commands.
 */
internal fun stripHarnessAdvisoryLines(stderr: String): String =
    stderr.lineSequence().filterNot { line ->
        val t = line.trimStart()
        t.startsWith("[note:") || t.startsWith("[stderr warning:") ||
            t.startsWith("[chain note:") || t.startsWith("[hang guard:") ||
            t.startsWith("[path typo steer]") || t.startsWith("[error class:") ||
            t.startsWith("[structured error:") || t.startsWith("[route guard:")
    }.joinToString("\n")

private val grepFamily = setOf("grep", "egrep", "fgrep", "rg", "ripgrep", "ag", "ack")
private val sshFamily = setOf("ssh", "scp", "sftp", "rsync")

/**
 * Contextual explanation: the same code means different things for
 * different final commands (grep 1 = no matches, diff 1 = files
 * differ, test 1 = condition false, ssh 255 = connection failed).
 * Command parsing is heuristic — quotes, heredocs, compound
 * separators and pipelines are handled, but a full shell grammar is
 * not — so contextual notes say "likely" where the reading is not
 * certain. Falls back to the generic [exitCodeExplanation].
 */
internal fun exitCodeExplanation(
    code: Int,
    command: String,
    stderr: String,
    cwd: String? = null,
): String? {
    val stderr = stripHarnessAdvisoryLines(stderr)
    // Bad interpreter / permission on a script (device: gh invoked
    // by relative path): the shebang interpreter is missing or not
    // executable in this tier, or the file sits on noexec shared
    // storage. chmod alone does not fix a bad shebang or noexec.
    if (stderr.contains("bad interpreter", ignoreCase = true) ||
        (code == 126 && stderr.contains("Permission denied", ignoreCase = true))) {
        val where = cwd?.let { " Relative tool paths resolve against cwd $it." } ?: ""
        return "[exit $code = bad interpreter / permission denied: the script's " +
            "shebang interpreter is missing or not executable in this shell " +
            "tier, or the file is on noexec storage.$where Invoke it through " +
            "its interpreter explicitly (e.g. python3 path/to/gh, sh path/to/gh) " +
            "or use the absolute path to a known-good binary; do not retry " +
            "the relative path unchanged and do not assume chmod fixes it]"
    }
    if ((code == 126 || code == 127) && cwd != null &&
        Regex("""(^|[;&|]\s*)(\./|\.\./|[\w.-]+/)[\w./-]*""").containsMatchIn(command)) {
        return "[exit $code = relative tool path did not resolve or execute " +
            "from cwd $cwd: verify the path exists relative to that cwd, " +
            "or invoke the tool by absolute path / through its interpreter; " +
            "do not retry unchanged]"
    }
    if (Regex("""FileNotFoundError.*\b(?:ffmpeg|ffprobe)\b|\b(?:ffmpeg|ffprobe)\b.*(?:command not found|not found|No such file)""",
            RegexOption.IGNORE_CASE).containsMatchIn(stderr)) {
        return "[ffmpeg/ffprobe is not installed in this shell: do not retry " +
            "the video script unchanged and do not claim the video was " +
            "analyzed without extracted frames. Preflight with " +
            "shutil.which('ffmpeg')/shutil.which('ffprobe') (or command -v) " +
            "before frame extraction, install ffmpeg with pkg_install if " +
            "package installation is allowed here, then extract and view " +
            "real frames before describing the video]"
    }
    if (Regex("""UnicodeDecodeError:.*codec can't decode bytes? 0x[0-9a-f]+ in position \d+""",
            RegexOption.IGNORE_CASE).containsMatchIn(stderr)) {
        return "[decode error: Python strict-decoded non-UTF-8 output " +
            "(logcat/dumpsys contain it) and lost the whole capture — do not " +
            "retry text=True unchanged, and a trailing echo/SHELL_DONE is " +
            "not success. Capture bytes and decode tolerantly: " +
            "subprocess.run(..., encoding='utf-8', errors='replace') or " +
            "out.decode('utf-8', 'replace'). Cap/filter before decoding — " +
            "logcat -d -t N, dumpsys <service> | grep … | head/tail — " +
            "instead of decoding megabytes to search them]"
    }
    if (stderr.contains("No module named 'PIL'") ||
        stderr.contains("No module named \"PIL\"") ||
        stderr.contains("ModuleNotFoundError: PIL")) {
        return "[PIL/Pillow is not installed in this Python: do not retry " +
            "the image script unchanged. Preflight with python3 -c " +
            "'import PIL' before image analysis, fall back to the built-in " +
            "image tools (view/zoom/crop) or Android Bitmap paths, and only " +
            "pip install Pillow if package installation is allowed here]"
    }
    val stage = finalShellStage(command) ?: return exitCodeExplanation(code)
    val word = stage.command
    val gitSub = if (word == "git") stage.gitSubcommand else null
    val isGrep = word in grepFamily || gitSub == "grep"
    val isDiff = word == "diff" || word == "cmp" || gitSub == "diff"
    return when {
        (code == 1 || code == 2) && isGrep && isLivenessGrep(command) ->
            "[exit $code = liveness grep matched nothing: the named process/service " +
                "is absent or down, not an expected empty probe; treat the health " +
                "check as failed until a relevant rerun passes]"
        code == 1 && isGrep && stderr.isBlank() ->
            "[exit 1 = likely no matches found: the final grep/rg stage matched " +
                "nothing — informational, not a failure; output above from earlier " +
                "commands/stages still stands. Do not retry unchanged hunting for " +
                "matches that are absent]"
        code == 1 && isGrep ->
            "[exit 1 = likely grep/rg found no matches, but stderr above is not " +
                "empty, so this is not treated as purely informational; read " +
                "stderr before deciding]"
        code == 2 && isGrep && stderr.isBlank() && !stage.stderrRedirected ->
            "[exit 2 = likely no matches found: the final grep/rg stage matched " +
                "nothing and printed no grep error — informational, not a failure " +
                "of the output above, which still stands. (With pipefail an " +
                "earlier pipeline stage exiting 2 would look the same; if that " +
                "is plausible, check the stages separately.) Do not retry " +
                "unchanged hunting for matches that are absent]"
        code == 2 && isGrep && stage.stderrRedirected && stderr.isBlank() ->
            "[exit 2 from the final grep/rg stage, but its stderr was redirected " +
                "away, so no-matches cannot be told apart from a grep error " +
                "(bad pattern/option or unreadable file); not treated as " +
                "informational. Re-run without the stderr redirect to see which]"
        code == 2 && isGrep ->
            "[exit 2 = grep/rg error (bad pattern/option or unreadable file), " +
                "not merely no matches: read stderr above and fix before retrying]"
        code == 1 && isDiff ->
            "[exit 1 = differences found: diff/cmp reports differing input this " +
                "way — a result, not an error; the diff above is the answer]"
        code == 2 && isDiff ->
            "[exit 2 = diff/cmp trouble (e.g. a missing/unreadable file), not " +
                "merely differences; read stderr above]"
        code == 1 && (word == "test" || word == "[" || word == "[[") ->
            "[exit 1 = the test condition is false — a result, not an error]"
        code == 2 && (word == "test" || word == "[" || word == "[[") ->
            "[exit 2 = likely a syntax/usage error in the test expression; " +
                "read stderr above and fix before retrying]"
        code == 1 && (word == "pidof" || word == "pgrep") ->
            "[exit 1 = no matching process: pidof/pgrep found nothing — " +
                "informational, not an error]"
        code == 128 && word == "git" ->
            "[exit 128 = git fatal error (repository, auth, or ref problem): " +
                "stderr above says which; fix that, do not retry unchanged]"
        code == 255 && (word in sshFamily || word == "git") ->
            "[exit 255 = likely the ssh connection itself failed (unreachable " +
                "host, auth, or host-key check), not the remote command; check " +
                "stderr above before retrying]"
        else -> exitCodeExplanation(code)
    }
}


/** One top-level stage; [joinedBy] is the separator before it. */
internal data class ShellStage(val text: String, val joinedBy: String?)

internal fun shellStages(command: String): List<ShellStage> {
    val (rawParts, separators) =
        splitShellTopLevelWithSeparators(stripHeredocs(command), pipeline = false)
    val stages = mutableListOf<ShellStage>()
    var previousIndex = -1
    rawParts.forEachIndexed { index, part ->
        if (part.isNotBlank()) {
            val gap = if (previousIndex < 0) emptyList()
                else separators.subList(previousIndex, index)
            val joinedBy = when {
                previousIndex < 0 -> null
                gap.any { it == "&&" || it == "||" } ->
                    gap.first { it == "&&" || it == "||" }
                else -> gap.lastOrNull()
            }
            stages += ShellStage(part.trim(), joinedBy)
            previousIndex = index
        }
    }
    return stages
}

private val readOnlyVerbs = setOf(
    "echo", "printf", "true", ":", "pwd", "date", "cd", "export", "set",
    "ls", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "rg",
    "find", "stat", "file", "sha256sum", "md5sum", "readlink", "realpath",
    "basename", "dirname", "diff", "cmp", "test", "[", "[[", "pidof",
    "pgrep", "getprop", "ps", "id", "df", "du", "uname", "whoami",
    "hostname", "sort", "uniq", "cut", "tr", "uptime", "free", "sleep",
    "lsblk", "mount", "env", "printenv", "which",
)

/**
 * Effective tokens of one pipeline segment: leading assignments and
 * known wrappers (sudo/timeout/busybox/env/...) stripped, so subcommand
 * checks see `content` in `timeout 5 content query ...`, not `5`.
 * Returns the tokens from the command word on, quotes kept.
 */
private fun effectiveStageTokens(segment: String): List<String> {
    val tokens = shellTokens(segment)
    var i = 0
    while (i < tokens.size) {
        val token = tokens[i].trim('(', ')', '{', '}')
        when {
            token.isEmpty() || token in setOf("then", "do", "else", "!") -> i++
            token.matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")) -> i++
            token.startsWith(">") || token.startsWith("<") ->
                i += if (token in setOf(">", ">>", "<", "2>", "2>>", "&>")) 2 else 1
            token.substringAfterLast('/') in setOf("sudo", "command", "builtin",
                "exec", "time", "nice", "nohup", "busybox", "toybox", "env") -> {
                i++
                while (i < tokens.size &&
                    (tokens[i].startsWith("-") ||
                        tokens[i].matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")))) i++
            }
            token.substringAfterLast('/') == "timeout" -> {
                i++
                while (i < tokens.size && tokens[i].startsWith("-")) {
                    i += if (tokens[i] in setOf("-k", "-s", "--kill-after", "--signal")) 2 else 1
                }
                if (i < tokens.size) i++ // duration
            }
            token.substringAfterLast('/') == "stdbuf" -> {
                i++
                while (i < tokens.size && tokens[i].startsWith("-")) i++
            }
            else -> break
        }
    }
    if (i >= tokens.size) return emptyList()
    val head = tokens[i].trim('(', ')', '{', '}').substringAfterLast('/')
    return listOf(head) + tokens.drop(i + 1)
}

/** True when a segment redirects output to a real file (not /dev/null
 *  or an fd dup like 2>&1). Input redirects are reads. */
private fun segmentHasWriteRedirect(segment: String): Boolean {
    val tokens = shellTokens(segment)
    for ((index, token) in tokens.withIndex()) {
        if (token.startsWith("'") || token.startsWith("\"")) continue
        val bare = token in setOf(">", ">>", "1>", "1>>", "2>", "2>>", "&>", "&>>")
        if (bare) {
            val target = tokens.getOrNull(index + 1)?.trim('\'', '"')
            if (target != "/dev/null") return true
            continue
        }
        val attached = Regex("""^(?:[0-9]*|&)>>?(.+)$""").matchEntire(token)
            ?: continue
        val target = attached.groupValues[1].trim('\'', '"')
        if (target != "/dev/null" && !target.matches(Regex("&[0-9-]+"))) return true
    }
    return false
}

/**
 * Inner command of a `su -c '...'` / `sh -c '...'` segment, or null.
 * Audit sweeps run read-only probes through su; the wrapper must not
 * hide a mutating inner command, nor brand a read-only one mutating.
 */
private fun wrappedInnerCommand(segment: String): String? {
    val tokens = effectiveStageTokens(segment)
    val head = tokens.firstOrNull() ?: return null
    if (head !in setOf("su", "sh", "bash", "mksh", "dash", "ash")) return null
    val cIndex = tokens.indexOfFirst { it == "-c" || it.matches(Regex("-[A-Za-z]*c[A-Za-z]*")) }
    if (cIndex < 0) return null
    val inner = tokens.getOrNull(cIndex + 1) ?: return null
    return inner.trim().removeSurrounding("'").removeSurrounding("\"")
        .takeIf { it.isNotBlank() }
}

/**
 * Read-only command substitutions in a stage: `echo pid=$(pidof app)`,
 * `echo $(cat /sys/.../store_mode)`. Every substitution must itself be
 * read-only stages; an unknown/mutating substitution stays mutating.
 * Returns the stage with substitutions blanked, or null if any
 * substitution is not provably read-only.
 */
private fun blankReadOnlySubstitutions(stage: String): String? {
    var result = stage
    while (true) {
        val dollar = result.indexOf("$(")
        val backtick = result.indexOf('`')
        if (dollar < 0 && backtick < 0) return result
        if (dollar >= 0 && (backtick < 0 || dollar < backtick)) {
            if (result.startsWith("$((", dollar)) {
                // Arithmetic expansion reads variables, writes nothing.
                val close = result.indexOf("))", dollar + 3)
                if (close < 0) return null
                result = result.replaceRange(dollar, close + 2, "0")
                continue
            }
            var depth = 0
            var end = -1
            var i = dollar + 1
            var singleQuote = false
            var doubleQuote = false
            while (i < result.length) {
                val c = result[i]
                when {
                    singleQuote -> if (c == '\'') singleQuote = false
                    c == '\\' -> i++
                    c == '\'' && !doubleQuote -> singleQuote = true
                    c == '"' -> doubleQuote = !doubleQuote
                    !doubleQuote && c == '(' -> depth++
                    !doubleQuote && c == ')' -> {
                        depth--
                        if (depth == 0) { end = i; break }
                    }
                }
                i++
            }
            if (end < 0) return null
            val inner = result.substring(dollar + 2, end)
            if (!innerStagesReadOnly(inner)) return null
            result = result.replaceRange(dollar, end + 1, "x")
        } else {
            val close = result.indexOf('`', backtick + 1)
            if (close < 0) return null
            val inner = result.substring(backtick + 1, close)
            if (!innerStagesReadOnly(inner)) return null
            result = result.replaceRange(backtick, close + 1, "x")
        }
    }
}

private fun innerStagesReadOnly(inner: String): Boolean {
    val stages = splitShellTopLevel(inner, pipeline = false)
        .filter { it.isNotBlank() }
    return stages.isNotEmpty() && stages.all { shellStageReadOnlyOrHarmless(it) }
}

/** Conservative read-only/harmless stage classification (verdict layer).
 *
 *  Audit-sweep shapes count as read-only: semicolon stages of dumpsys,
 *  `content query`, pidof, cat, grep, head (pipelines and labels
 *  included), `cmd content query`, su/sh -c wrapping a read-only inner
 *  command, read-only command substitutions, and harmless redirects
 *  (2>/dev/null, 2>&1, >/dev/null). Mutating forms never count:
 *  content insert/update/delete/call, dumpsys set/reset/unplug/...,
 *  settings put, pm disable/enable, a redirect to a real file, or an
 *  unknown verb. */
internal fun shellStageReadOnlyOrHarmless(stage: String): Boolean {
    val blanked = blankReadOnlySubstitutions(stage) ?: return false
    val segments = splitShellTopLevel(blanked, pipeline = true)
        .filter { it.isNotBlank() }
    if (segments.isEmpty()) return false
    return segments.all { segment ->
        if (segmentHasWriteRedirect(segment)) return@all false
        val tokens = shellTokens(segment)
        if (tokens.isNotEmpty() && tokens.all {
                it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")) }) {
            return@all true
        }
        wrappedInnerCommand(segment)?.let { inner ->
            return@all innerStagesReadOnly(inner)
        }
        val head = finalShellStage(segment) ?: return@all false
        if (head.negated) return@all false
        val eff = effectiveStageTokens(segment)
        val sub = eff.getOrNull(1)?.trim('\'', '"')?.lowercase()
        when {
            head.command in readOnlyVerbs -> {
                !(head.command == "find" &&
                    Regex("-delete|-exec|-execdir|-ok|-okdir|-fprint|-fprintf|-fls").containsMatchIn(segment)) &&
                !(head.command == "date" &&
                    Regex("""\s-[a-z]*s\b|--set""").containsMatchIn(segment)) &&
                !(head.command == "mount" && eff.size > 1 &&
                    eff.drop(1).any { !it.startsWith("-") }) &&
                    !(head.command in grepFamily &&
                        segment.contains("--pre"))
            }
            head.command == "git" -> head.gitSubcommand in setOf(
                "status", "diff", "log", "show", "rev-parse",
                "ls-files", "describe", "grep") ||
                (head.gitSubcommand == "branch" &&
                    eff.drop(2).all { it in setOf("-a", "-r", "--list") })
            head.command == "settings" -> sub in setOf("get", "list")
            head.command == "pm" -> sub in setOf("list", "path", "dump")
            head.command == "service" -> sub in setOf("check", "list")
            head.command == "appops" -> sub == "get"
            // content query/read only; insert/update/delete/call mutate
            // the provider (content delete on MediaStore deletes files).
            head.command == "content" -> sub in setOf("query", "read")
            head.command == "cmd" -> {
                val service = sub
                val verb = eff.getOrNull(2)?.trim('\'', '"')?.lowercase()
                when (service) {
                    "content" -> verb in setOf("query", "read")
                    "settings" -> verb in setOf("get", "list")
                    "package" -> verb in setOf("list", "path", "dump")
                    "appops" -> verb == "get"
                    else -> false
                }
            }
            head.command == "logcat" ->
                eff.any { it == "-d" || it == "--dump" } &&
                    eff.none { it in setOf("-c", "--clear", "-f", "--file") }
            head.command == "dmesg" ->
                eff.none { it in setOf("-c", "-C", "--clear", "--read-clear") }
            head.command == "ip" -> {
                val noun = eff.drop(1).firstOrNull { !it.startsWith("-") }
                val verb = eff.drop(1).filter { !it.startsWith("-") }.getOrNull(1)
                noun in setOf("addr", "address", "link", "route", "rule") &&
                    (verb == null || verb in setOf("show", "list", "get"))
            }
            head.command == "dumpsys" -> eff.drop(1).none {
                it.trim('\'', '"').lowercase() in setOf("set", "reset", "--reset", "unplug",
                    "force-idle", "unforce", "enable", "disable", "whitelist",
                    "tempwhitelist", "kill", "clear", "put", "delete", "add",
                    "remove", "step")
            }
            else -> false
        }
    }
}

/**
 * Prior stages are attributable when each either provably failed
 * (outgoing ||: the final stage ran because it failed) or is
 * read-only/harmless, so the final exit code is the final stage's.
 */
internal fun shellPriorStagesAttributable(stages: List<ShellStage>): Boolean =
    stages.dropLast(1).indices.all { i ->
        stages[i + 1].joinedBy == "||" ||
            shellStageReadOnlyOrHarmless(stages[i].text)
    }

/**
 * True when a non-zero exit is just a final grep/rg stage finding no
 * matches: informational, reported like the SIGPIPE truncated
 * success (ok, exit code line unchanged) instead of as a failure of
 * the whole compound command. Conservative: stderr must be empty
 * (a grep error — bad pattern, missing file — writes there and
 * stays a real failure), stderr must not be redirected away (that
 * would hide exactly that error), and the stage must not be negated
 * (`! grep` inverts the meaning). Exit 1 is the standard no-match
 * code; exit 2 is accepted only with that same clean stderr, as
 * observed on device from a final grep that matched nothing.
 */
internal fun shellExitNoMatchInformational(
    command: String,
    exitCode: Int,
    stderr: String,
    timedOut: Boolean,
): Boolean {
    if (timedOut || (exitCode != 1 && exitCode != 2) ||
        stripHarnessAdvisoryLines(stderr).isNotBlank()) return false
    val stage = finalShellStage(command) ?: return false
    if (stage.negated || stage.stderrRedirected) return false
    val informational = when {
        stage.command in grepFamily ||
            (stage.command == "git" && stage.gitSubcommand == "grep") -> true
        exitCode == 1 && (stage.command in setOf("diff", "cmp", "test", "[",
            "[[", "pidof", "pgrep") ||
            (stage.command == "git" && stage.gitSubcommand == "diff")) -> true
        else -> false
    }
    if (!informational) return false
    if (isLivenessGrep(command)) return false
    val stages = shellStages(command)
    if (!shellPriorStagesAttributable(stages)) return false
    val segments = splitShellTopLevel(stages.last().text, pipeline = true)
        .filter { it.isNotBlank() }
    return segments.dropLast(1).all { shellStageReadOnlyOrHarmless(it) }
}

/**
 * Expected-probe exit 1: diff/cmp/grep reporting difference or no
 * match is a successful probe, not a deterministic failure. Diff
 * is informational only with empty stderr (after advisory
 * stripping) plus a hunk header (^\d+[acd]\d+ or ^@@) in stdout;
 * cmp needs a differ line; grep needs empty/no-match output.
 * Exit >1 (diff missing file exit 2, grep error) still flags.
 * Final stage, or explicitly captured with $? in a later stage.
 */
private fun isLivenessGrep(command: String): Boolean {
    val stages = shellStages(command)
    return stages.any { stage ->
        val segments = splitShellTopLevel(stage.text, pipeline = true)
            .filter { it.isNotBlank() }
        val commands = segments.mapNotNull { finalShellStage(it)?.command }
        val hasGrep = commands.any { it in grepFamily } ||
            segments.any { finalShellStage(it)?.gitSubcommand == "grep" }
        hasGrep && commands.any {
            it in setOf("ps", "pgrep", "pidof", "service", "dumpsys")
        }
    }
}

internal fun expectedProbeExit1(
    command: String,
    exitCode: Int,
    stdout: String,
    stderr: String,
): Boolean {
    if (stripHarnessAdvisoryLines(stderr).isNotBlank()) return false
    if (isLivenessGrep(command)) return false
    val stages = shellStages(command)
    if (stages.isEmpty()) return false
    fun probeOutput(cmd: String, gitSub: String?): Boolean = when {
        cmd == "diff" || (cmd == "git" && gitSub == "diff") ->
            stdout.lineSequence().any {
                Regex("""^\d+[acd]\d+""").containsMatchIn(it) ||
                    it.startsWith("@@")
            }
        cmd == "cmp" -> stdout.contains("differ", ignoreCase = true)
        cmd in grepFamily || (cmd == "git" && gitSub == "grep") ->
            // No-match output, allowing an explicit rc capture line.
            stdout.lineSequence().all {
                it.isBlank() || it.contains("no match", ignoreCase = true) ||
                    Regex("""^\w*rc=1$""").matches(it.trim())
            }
        else -> false
    }
    if (exitCode == 1) {
        val stage = finalShellStage(command) ?: return false
        if (stage.negated || stage.stderrRedirected) return false
        if (probeOutput(stage.command, stage.gitSubcommand)) return true
        // Pipeline producer: grep ... | head -n 10 under pipefail
        // exits 1 when grep finds zero matches, but the final stage
        // is the benign filter, not grep. Look back through benign
        // filters (head/tail/cut/sort/uniq) to a grep-family
        // producer. Stderr is already clean above, so a missing
        // file or bad pattern (exit 2, stderr) still flags.
        if (stage.command !in setOf("head", "tail", "cut", "sort", "uniq")) {
            return false
        }
        val lastCompound = splitShellTopLevel(stripHeredocs(command), pipeline = false)
            .lastOrNull { it.isNotBlank() } ?: return false
        val segments = splitShellTopLevel(lastCompound, pipeline = true)
            .filter { it.isNotBlank() }
        if (segments.size < 2) return false
        val segmentStages = segments.map { finalShellStage(it) }
        if (segmentStages.any { it == null || it.negated || it.stderrRedirected }) {
            return false
        }
        val producerIndex = segmentStages.indexOfLast {
            it!!.command in grepFamily ||
                (it.command == "git" && it.gitSubcommand == "grep")
        }
        if (producerIndex < 0) return false
        // Everything after the producer must be a benign filter,
        // and anything feeding the producer must be read-only, so
        // the exit 1 is attributable to the grep no-match.
        if (segmentStages.drop(producerIndex + 1).any {
                it!!.command !in setOf("head", "tail", "cut", "sort", "uniq")
            }) return false
        return segments.take(producerIndex)
            .all { shellStageReadOnlyOrHarmless(it) }
    }
    if (exitCode == 0) {
        // Explicitly captured: probe stage, later stage reads $?.
        val probeIndex = stages.indexOfFirst {
            val st = finalShellStage(it.text)
            st != null && probeOutput(st.command, st.gitSubcommand)
        }
        if (probeIndex < 0) return false
        // Combined stdout cannot attribute a hunk/differ line to the
        // probe when an earlier stage ran; only a first-stage probe,
        // or output consisting solely of rc/no-match lines, counts.
        val scopedOutput = probeIndex == 0 || stdout.lineSequence().all {
            it.isBlank() || it.contains("no match", ignoreCase = true) ||
                Regex("""^\w*rc=1$""").matches(it.trim())
        }
        if (!scopedOutput) return false
        return stages.drop(probeIndex + 1).any { "$?" in it.text }
    }
    return false
}

private val strongChainFailure = Regex(
    """Traceback \(most recent call last\)|\b[A-Z][A-Za-z0-9_]*(?:Error|Exception)\b|""" +
        """No such file or directory|command not found|cannot open|Permission denied|bad interpreter|NullPointerException|￼|""" +
        """Segmentation fault|core dumped|\bFATAL\b|\bpanic:""")
private val weakChainFailure = Regex(
    """\berror\b|\bfailed\b|\bfailure\b|not found|No such|invalid|denied""",
    RegexOption.IGNORE_CASE)

/** Variable names a stage assigns (leading/export/read/for forms). */
private fun stageAssignedVars(stage: String): Set<String> {
    val vars = mutableSetOf<String>()
    for (token in shellTokens(stage)) {
        Regex("""^([A-Za-z_][A-Za-z0-9_]*)=""").find(token.trim('(', '{'))
            ?.let { vars += it.groupValues[1] }
    }
    Regex("""\bread\s+(?:-[A-Za-z]+\s+)*([A-Za-z_][A-Za-z0-9_]*)""")
        .findAll(stage).forEach { vars += it.groupValues[1] }
    Regex("""\bfor\s+([A-Za-z_][A-Za-z0-9_]*)\s+in\b""")
        .findAll(stage).forEach { vars += it.groupValues[1] }
    return vars
}

/** Variable names a stage expands, single-quoted literals excluded. */
private fun stageReferencedVars(stage: String): Set<String> {
    val unquoted = stage.replace(Regex("""'[^']*'"""), "''")
    val expanded = Regex("""\$(?:\{([A-Za-z_][A-Za-z0-9_]*)[^}]*\}|([A-Za-z_][A-Za-z0-9_]*))""")
        .findAll(unquoted)
        .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        .toSet()
    // Bare names inside $((...)) are expansions too.
    val arithmetic = Regex("""\$\(\((.*?)\)\)""").findAll(unquoted)
        .flatMap { Regex("""[A-Za-z_][A-Za-z0-9_]*""").findAll(it.groupValues[1]) }
        .map { it.value }.toSet()
    return expanded + arithmetic
}

/**
 * True when every stage is read-only and no stage depends on an
 * earlier one: no variable assigned earlier is expanded later, and
 * no stage changes shell state for the rest (cd/export/set/unset).
 * Mutating or unknown stages (content delete, dumpsys set, a write
 * redirect, a producer script) make the chain dependent by shape.
 */
internal fun independentReadOnlyStages(stages: List<String>): Boolean {
    val assignedEarlier = mutableSetOf<String>()
    for (stage in stages) {
        if (stageReferencedVars(stage).any { it in assignedEarlier }) return false
        val head = effectiveStageTokens(stage).firstOrNull()
        if (head in setOf("cd", "export", "set", "unset", "alias", "source", ".")) {
            return false
        }
        if (!shellStageReadOnlyOrHarmless(stage)) return false
        assignedEarlier += stageAssignedVars(stage)
    }
    return stages.isNotEmpty()
}

/**
 * Annotation for unconditional multi-stage commands (`;`, newline,
 * heredoc + follow-ups) where a stage failed and later stages ran
 * anyway. Device incident: a python heredoc crashed with ValueError,
 * then chained `ls`/`head` ran on the file it never wrote, turning
 * one failure into three confusing ones. The shell reports only the
 * final stage's exit code, so an early crash is either masked by a
 * later success (exit 0 on stale/missing output) or compounded by
 * later missing-file errors that look like separate failures.
 *
 * Execution semantics are deliberately unchanged: a blanket `set -e`
 * would break intentional patterns (`cmd; echo $?`, `grep x; echo
 * done`, diagnostics after a failure) and its own rules skip
 * conditions/pipelines, so instead the result names the likely
 * failed stage, marks later output suspect, and points at `&&` /
 * a `set -e` subshell for dependent stages. `&&`/`||` chains need
 * no note (already fail-fast / intentional fallback), nor do
 * commands that already set -e or capture `$?` themselves.
 * Returns null for single stages and lean cases: a silent two-stage
 * failure is plausibly just the final stage failing.
 */
internal fun shellChainFailureNote(
    command: String,
    exitCode: Int,
    stderr: String,
    stdout: String = "",
): String? {
    val stderr = stripHarnessAdvisoryLines(stderr)
    val (rawParts, separators) =
        splitShellTopLevelWithSeparators(stripHeredocs(command), pipeline = false)
    // Keep only non-blank stages, remembering the separator that
    // joined each stage to its predecessor.
    val stages = mutableListOf<String>()
    val joinedBy = mutableListOf<String?>()
    var previousIndex = -1
    rawParts.forEachIndexed { index, part ->
        if (part.isNotBlank()) {
            stages += part.trim()
            // Separators in the gap since the previous stage: an
            // && / || anywhere there (e.g. `a &&\n b`) keeps the
            // join conditional despite the newline.
            val gap = if (previousIndex < 0) emptyList()
                else separators.subList(previousIndex, index)
            joinedBy += when {
                previousIndex < 0 -> null
                gap.any { it == "&&" || it == "||" } -> "&&"
                else -> gap.lastOrNull()
            }
            previousIndex = index
        }
    }
    if (stages.size < 2) return null
    // Expected probe (diff/cmp/grep exit 1, or captured $?) with
    // clean stderr is success, never a chain failure.
    if (expectedProbeExit1(command, exitCode, stdout, stderr)) return null
    // Independent read-only recount/probe stages are not dependent:
    // an expected absent-package probe must not turn a successful
    // baseline into a chain-masking warning. Audit sweeps join
    // dumpsys/content query/pidof/cat/grep/head stages with semicolons
    // precisely so one absent probe does not hide the rest; those
    // stages are exempt. A stage is dependent, and keeps the warning,
    // when it reads a variable an earlier stage assigned, changes
    // shell state (cd/export/set/unset), or is mutating/unknown.
    // Short chains with a trivial masking stage (ls fail; echo; date)
    // still flag per 2026-12-29 spec; long audit sweeps stay exempt.
    val trivialMask = stages.size <= 3 && stages.drop(1).any {
        finalShellStage(it)?.command in setOf("echo", "printf", "true", ":")
    }
    if (independentReadOnlyStages(stages) && !trivialMask) return null
    if (joinedBy.none { it == ";" || it == "\n" || it == "&" }) return null
    // Already fail-fast, or the caller captures the status itself.
    if (Regex("""\bset\s+-[A-Za-z]*e""").containsMatchIn(stages.first())) return null
    if (stages.drop(1).any { Regex("""\$\?""").containsMatchIn(it) }) return null
    // Silent masking: a trivial final stage (echo/true/:) after an
    // unconditional unknown stage makes exit 0 prove nothing about
    // the earlier stage, even with clean stderr (false; echo ok).
    val trivialFinal = splitShellTopLevel(stages.last(), pipeline = true)
        .firstOrNull { it.isNotBlank() }
        ?.let { finalShellStage(it)?.command } in
        setOf("echo", "printf", "true", ":", "exit")
    val earlierUnknown = stages.dropLast(1).indices.any { i ->
        joinedBy[i + 1] in setOf(";", "\n", "&") &&
            !shellStageReadOnlyOrHarmless(stages[i])
    }
    if (exitCode == 0 && trivialFinal && earlierUnknown &&
        !Regex("""\|\|\s*(?:true|:)\b""").containsMatchIn(command)) {
        return "[chain note: exit code 0 is only the final stage's — stages " +
            "joined by ;/newline run unconditionally, so whether an earlier " +
            "stage failed is masked and unknown. Do not treat this as " +
            "success of the earlier stage(s); re-run the producer alone or " +
            "join dependent stages with && so the chain stops at the " +
            "first failure]"
    }
    val strong = strongChainFailure.containsMatchIn(stderr)
    val masked = exitCode == 0
    if (masked) {
        // Exit 0 hides an early failure only when stderr proves one,
        // and not when it was explicitly handled with `|| true`.
        if (!strong) return null
        if (Regex("""\|\|\s*(?:true|:)\b""").containsMatchIn(command)) return null
    } else if (!strong && !weakChainFailure.containsMatchIn(stderr) &&
        stages.size < 3 && !command.contains("<<")) {
        return null
    }
    val likely = likelyFailedStage(stages, stderr)
    val stageText = if (likely != null) {
        val preview = stages[likely].replace(Regex("""\s+"""), " ").take(60)
        " Likely failed stage: ${likely + 1} of ${stages.size} (`$preview`)."
    } else if (!masked) {
        // Nonzero exit with ;/newline joins is by construction the
        // final stage's status (Dec 30, 2026 strict-rule edit: work
        // and verify passed, hidden final stage exited 1, note said
        // one of 12 stages failed). Name that stage exactly; earlier
        // stages are not proven failed by this exit code.
        val preview = stages.last().replace(Regex("""\s+"""), " ").take(60)
        " Exit code $exitCode is the final stage's (stage ${stages.size} " +
            "of ${stages.size}: `$preview`); earlier stages are not " +
            "proven failed by it, check stdout for what already succeeded."
    } else if (stderr.isBlank()) {
        " One of the ${stages.size} stages failed; stderr is empty " +
            "after advisory stripping, check stdout and the exit stage."
    } else {
        " One of the ${stages.size} stages failed; stderr above says which."
    }
    val chainHeader = if (masked && likely != null) {
        val preview = stages[likely].replace(Regex("""\s+"""), " ").take(60)
        "[chain failure] Stage ${likely + 1} of ${stages.size} failed " +
            "($preview), masked by final exit 0. Tool call marked " +
            "failed; verification recheck queued.\n"
    } else ""
    return if (masked) {
        chainHeader +
        "[chain note: exit code 0 is only the final stage's — stages joined by " +
            ";/newline run unconditionally, and stderr shows an earlier stage " +
            "failed and was masked.$stageText Output after it may be about " +
            "missing or stale files, not the intended result. Re-run the " +
            "producer alone, or join dependent stages with && (or set -e in a " +
            "subshell) so the chain stops at the first failure]"
    } else {
        "[chain note: stages joined by ;/newline run unconditionally, so later " +
            "stages ran even if an earlier one failed, and the exit code is " +
            "only the final stage's.$stageText Later output/errors (e.g. " +
            "missing-file from ls/head) may just compound that first failure " +
            "rather than being separate problems — fix the first failure, " +
            "then re-run; join dependent stages with && (or set -e in a " +
            "subshell) so the chain stops at the first failure]"
    }
}

/** Index of the stage stderr most plausibly blames, or null. */
private fun likelyFailedStage(stages: List<String>, stderr: String): Int? {
    val words = stages.map { finalShellStage(it)?.command }
    if (stderr.contains("Traceback (most recent call last)")) {
        val interpreter = words.indexOfFirst {
            it in setOf("python", "python3", "node", "ruby", "perl", "php")
        }
        if (interpreter >= 0) return interpreter
    }
    // `ls: ...`, `head: ...` style prefixes name their stage.
    val named = Regex("""(?m)^([A-Za-z][A-Za-z0-9_.-]*):""")
        .findAll(stderr).map { it.groupValues[1].substringAfterLast('/') }.toSet()
    val match = words.indexOfFirst { it != null && it in named }
    return match.takeIf { it >= 0 }
}

private class FinalStage(
    val command: String,
    val gitSubcommand: String?,
    val negated: Boolean,
    val stderrRedirected: Boolean,
)

/**
 * The command word of the last pipeline stage of the last compound
 * segment, e.g. `grep` for `ls; cat f | grep x`, `rg` for
 * `build && rg pat src`. Null when nothing recognizable remains.
 */
private fun finalShellStage(command: String): FinalStage? {
    val segments = splitShellTopLevel(stripHeredocs(command), pipeline = false)
    val last = segments.lastOrNull { it.isNotBlank() } ?: return null
    val stage = splitShellTopLevel(last, pipeline = true)
        .lastOrNull { it.isNotBlank() } ?: return null
    val tokens = shellTokens(stage)
    if (tokens.isEmpty()) return null
    val stderrRedirected = tokens.any {
        it.startsWith("2>") || it.startsWith("&>") || it == "2>&1" || it.startsWith("2>&")
    }
    var i = 0
    var negated = false
    // Skip wrappers/prefixes to reach the real command word.
    while (i < tokens.size) {
        val token = tokens[i].trim('(', ')', '{', '}')
        when {
            token.isEmpty() || token == "then" || token == "do" || token == "else" -> i++
            token == "!" -> { negated = true; i++ }
            token.matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")) -> i++
            token.startsWith(">") || token.startsWith("<") -> {
                // A bare redirect operator takes the next token as target.
                i += if (token in setOf(">", ">>", "<", "2>", "2>>", "&>")) 2 else 1
            }
            token in setOf("sudo", "command", "builtin", "exec", "time", "nice",
                "nohup", "busybox", "toybox", "env") -> {
                i++
                // env/nice take their own flags and assignments first.
                while (i < tokens.size &&
                    (tokens[i].startsWith("-") ||
                        tokens[i].matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")))) i++
            }
            token == "timeout" -> {
                i++
                // Skip timeout's options (some take an argument) and
                // its duration, landing on the wrapped command.
                while (i < tokens.size && tokens[i].startsWith("-")) {
                    i += if (tokens[i] in setOf("-k", "-s", "--kill-after", "--signal")) 2 else 1
                }
                if (i < tokens.size) i++ // duration
            }
            token == "stdbuf" -> {
                i++
                while (i < tokens.size && tokens[i].startsWith("-")) i++
            }
            else -> break
        }
    }
    if (i >= tokens.size) return null
    val word = tokens[i].trim('(', ')', '{', '}').substringAfterLast('/')
    if (word.isEmpty()) return null
    val gitSub = if (word == "git") gitSubcommand(tokens.drop(i + 1)) else null
    return FinalStage(word, gitSub, negated, stderrRedirected)
}

/** First non-option token after `git`, skipping global options. */
private fun gitSubcommand(tokens: List<String>): String? {
    var i = 0
    while (i < tokens.size) {
        val token = tokens[i]
        when {
            token in setOf("-c", "-C", "--git-dir", "--work-tree", "--namespace") -> i += 2
            token.startsWith("-") -> i++
            else -> return token
        }
    }
    return null
}

/**
 * Drops heredoc bodies (and their delimiter lines) so a `grep`
 * mentioned inside a script body is not mistaken for the final
 * command, while commands after the heredoc still count. The
 * opener line itself is kept, including any `; cmd` after it.
 */
private fun stripHeredocs(command: String): String {
    if (!command.contains("<<")) return command
    val pending = ArrayDeque<String>()
    val kept = mutableListOf<String>()
    val opener = Regex("""(?<!<)<<-?\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\1""")
    for (line in command.lines()) {
        if (pending.isNotEmpty()) {
            if (line.trim() == pending.first()) pending.removeFirst()
            continue
        }
        kept += line
        for (match in opener.findAll(line)) {
            // `<<<` is a herestring, not a heredoc, and an opener
            // inside quotes (`echo '<<EOF'`) opens nothing. A quoted
            // delimiter (<<'EOF') still counts: the quote there is
            // part of the match, not around it.
            val after = line.getOrNull(match.range.last + 1)
            if (after == '<' || insideQuotes(line, match.range.first)) continue
            pending.addLast(match.groupValues[2])
        }
    }
    return kept.joinToString("\n")
}

/** True when [index] in [text] sits inside single/double quotes. */
private fun insideQuotes(text: String, index: Int): Boolean {
    var singleQuote = false
    var doubleQuote = false
    var i = 0
    while (i < index) {
        val c = text[i]
        when {
            singleQuote -> if (c == '\'') singleQuote = false
            c == '\\' -> i++
            c == '\'' && !doubleQuote -> singleQuote = true
            c == '"' -> doubleQuote = !doubleQuote
        }
        i++
    }
    return singleQuote || doubleQuote
}

/**
 * Splits on top-level shell separators, respecting quotes, escapes,
 * comments, backticks and `$(...)` nesting. With [pipeline] false
 * the separators are `;`, newline, `&&`, `||` and background `&`;
 * with true they are single `|` / `|&` pipe operators.
 */
private fun splitShellTopLevel(text: String, pipeline: Boolean): List<String> =
    splitShellTopLevelWithSeparators(text, pipeline).first

/** Segments plus the separator between each pair (size = parts - 1). */
private fun splitShellTopLevelWithSeparators(
    text: String,
    pipeline: Boolean,
): Pair<List<String>, List<String>> {
    val parts = mutableListOf<String>()
    val separators = mutableListOf<String>()
    val current = StringBuilder()
    var i = 0
    var singleQuote = false
    var doubleQuote = false
    var backtick = false
    var substDepth = 0
    while (i < text.length) {
        val c = text[i]
        val next = text.getOrNull(i + 1)
        when {
            singleQuote -> {
                current.append(c)
                if (c == '\'') singleQuote = false
                i++
            }
            c == '\\' && !singleQuote -> {
                current.append(c)
                if (next != null) { current.append(next); i += 2 } else i++
            }
            c == '\'' && !doubleQuote && !backtick -> { singleQuote = true; current.append(c); i++ }
            c == '"' && !backtick -> { doubleQuote = !doubleQuote; current.append(c); i++ }
            c == '`' && !doubleQuote -> { backtick = !backtick; current.append(c); i++ }
            doubleQuote || backtick -> { current.append(c); i++ }
            c == '$' && next == '(' -> { substDepth++; current.append(c); current.append(next); i += 2 }
            c == ')' && substDepth > 0 -> { substDepth--; current.append(c); i++ }
            substDepth > 0 -> { current.append(c); i++ }
            c == '#' && (current.isEmpty() || current.last().isWhitespace()) -> {
                // Comment: drop to end of line; the newline itself
                // still separates compound segments.
                while (i < text.length && text[i] != '\n') i++
            }
            pipeline && c == '|' && next != '|' -> {
                parts += current.toString(); current.clear()
                separators += if (next == '&') "|&" else "|"
                i += if (next == '&') 2 else 1
            }
            !pipeline && (c == ';' || c == '\n') -> {
                parts += current.toString(); current.clear()
                separators += c.toString(); i++
            }
            !pipeline && ((c == '&' && next == '&') || (c == '|' && next == '|')) -> {
                parts += current.toString(); current.clear()
                separators += if (c == '&') "&&" else "||"; i += 2
            }
            !pipeline && c == '&' && next != '>' &&
                (current.isEmpty() || current.last() !in "><&") -> {
                parts += current.toString(); current.clear()
                separators += "&"; i++
            }
            else -> { current.append(c); i++ }
        }
    }
    parts += current.toString()
    return parts to separators
}

/** Whitespace tokens of one stage, keeping quoted spans together. */
private fun shellTokens(stage: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var i = 0
    var singleQuote = false
    var doubleQuote = false
    while (i < stage.length) {
        val c = stage[i]
        when {
            singleQuote -> {
                current.append(c)
                if (c == '\'') singleQuote = false
                i++
            }
            c == '\\' && i + 1 < stage.length -> {
                current.append(c); current.append(stage[i + 1]); i += 2
            }
            c == '\'' && !doubleQuote -> { singleQuote = true; current.append(c); i++ }
            c == '"' -> { doubleQuote = !doubleQuote; current.append(c); i++ }
            c.isWhitespace() && !doubleQuote -> {
                if (current.isNotEmpty()) { tokens += current.toString(); current.clear() }
                i++
            }
            else -> { current.append(c); i++ }
        }
    }
    if (current.isNotEmpty()) tokens += current.toString()
    return tokens
}
