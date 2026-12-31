package com.androidharness.app.tools

import java.io.File
import java.util.Locale

/**
 * Syntax-check guard for shell-script execution (device incident: a patch
 * inserted an inline `#` comment mid-`case` in /data/adb/study-guard-run.sh,
 * which commented out the rest of that line including `;;`, and the broken
 * script was then executed anyway, failing with a syntax error).
 *
 * Tool-layer enforcement, deliberately not prompt text: the cached prompt
 * prefix and tool descriptions stay byte-identical. When a shell command
 * executes a script file, a check is inserted immediately before that
 * execution segment:
 *
 *   { sh -n 'path' || { echo '[note: blocked before execution: ...]' >&2; false; }; } && sh path
 *
 * Inserting at the segment (rather than pre-running a separate check) means
 * the check runs in the same tier, cwd, and privilege as the execution, and
 * after any edit earlier in the same command (`sed -i ... x.sh && sh x.sh`
 * checks the edited file, and a fix-then-run command is never blocked by the
 * pre-fix content). A failed check blocks only that execution; later `;`
 * segments (recovery commands) still run. No `set -e` is added anywhere.
 *
 * Conservative by design: anything the scanner cannot parse confidently is
 * left untouched. Skipped: executions after `||` (fallback semantics) or as
 * a non-first pipeline stage (stdin would change), after `!`, inside
 * `$(...)`/backticks/heredoc bodies/`sh -c '...'` strings, bare script
 * names resolved through PATH (a `-n` check would look in cwd instead),
 * and unknown wrapper/flag shapes.
 *
 * Quoted Python heredocs (`python3 - <<'PY' ... PY`, also `python` and
 * `<<-"PY"`) get the analogous preflight: the same interpreter runs
 * `compile` on the heredoc body (passed as one single-quoted argv string,
 * re-encoded to bytes so a coding cookie behaves as it would on stdin)
 * immediately before the real execution, and a syntax error blocks it with
 * the same note/`false` shape. Only the quoted form is checked: an unquoted
 * heredoc body undergoes shell expansion first, so the raw text is not the
 * Python source. Bodies over [MAX_PYTHON_HEREDOC_BYTES] are left unchecked
 * rather than risking an argv-length (MAX_ARG_STRLEN) exec failure in the
 * check itself false-blocking a valid script.
 */
internal object ShellScriptSyntaxGuard {

    private val SHELLS = setOf("sh", "bash", "dash", "ash", "mksh", "ksh", "zsh")

    /** Extension to the interpreter that extension implies. */
    private val EXT_INTERPRETER = mapOf(
        ".bash" to "bash", ".zsh" to "zsh", ".ksh" to "ksh",
        ".sh" to "sh", ".ash" to "sh", ".mksh" to "sh",
    )

    private const val MARKER = "[note: blocked before execution:"

    /** `python`, `python3`, `python3.11` (basename, already lowercased). */
    private val PYTHON_NAME = Regex("python(3(\\.\\d+)?)?")

    /** Single-argv cap for the embedded heredoc body; see class doc. */
    private const val MAX_PYTHON_HEREDOC_BYTES = 100_000

    /**
     * Returns [command] with a syntax check inserted before each detected
     * script execution, or the command unchanged. [cwd] is only used to read
     * a local script's shebang; pass null for remote (SSH) commands.
     */
    fun prepare(command: String, cwd: File?): String {
        if (command.isBlank() || command.contains(MARKER)) return command
        val (segments, heredocs) = splitSegments(command)
        val insertions = mutableListOf<Pair<Int, String>>()
        var prevTokens: List<Token> = emptyList()
        for ((index, segment) in segments.withIndex()) {
            val text = command.substring(segment.start, segment.end)
            val tokens = tokenize(text, segment.start)
            val nextOp = segments.getOrNull(index + 1)?.prevOp
                ?: if (index == segments.lastIndex && command.trimEnd().endsWith("&")) "&" else null
            val guard = analyze(segment, tokens, nextOp, command, cwd, prevTokens, heredocs)
            if (guard != null) insertions += guard
            flockWarning(segment, tokens, nextOp)?.let { insertions += it }
            mediaStoreDeleteWarning(segment, command)?.let { insertions += it }
            bootDirBackupWarning(segment, tokens)?.let { insertions += it }
            selfMatchWarning(segment, tokens, command)?.let { insertions += it }
            if (tokens.isNotEmpty()) prevTokens = tokens
        }
        arithmeticGuardWarning(command, segments)?.let { insertions += it }
        cmdlineArgv0Warning(command, segments, heredocs)?.let { insertions += it }
        sqliteTriggerWarning(command, segments)?.let { insertions += it }
        pythonNullableWarning(command, segments)?.let { insertions += it }
        if (insertions.isEmpty()) return command
        val sb = StringBuilder(command)
        for ((offset, text) in insertions.sortedByDescending { it.first }) {
            sb.insert(offset, text)
        }
        return sb.toString()
    }

    /**
     * Steer note appended to write/edit results for shell scripts, or null
     * for other files. Result-tail only; no prompt/description change.
     */
    fun scriptEditNote(path: String, firstLine: String?): String? {
        val shebang = shebangInterpreter(firstLine)
        if (shebang != null && shebang !in SHELLS) return null
        val ext = EXT_INTERPRETER.entries.firstOrNull {
            path.lowercase(Locale.ROOT).endsWith(it.key)
        }?.value
        val interp = shebang ?: ext ?: return null
        val check = if (shebang == null && interp == "sh") {
            "sh -n $path (or bash -n if it uses bash)"
        } else {
            "$interp -n $path"
        }
        return "\n[note: shell script edited; run $check before executing it. " +
            "An inline # comment inside a case/if block comments out the rest of " +
            "that line, including ;; or fi/done. Dependent stages joined by ;/newline " +
            "should use explicit && chaining (preferred) or set -e so an early failure " +
            "is not masked; do not rely on set -o pipefail, which varies across mksh/BusyBox.]"
    }

    /**
     * Interpreter named by a shebang line, as a basename ("/system/bin/sh"
     * and "/usr/bin/env bash" both yield the shell name). Null when there is
     * no shebang. A non-shell shebang yields its basename (e.g. "python3"),
     * which callers treat as "not a shell script".
     */
    internal fun shebangInterpreter(firstLine: String?): String? {
        val line = firstLine?.trim() ?: return null
        if (!line.startsWith("#!")) return null
        val parts = line.removePrefix("#!").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var interp = parts[0].substringAfterLast('/')
        if (interp == "env") {
            // env [flags] [VAR=val ...] interpreter
            val rest = parts.drop(1).dropWhile { it.startsWith("-") || it.contains('=') }
            interp = rest.firstOrNull()?.substringAfterLast('/') ?: return null
        }
        return interp.lowercase(Locale.ROOT)
    }

    // -- segment analysis ---------------------------------------------------

    private data class Segment(val start: Int, val end: Int, val prevOp: String)

    private data class Token(
        val raw: String,
        val value: String,
        val start: Int,
        val redirect: Boolean = false,
        val redirectNeedsTarget: Boolean = false,
        val hasSubstitution: Boolean = false,
        val hasGlob: Boolean = false,
    )

    /** Returns (insertion offset, insertion text) or null to leave as-is. */
    private fun analyze(
        segment: Segment,
        tokens: List<Token>,
        nextOp: String?,
        command: String,
        cwd: File?,
        prevTokens: List<Token>,
        heredocs: List<HeredocInfo>,
    ): Pair<Int, String>? {
        // Fallback / pipeline-stage / negation semantics must not change.
        if (segment.prevOp in setOf("||", "|", "|&")) return null
        var i = 0
        // Leading keywords: the check goes after them, before the command.
        while (i < tokens.size && tokens[i].value in
            setOf("then", "do", "else", "elif", "if", "while", "until", "{", "}", "time")
        ) i++
        if (i >= tokens.size) return null
        if (tokens[i].value in setOf("!", "coproc", "case", "for", "select", "function")) return null
        val insertAt = tokens[i].start

        // A lone token followed by `)` and then a command word is a case
        // pattern, not an execution: `*.sh) echo hi;;`.
        if (tokens.size - i == 1 && nextOp == ")") {
            val after = command.substring(segmentsEndAfterParen(command, segment.end)).trimStart()
            if (after.isNotEmpty() && (after[0].isLetterOrDigit() || after[0] in "_./\"'")) return null
        }

        // Prefix: assignments and known wrappers. The check reuses this
        // prefix verbatim (minus `exec`, which would replace the shell with
        // the check) so it runs with the same env/privilege as the script.
        val prefix = mutableListOf<Token>()
        var sawExec = false
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t.redirect -> return null // leading redirect could hide the marker
                isAssignment(t) -> { prefix += t; i++ }
                else -> {
                    val consumed = consumeWrapper(tokens, i) ?: break
                    if (consumed < 0) return null // unknown wrapper shape: bail
                    if (basename(t.value) == "exec") {
                        sawExec = true // exec and its flags never prefix the check
                    } else {
                        for (j in i until i + consumed) prefix += tokens[j]
                    }
                    i += consumed
                }
            }
        }
        if (i >= tokens.size) return null
        val cmd = tokens[i]
        if (cmd.redirect || cmd.hasSubstitution) return null
        val prefixRaw = if (prefix.isEmpty()) "" else prefix.joinToString(" ") { it.raw } + " "
        // `exec` with no other prefix: check runs plain, then exec proceeds.
        val effectivePrefix = if (sawExec && prefix.isEmpty()) "" else prefixRaw

        val check = when {
            basename(cmd.value) in SHELLS || basename(cmd.value) == "busybox" ->
                interpreterCheck(tokens, i, effectivePrefix)
            cmd.value == "." || cmd.value == "source" ->
                sourceCheck(tokens, i, effectivePrefix)
            basename(cmd.value).matches(PYTHON_NAME) ->
                pythonHeredocCheck(tokens, i, effectivePrefix, segment, heredocs, command)
                    // A path'd file merely named python3 keeps the old
                    // direct-exec (shebang/extension) treatment.
                    ?: if ('/' in cmd.value) directCheck(cmd, effectivePrefix, cwd) else null
            '/' in cmd.value ->
                directCheck(cmd, effectivePrefix, cwd)
            else -> null
        } ?: return null

        // Already checked by the immediately preceding `interp -n script &&`.
        if (segment.prevOp == "&&" && isSyntaxCheckOf(prevTokens, check.scriptValue)) return null

        val note = check.note ?: (MARKER + " syntax check failed for ${check.scriptValue.take(120)} " +
            "(${check.label}); the script did not run. Fix the syntax, run " +
            "${check.label} on it until it passes, then retry. Common cause: an " +
            "inline # comment inserted inside a case/if block comments out the " +
            "rest of that line, including ;; or fi/done.]")
        val missing = check.scriptRaw?.let { raw ->
            val missingNote = "[note: script file missing before syntax check: " +
                "${check.scriptValue.take(120)}; verify the path exists in this " +
                "tier/cwd before diagnosing syntax.]"
            "[ -f $raw ] || { echo '${missingNote.replace("'", "'\\''")}' >&2; false; }; "
        }.orEmpty()
        val insertion = "{ $missing${check.command} || { echo '${note.replace("'", "'\\''")}' >&2; false; }; } && "
        return insertAt to insertion
    }


    /**
     * Advisory: MediaStore content delete removes the real media file,
     * never only the index row. Runtime stderr warning only; execution
     * semantics and frozen prompt/schema bytes are unchanged. Matching
     * unwraps quoted/wrapped forms (su -c '...', sh -c "...", --uri=,
     * quoted or percent-encoded URIs) before looking for the delete.
     */
    internal fun mediaStoreContentDeleteWarning(command: String): String? {
        val normalized = command
            .replace("\\\"", "\"").replace("\\'", "'")
            .replace(Regex("(?i)%3a"), ":").replace(Regex("(?i)%2f"), "/")
            .replace(Regex("\\s+"), " ")
        val hit = Regex(
            """(?i)\b(cmd\s+)?content\s+delete\b[^;&|]*--uri[=\s]+['"]?content://[^'"\s;&|]*media"""
        ).containsMatchIn(normalized) ||
            Regex("""(?i)\b(cmd\s+)?content\s+delete\b[^;&|]*['"]?content://media\b""")
                .containsMatchIn(normalized)
        if (!hit) return null
        return "[note: MediaStore content delete deletes the real file, never index-only. " +
            "Do not use it to purge stale MediaStore rows; verify the exact URI and backup first.]"
    }

    private fun mediaStoreDeleteWarning(segment: Segment, command: String): Pair<Int, String>? {
        val text = command.substring(segment.start, segment.end)
        val note = mediaStoreContentDeleteWarning(text) ?: return null
        val at = segment.start + text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    /** Database path named in a command, if one is plainly visible. Any
     *  database counts, not only MediaStore: absolute or relative paths
     *  ending .db/.sqlite/.sqlite3, quoted or bare. */
    internal fun sqliteDatabasePath(command: String): String? =
        Regex("""(?i)['"]?((?:/|\./|\.\./)?[^\s'"<>;|&]+\.(?:db|sqlite|sqlite3))['"]?""")
            .find(command)?.groupValues?.get(1)

    internal fun sqliteMutation(command: String): Boolean =
        Regex("""(?i)\b(delete\s+from|update\s+(?:or\s+\w+\s+)?["'`\[]?[A-Za-z_][A-Za-z0-9_]*["'`\]]?\s+set)\b""")
            .containsMatchIn(command)

    /**
     * Pure warning text for a SQLite delete/update on any database.
     * Trigger names are filled in by the runtime inspection below when a
     * database path is visible; this text is the fallback and the
     * unit-test surface.
     */
    internal fun sqliteTriggerGuardWarning(command: String): String? {
        if (!sqliteMutation(command)) return null
        val db = sqliteDatabasePath(command)
        if (db == null && !Regex("""(?i)\b(sqlite3|sqlite)\b""").containsMatchIn(command)) return null
        return "[note: SQLite delete/update guard: inspect sqlite_master triggers " +
            "referencing _INSERT/_UPDATE/_DELETE before mutating" +
            (db?.let { " $it" } ?: "") +
            "; provider triggers can call custom functions and fail or delete real files. " +
            "Python sqlite3 can register opt-in no-op custom-function hooks " +
            "(create_function) on an offline copy only; the stock sqlite3 CLI cannot " +
            "register custom functions, so trigger calls fail there. Never add no-op " +
            "handlers to the live database.]"
    }

    private fun sqliteTriggerWarning(command: String, segments: List<Segment>): Pair<Int, String>? {
        val fallback = sqliteTriggerGuardWarning(command) ?: return null
        val segment = segments.firstOrNull { it.prevOp !in setOf("|", "|&", "||") } ?: return null
        val at = segment.start + command.substring(segment.start, segment.end)
            .indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val db = sqliteDatabasePath(command)
        if (db == null) {
            return at to "echo '${fallback.replace("'", "'\\''")}' >&2; "
        }
        // Read-only inspection in the same tier/cwd/privilege as the
        // mutation, inserted before it runs. It warns with trigger names
        // and never blocks: a missing python3 or unreadable DB falls back
        // to the generic note. instr() avoids LIKE-escape variance.
        val py = "import sqlite3,sys,urllib.parse; " +
            "p=sys.argv[1]; " +
            "c=sqlite3.connect('file:'+urllib.parse.quote(p)+'?mode=ro',uri=True); " +
            "rows=c.execute(\"select name from sqlite_master where type='trigger' and \" +" +
            "\"(instr(upper(name),'_INSERT')>0 or instr(upper(name),'_UPDATE')>0 \" +" +
            "\"or instr(upper(name),'_DELETE')>0 or instr(upper(coalesce(sql,'')),'_INSERT')>0 \" +" +
            "\"or instr(upper(coalesce(sql,'')),'_UPDATE')>0 or instr(upper(coalesce(sql,'')),'_DELETE')>0) \" +" +
            "\"order by name\").fetchall(); " +
            "print('[note: SQLite trigger guard for '+p+': triggers referencing _INSERT/_UPDATE/_DELETE: '+(', '.join(r[0] for r in rows) if rows else 'none found')+'. Python sqlite3 can register opt-in no-op create_function hooks on an offline copy only; stock sqlite3 CLI cannot register custom functions. Never add no-op handlers to the live database.]',file=sys.stderr)"
        val snippet = "{ python3 -c '${py.replace("'", "'\\''")}' '${db.replace("'", "'\\''")}' || " +
            "echo '${fallback.replace("'", "'\\''")}' >&2; }; "
        return at to snippet
    }

    /**
     * Generated-script default for dependent stages. Explicit && chaining
     * is preferred for simple stage lists; set -e is the fallback for
     * scripts with control flow. Never set -o pipefail: support and
     * semantics vary across mksh/BusyBox builds. Scripts that already
     * set -e, capture $?, or have a single stage are returned unchanged.
     */
    internal fun withDependentChainGuard(script: String): String {
        if (Regex("""(?m)^\s*set\s+-[A-Za-z]*e\b""").containsMatchIn(script)) return script
        if ("\$?" in script) return script
        val lines = script.lines()
        val shebang = lines.firstOrNull()?.takeIf { it.startsWith("#!") }
        val bodyLines = if (shebang != null) lines.drop(1) else lines
        val stages = bodyLines.map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .flatMap { line -> line.split(';').map { it.trim() }.filter { it.isNotEmpty() } }
        if (stages.size < 2) return script
        val simple = bodyLines.none { line ->
            val t = line.trim()
            t.startsWith("#") ||
                Regex("""^(if|then|else|elif|fi|for|while|until|do|done|case|esac|function)\b""")
                    .containsMatchIn(t) ||
                t.endsWith("\\") || t.endsWith(";;") || "<<" in t ||
                Regex("""(^|\s)&($|\s)""").containsMatchIn(t) ||
                t.contains("||") || t.contains("&&") ||
                // A semicolon inside quotes is data, not a stage split.
                ((';' in t) && ('\'' in t || '"' in t))
        }
        if (simple) {
            val chained = stages.joinToString(" &&\n")
            return listOfNotNull(shebang, chained).joinToString("\n") +
                if (script.endsWith("\n")) "\n" else ""
        }
        return if (shebang != null) {
            (listOf(shebang, "set -e") + bodyLines).joinToString("\n")
        } else {
            "set -e\n" + script
        }
    }

    /**
     * Advisory: a command-substitution value used in arithmetic, a
     * numeric test, or kill may be empty, multi-line, or non-numeric.
     * A validated numeric case check silences the guard for that
     * variable only: the reject branch must cover BOTH empty and
     * non-digit input and must leave the path (exit/return/continue/
     * break), e.g.
     *   case "$pid" in ''|*[!0-9]*) echo bad pid >&2; exit 1;; esac
     *   case "$pid" in *[!0-9]*|"") return 1;; *) kill "$pid";; esac
     * A pattern without the empty alternative (`*[!0-9]*` alone) still
     * warns: empty input matches no non-digit and slips through.
     * Validation after the use, for a different variable, with a
     * non-leaving reject branch, or before a reassignment from another
     * command substitution does not count.
     */
    internal fun arithmeticGuardNote(command: String): String? {
        data class Assign(val name: String, val pos: Int, val risky: Boolean,
            val literalNumeric: Boolean)
        data class ValidRange(val name: String, val caseStart: Int,
            val from: Int, val until: Int)

        // Assignments in order; risk propagates through $other copies.
        val assignRegex = Regex(
            """(?m)(?:^|[;\n]|&&|\|\||\bthen\s+|\bdo\s+|\{\s*)\s*(?:export\s+|local\s+|readonly\s+)?([A-Za-z_][A-Za-z0-9_]*)=([^\s;|&]*)""")
        val assigns = mutableListOf<Assign>()
        for (match in assignRegex.findAll(command)) {
            val name = match.groupValues[1]
            val rhs = match.groupValues[2]
            val copiedVar = Regex("""^"?\$\{?([A-Za-z_][A-Za-z0-9_]*)""")
                .find(rhs)?.groupValues?.get(1)
            val copiedRisky = copiedVar != null && assigns.lastOrNull {
                it.name == copiedVar && it.pos < match.range.first
            }?.risky == true
            assigns += Assign(
                name = name,
                pos = match.range.first,
                // $((...)) arithmetic assignment is numeric by
                // construction; $(...) command substitution is not.
                risky = (rhs.startsWith("$(") && !rhs.startsWith("$((")) ||
                    rhs.startsWith("`") ||
                    (rhs.startsWith("\"$(") && !rhs.startsWith("\"$((")) ||
                    rhs.startsWith("\"`") || copiedRisky,
                literalNumeric = rhs.trim('"', '\'').matches(Regex("[0-9]+")) ||
                    rhs.startsWith("$(("),
            )
        }

        // Validated numeric case ranges.
        val validRanges = mutableListOf<ValidRange>()
        val caseRegex = Regex(
            """\bcase\s+"?\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?"?\s+in\b""")
        for (caseMatch in caseRegex.findAll(command)) {
            val name = caseMatch.groupValues[1]
            val bodyStart = caseMatch.range.last + 1
            val esac = Regex("""\besac\b""").find(command, bodyStart) ?: continue
            val body = command.substring(bodyStart, esac.range.first)
            // Branches split on ;; with offsets kept for range checks.
            var branchStart = 0
            var rejectTerminates = false
            var rejectSeen = false
            var rejectReturnsFalse = false
            val positiveRanges = mutableListOf<IntRange>()
            val branches = mutableListOf<Pair<Int, String>>()
            while (true) {
                val sep = body.indexOf(";;", branchStart)
                if (sep < 0) {
                    branches += branchStart to body.substring(branchStart)
                    break
                }
                branches += branchStart to body.substring(branchStart, sep)
                branchStart = sep + 2
            }
            for ((offset, branch) in branches) {
                val paren = branch.indexOf(')')
                if (paren < 0) continue
                val pattern = branch.substring(0, paren)
                val action = branch.substring(paren + 1)
                val alternatives = pattern.split('|').map { it.trim() }
                val coversEmpty = alternatives.any {
                    it.isEmpty() || it == "''" || it == "\"\""
                }
                val coversNonDigit = alternatives.any {
                    it.replace(" ", "") in setOf(
                        "*[!0-9]*", "*[!0123456789]*", "*[![:digit:]]*")
                }
                val terminates = Regex("""\b(exit|return|continue|break)\b""")
                    .containsMatchIn(action)
                when {
                    coversEmpty && coversNonDigit -> {
                        rejectSeen = true
                        if (terminates) rejectTerminates = true
                        if (Regex("""\bfalse\b""").containsMatchIn(action)) {
                            rejectReturnsFalse = true
                        }
                    }
                    // Catch-all branch reached only by values the
                    // reject branch did not take; it must come after
                    // the reject branch, or it catches everything.
                    alternatives.any { it == "*" } && rejectSeen ->
                        positiveRanges += (bodyStart + offset + paren + 1)..
                            (bodyStart + offset + branch.length)
                }
            }
            if (!rejectSeen) continue
            // `esac || exit 1` with a false reject branch also leaves.
            val afterEsac = command.substring(
                esac.range.last + 1, minOf(command.length, esac.range.last + 40))
            val esacOrExit = Regex("""^\s*\|\|\s*(exit|return)\b""")
                .containsMatchIn(afterEsac)
            if (rejectTerminates || (esacOrExit && rejectReturnsFalse)) {
                validRanges += ValidRange(name, caseMatch.range.first,
                    esac.range.last + 1, Int.MAX_VALUE)
            }
            for (range in positiveRanges) {
                validRanges += ValidRange(name, caseMatch.range.first,
                    range.first, range.last)
            }
        }

        fun useIsRisky(name: String, pos: Int, unknownCounts: Boolean): Boolean {
            val last = assigns.lastOrNull { it.name == name && it.pos < pos }
            if (last?.literalNumeric == true) return false
            if (last == null) return unknownCounts
            if (!last.risky) return false
            val validated = validRanges.any {
                it.name == name && it.caseStart > last.pos &&
                    pos in it.from..it.until
            }
            return !validated
        }

        var risky = false
        // Arithmetic expansions: $var form is risky even when the
        // variable was never assigned here; bare names only when a
        // command substitution assigned them.
        for (match in Regex("""\$\(\((.*?)\)\)""", RegexOption.DOT_MATCHES_ALL)
            .findAll(command)) {
            val body = match.groupValues[1]
            if (body.contains("$(") || body.contains('`')) risky = true
            for (ref in Regex("""\$+\{?([A-Za-z_][A-Za-z0-9_]*)""").findAll(body)) {
                if (useIsRisky(ref.groupValues[1], match.range.first, true)) risky = true
            }
            for (bare in Regex("""(?<![A-Za-z0-9_$])([A-Za-z_][A-Za-z0-9_]*)""")
                .findAll(body)) {
                if (useIsRisky(bare.groupValues[1], match.range.first, false)) risky = true
            }
        }
        // Numeric tests: [ "$x" -gt 0 ], [[ $x -eq 1 ]], test "$x" -lt 2.
        for (match in Regex(
            """(?:\[\[?|\btest\b)[^\]\n]*?"?\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?"?\s+-(?:eq|ne|gt|ge|lt|le)\b""")
            .findAll(command)) {
            if (useIsRisky(match.groupValues[1], match.range.first, false)) risky = true
        }
        // kill/killall of a substitution-derived PID, or directly of a
        // substitution result that may be empty.
        for (match in Regex("""\b(?:kill|killall)\b([^;\n|&]*)""").findAll(command)) {
            val args = match.groupValues[1]
            if (args.contains("$(") || args.contains('`')) risky = true
            for (ref in Regex("""\$\{?([A-Za-z_][A-Za-z0-9_]*)""").findAll(args)) {
                if (useIsRisky(ref.groupValues[1], match.range.first, false)) risky = true
            }
        }
        if (!risky) return null
        return "[note: arithmetic/PID guard: a command-substitution value may be empty, " +
            "multi-line, or non-numeric. Take the first line, default empty to 0, and " +
            "reject non-digits before arithmetic or kill; validate PID with a numeric " +
            "case check covering empty and non-digits, e.g. " +
            "case \"\$pid\" in ''|*[!0-9]*) exit 1;; esac.]"
    }

    /**
     * Advisory: Python JSON fields are nullable. Calling a str method
     * directly on dict.get(...) / a subscript / a variable assigned
     * from .get(...) crashes with AttributeError: 'NoneType' object
     * has no attribute 'endswith' when the field is null or missing.
     * Guard with (value or "") or isinstance(value, str) first, and
     * filter None before iterating. A guard on the same expression
     * silences the note.
     */
    internal fun pythonNullableNote(command: String): String? {
        if (!Regex("""\bpython3?(\.\d+)?\b""").containsMatchIn(command) &&
            ".py" !in command) return null
        val methods = "endswith|startswith|strip|lstrip|rstrip|split|rsplit|lower|upper|replace|find|format"
        // Chained: x.get("k").endswith( / x["k"].strip(
        // Chained .get with a non-null default (.get("k", "")) is
        // guarded; only a bare .get("k").method( counts.
        val chained = Regex("""\.get\s*\(([^)]*)\)\s*\.($methods)\s*\(""")
            .findAll(command).any {
                val args = it.groupValues[1]
                val default = args.substringAfter(',', "").trim()
                "," !in args || default.isEmpty() ||
                    default in setOf("None", "null")
            } ||
            Regex("""\[[^\]]+\]\s*\.($methods)\s*\(""").containsMatchIn(command)
        // Variable assigned from .get(...) then used unguarded.
        var varHit = false
        val assign = Regex("""(?m)^\s*([A-Za-z_]\w*)\s*=\s*[^\n]*\.get\s*\(""")
        for (m in assign.findAll(command)) {
            val v = m.groupValues[1]
            val rest = command.substring(m.range.last + 1)
            val use = Regex("""\b$v\s*\.($methods)\s*\(""").find(rest) ?: continue
            val beforeUse = rest.substring(0, use.range.first)
            // Guard scope is beforeUse only: a later (v or "") must
            // not silence an earlier unguarded v.strip().
            val guarded = Regex("""\(\s*$v\s+or\s+""").containsMatchIn(beforeUse) ||
                Regex("""isinstance\s*\(\s*$v\s*,""").containsMatchIn(beforeUse) ||
                Regex("""\bif\s+$v\b""").containsMatchIn(beforeUse) ||
                Regex("""\b$v\s+is\s+not\s+None\b""").containsMatchIn(beforeUse) ||
                Regex("""\b$v\s*=\s*\(\s*$v\s+or\s+""").containsMatchIn(beforeUse)
            // Assignment itself with `or ""` default is guarded, and
            // so is .get("k", "") with a non-null default assigned to
            // a variable (Dec 30, 2026 worldbook edit false positive:
            // c = e.get("content", "") then c.rstrip()).
            val assignLine = command.substring(m.range.first,
                command.indexOf('\n', m.range.first).let { if (it < 0) command.length else it })
            val getArgs = Regex("""\.get\s*\(([^)]*)\)""")
                .find(assignLine)?.groupValues?.get(1).orEmpty()
            val default = getArgs.substringAfter(',', "").trim()
            val nonNullDefault = "," in getArgs && default.isNotEmpty() &&
                default !in setOf("None", "null")
            if (!guarded && !nonNullDefault &&
                !Regex("""\)\s+or\s+["']""").containsMatchIn(assignLine)) {
                varHit = true; break
            }
        }
        if (!chained && !varHit) return null
        return "[note: Python JSON fields are nullable; guard before str methods: " +
            "use (value or \"\").endswith(...), isinstance(value, str), or filter None " +
            "([x for x in items if x is not None]) before .strip/.endswith/etc. " +
            "Unguarded null crashes with AttributeError: 'NoneType' object has no attribute.]"
    }

    private fun pythonNullableWarning(
        command: String, segments: List<Segment>,
    ): Pair<Int, String>? {
        val note = pythonNullableNote(command) ?: return null
        val at = segments.firstOrNull()?.start ?: 0
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    private fun arithmeticGuardWarning(
        command: String, segments: List<Segment>,
    ): Pair<Int, String>? {
        val note = arithmeticGuardNote(command) ?: return null
        val at = segments.firstOrNull()?.start ?: 0
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    /**
     * Advisory warnings (never blocks): mksh/Android sh flock on an FD
     * (`exec 9>lock; flock 9`) is unreliable, prefer file+command form
     * (`flock /path/lock command...`); and `exec flock ...` under setsid
     * or backgrounding lets children inherit the lock FD and hold the
     * lock past the parent. Clean scoped `flock file command` is silent.
     */
    private fun flockWarning(segment: Segment, tokens: List<Token>, nextOp: String?): Pair<Int, String>? {
        val words = tokens.filter { !it.redirect }
        val flockIndex = words.indexOfFirst { basename(it.value) == "flock" }
        if (flockIndex < 0) return null
        val args = words.drop(flockIndex + 1).map { it.value }
            .dropWhile { it.startsWith("-") }
        val fdForm = args.firstOrNull()?.matches(Regex("[0-9]+")) == true
        val names = words.map { basename(it.value) }
        val inheritance = "exec" in names && ("setsid" in names || nextOp == "&")
        val note = when {
            fdForm -> "[note: flock on FD ${args.first()} is unreliable under mksh/Android sh; " +
                "use file+command form instead: flock /path/to/lock command...]"
            inheritance -> "[note: exec flock under setsid/background: children inherit the " +
                "lock FD and can hold the lock past the parent; scope flock to the " +
                "command (flock /path/to/lock command...) or close the FD in children.]"
            else -> return null
        }
        val at = words.firstOrNull()?.start ?: segment.start
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    /**
     * Advisory: backup/temp files created or copied into KernelSU/Magisk
     * boot-script dirs (service.d, post-fs-data.d, boot-completed.d) can
     * be executed at boot. Keep backups outside those dirs.
     */
    private fun bootDirBackupWarning(segment: Segment, tokens: List<Token>): Pair<Int, String>? {
        val words = tokens.filter { !it.redirect }.map { it.value }
        val text = words.joinToString(" ") + " " + tokens.filter { it.redirect }.joinToString(" ") { it.raw }
        val bootDir = Regex("(service\\.d|post-fs-data\\.d|boot-completed\\.d)/").containsMatchIn(text)
        if (!bootDir) return null
        val backup = Regex("(?i)\\.(bak|old|tmp|orig|save)(\\b|[^a-z0-9])").containsMatchIn(text) ||
            Regex("(?i)(~|\\.bak\\.|\\.tmp\\.)").containsMatchIn(text)
        val creates = words.firstOrNull()?.let { basename(it) } in
            setOf("cp", "mv", "install", "tee", "touch", "ln") ||
            tokens.any { it.redirect && '>' in it.raw }
        if (!backup || !creates) return null
        val note = "[note: backup/temp file into a boot-script dir (service.d/" +
            "post-fs-data.d/boot-completed.d): KernelSU/Magisk may execute it at boot; " +
            "keep backups outside those dirs.]"
        val at = tokens.firstOrNull()?.start ?: segment.start
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    /**
     * Advisory: `pgrep -f pattern` and proc cmdline greps match the
     * scanning shell's own command line unless the pattern uses the
     * bracket trick ([p]attern) or excludes the scanner PID.
     */
    private fun selfMatchWarning(segment: Segment, tokens: List<Token>, command: String): Pair<Int, String>? {
        val words = tokens.filter { !it.redirect }.map { it.value }
        val text = words.joinToString(" ")
        val pgrepFull = Regex("\\bpgrep\\b[^;|&]*\\s-[a-zA-Z]*f").containsMatchIn(text)
        val procCmdline = "/proc/" in text && "cmdline" in text &&
            Regex("\\b(grep|egrep|fgrep|rg)\\b").containsMatchIn(text)
        if (!pgrepFull && !procCmdline) return null
        val bracketTrick = Regex("\\[[^\\]]\\]").containsMatchIn(text)
        // Exclusion may sit in a later pipeline segment (grep -v $$).
        val pidExclusion = listOf("\$\$", "\$PPID", "grep -v", "exclude").any { it in command } ||
            Regex("\\bpid\\b.*(!=|-ne)").containsMatchIn(text.lowercase())
        if (bracketTrick || pidExclusion) return null
        val note = "[note: self-matching scanner: pgrep -f / /proc cmdline grep can match " +
            "this shell's own command line; use the bracket trick ([p]attern) or exclude the scanner PID.]"
        val at = tokens.firstOrNull()?.start ?: segment.start
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    /**
     * Advisory: hand-rolled /proc cmdline scanners that keep only
     * split(null)[0] search argv0 alone. For scripts argv0 is the
     * interpreter (/system/bin/sh, python3) and the script path is argv1,
     * so the scan silently finds nothing. Search the full cmdline with
     * nulls replaced by spaces and exclude the scanner PID.
     */
    private fun cmdlineArgv0Warning(
        command: String,
        segments: List<Segment>,
        heredocs: List<HeredocInfo>,
    ): Pair<Int, String>? {
        if ("/proc/" !in command || "cmdline" !in command) return null
        val argv0Only = Regex(
            """split\s*\(\s*b?["'](?:\\x00|\\0|\\u0000)["']\s*\)\s*\[\s*0\s*]"""
        ).find(command) ?: return null
        val searches = Regex(
            """\b(re\.(search|match|findall)|search|match|find|contains)\b|\bin\s+\w+"""
        ).containsMatchIn(command)
        if (!searches) return null
        val heredoc = heredocs.firstOrNull {
            it.bodyStart >= 0 && argv0Only.range.first in it.bodyStart until it.bodyEnd
        }
        val anchor = heredoc?.operatorStart ?: argv0Only.range.first
        val segment = segments.firstOrNull { anchor in it.start until it.end }
            ?: segments.firstOrNull() ?: return null
        if (segment.prevOp in setOf("|", "|&", "||")) return null
        val note = "[note: /proc cmdline scanner keeps only argv0 via split(null)[0]: " +
            "for scripts argv0 is the interpreter and the script path is argv1, so this " +
            "can silently find nothing; search the full cmdline instead " +
            "(replace null bytes with spaces) and exclude your own PID.]"
        val at = segment.start + command.substring(segment.start, segment.end)
            .indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        return at to "echo '${note.replace("'", "'\\''")}' >&2; "
    }

    private fun segmentsEndAfterParen(command: String, from: Int): Int {
        var j = from
        while (j < command.length && command[j] != ')') j++
        return if (j < command.length) j + 1 else command.length
    }

    private class Check(
        val command: String,
        val label: String,
        val scriptValue: String,
        val scriptRaw: String? = null,
        /** Full block note; null uses the shell-script note in [analyze]. */
        val note: String? = null,
    )

    /** `sh [flags] script ...` / `busybox sh script ...`. */
    private fun interpreterCheck(tokens: List<Token>, cmdIndex: Int, prefix: String): Check? {
        var i = cmdIndex
        var interpRaw = tokens[i].raw
        var interpName = basename(tokens[i].value)
        i++
        if (interpName == "busybox") {
            val sub = nextWord(tokens, i) ?: return null
            if (basename(sub.first.value) !in SHELLS) return null
            interpRaw = "$interpRaw ${sub.first.raw}"
            interpName = basename(sub.first.value)
            i = sub.second
        }
        // Flags: bail on -c (inline), -n (already a check), -s (stdin),
        // --help/--version, and anything unrecognized.
        while (true) {
            val next = nextWord(tokens, i) ?: return null
            val (t, after) = next
            val v = t.value
            when {
                v == "--" -> { i = after; break }
                v == "-" || !v.startsWith("-") -> break
                v.startsWith("--") -> when {
                    v in setOf("--login", "--posix", "--norc", "--noprofile",
                        "--restricted", "--verbose", "--debugger") -> i = after
                    v in setOf("--rcfile", "--init-file") -> {
                        val value = nextWord(tokens, after) ?: return null
                        i = value.second
                    }
                    v.startsWith("--rcfile=") || v.startsWith("--init-file=") -> i = after
                    else -> return null
                }
                else -> {
                    val cluster = v.drop(1)
                    if (cluster.any { it in "cns" }) return null
                    if (cluster.endsWith("o") || cluster.endsWith("O")) {
                        val value = nextWord(tokens, after) ?: return null
                        i = value.second
                    } else i = after
                }
            }
        }
        val script = nextWord(tokens, i)?.first ?: return null
        if (!isScriptFileToken(script)) return null
        return Check("$prefix$interpRaw -n ${script.raw}", "$interpName -n", script.value, script.raw)
    }

    /** `. ./x.sh` / `source ./x.sh`: current shell is unknown, check both. */
    private fun sourceCheck(tokens: List<Token>, cmdIndex: Int, prefix: String): Check? {
        val script = nextWord(tokens, cmdIndex + 1)?.first ?: return null
        if ('/' !in script.value || !isScriptFileToken(script)) return null
        val extInterp = EXT_INTERPRETER.entries.firstOrNull {
            script.value.lowercase(Locale.ROOT).endsWith(it.key)
        }?.value
        return if (extInterp != null && extInterp != "sh") {
            Check("$prefix$extInterp -n ${script.raw}", "$extInterp -n", script.value, script.raw)
        } else {
            fallbackCheck(prefix, script)
        }
    }

    /** `./x.sh`, `/data/adb/study-guard-run.sh`, extensionless with shell shebang. */
    private fun directCheck(cmd: Token, prefix: String, cwd: File?): Check? {
        if (!isScriptFileToken(cmd) || cmd.value.endsWith("/")) return null
        val extInterp = EXT_INTERPRETER.entries.firstOrNull {
            cmd.value.lowercase(Locale.ROOT).endsWith(it.key)
        }?.value
        val firstLine = readFirstLine(cmd, cwd)
        val shebang = shebangInterpreter(firstLine)
        return when {
            shebang != null && shebang !in SHELLS -> null // e.g. python script
            shebang != null ->
                Check("$prefix$shebang -n ${cmd.raw}", "$shebang -n", cmd.value, cmd.raw)
            firstLine != null -> // readable, no shebang: extension decides
                extInterp?.let { Check("$prefix$it -n ${cmd.raw}", "$it -n", cmd.value, cmd.raw) }
            extInterp == null -> null // extensionless and unreadable: unknown
            extInterp != "sh" ->
                Check("$prefix$extInterp -n ${cmd.raw}", "$extInterp -n", cmd.value, cmd.raw)
            // .sh but shebang unknown (root-owned, remote, $-path): it may be
            // a bash script, so accept either parser instead of false-blocking.
            else -> fallbackCheck(prefix, cmd)
        }
    }

    private fun fallbackCheck(prefix: String, script: Token): Check = Check(
        "${prefix}bash -n ${script.raw} 2>/dev/null || ${prefix}sh -n ${script.raw}",
        "bash -n/sh -n",
        script.value,
        script.raw,
    )

    /**
     * `python3 - <<'PY' ... PY`: syntax-check the heredoc body with the same
     * interpreter's `compile` before the script runs. Deliberately narrow,
     * anything else returns null (left untouched):
     * - the first argument word is exactly `-` (stdin script; `-c`/`-m`/flag
     *   shapes and a bare `python3 <<'PY'` are not checked),
     * - exactly one heredoc in the segment, with a quoted delimiter (an
     *   unquoted body is shell-expanded before Python sees it) and a
     *   terminator line present,
     * - no other stdin redirect that could override the heredoc.
     * Args after `-` are fine: they are the script's argv, not its source.
     */
    private fun pythonHeredocCheck(
        tokens: List<Token>,
        cmdIndex: Int,
        prefix: String,
        segment: Segment,
        heredocs: List<HeredocInfo>,
        command: String,
    ): Check? {
        val cmd = tokens[cmdIndex]
        val firstArg = nextWord(tokens, cmdIndex + 1)?.first ?: return null
        if (firstArg.value != "-") return null
        val inSegment = heredocs.filter { it.operatorStart in segment.start until segment.end }
        if (inSegment.size != 1) return null
        val heredoc = inSegment.single()
        if (!heredoc.quoted || heredoc.ambiguousDelimiter || !heredoc.terminated || heredoc.bodyStart < 0) return null
        // A non-heredoc stdin redirect (< file, 0<&1, <>) could win over the
        // heredoc, making the checked body not the executed source.
        if (tokens.any { it.redirect && '<' in it.raw && !it.raw.matches(Regex("0?<<-?")) }) {
            return null
        }
        var body = command.substring(heredoc.bodyStart, heredoc.bodyEnd)
        if (heredoc.stripTabs) {
            // <<- strips leading tabs (only tabs) from each body line.
            body = body.split('\n').joinToString("\n") { it.trimStart('\t') }
        }
        if ('\u0000' in body) return null // cannot ride in an argv string
        if (body.toByteArray(Charsets.UTF_8).size > MAX_PYTHON_HEREDOC_BYTES) return null
        val name = basename(cmd.value)
        val escaped = body.replace("'", "'\\''")
        return Check(
            command = "$prefix${cmd.raw} -c " +
                "'import sys; compile(sys.argv[1] if sys.version_info[0]<3 else sys.argv[1].encode(\"utf-8\",\"surrogateescape\"),\"<stdin>\",\"exec\")' " +
                "'$escaped'",
            label = "$name compile",
            scriptValue = "$name heredoc",
            note = MARKER + " python syntax check failed for $name heredoc " +
                "($name compile); the script did not run. Fix the Python " +
                "syntax, then retry.]",
        )
    }

    private fun isScriptFileToken(t: Token): Boolean =
        !t.redirect && !t.hasSubstitution && !t.hasGlob &&
            t.value.isNotEmpty() && t.value != "-" &&
            t.value != "/dev/stdin" && !t.value.startsWith("/dev/fd/") &&
            !t.value.contains('\n')

    private fun isSyntaxCheckOf(tokens: List<Token>, scriptValue: String): Boolean {
        val words = tokens.filter { !it.redirect }.map { it.value }
        return words.size >= 3 && basename(words[0]) in SHELLS &&
            words[1] == "-n" && words[2] == scriptValue
    }

    private fun readFirstLine(cmd: Token, cwd: File?): String? {
        if (cwd == null || '$' in cmd.value || '~' in cmd.value) return null
        return runCatching {
            val f = if (cmd.value.startsWith("/")) File(cmd.value) else File(cwd, cmd.value)
            if (!f.isFile) return null
            f.inputStream().use { input ->
                val buf = ByteArray(256)
                val n = input.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8).lineSequence().firstOrNull() ?: ""
            }
        }.getOrNull()
    }

    // -- wrappers -------------------------------------------------------------

    /**
     * Tokens consumed by a known wrapper at [i], 0 if tokens[i] is not a
     * wrapper, or -1 for a wrapper shape we do not understand (bail out).
     */
    private fun consumeWrapper(tokens: List<Token>, i: Int): Int? {
        val name = basename(tokens[i].value)
        fun word(j: Int): Token? = nextWord(tokens, j)?.first
        fun after(j: Int): Int = nextWord(tokens, j)?.second ?: tokens.size
        return when (name) {
            "nohup", "setsid" -> {
                var j = i + 1
                while (word(j)?.value?.startsWith("-") == true) j = after(j)
                j - i
            }
            "command" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: break
                    if (v == "-p") j = after(j)
                    else if (v.startsWith("-")) return -1 // -v/-V: lookup, not exec
                    else break
                }
                j - i
            }
            "exec" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: break
                    when {
                        v == "-a" -> j = after(after(j))
                        v in setOf("-c", "-l", "-cl", "-lc") -> j = after(j)
                        v.startsWith("-") -> return -1
                        else -> break
                    }
                }
                j - i
            }
            "env" -> {
                var j = i + 1
                while (true) {
                    val t = word(j) ?: break
                    val v = t.value
                    when {
                        isAssignment(t) -> j = after(j)
                        v == "--" -> { j = after(j); break }
                        v in setOf("-i", "-0", "--ignore-environment", "--null", "-v") -> j = after(j)
                        v in setOf("-u", "--unset", "-C", "--chdir") -> j = after(after(j))
                        v.startsWith("--unset=") || v.startsWith("--chdir=") -> j = after(j)
                        v.startsWith("-") -> return -1
                        else -> break
                    }
                }
                j - i
            }
            "timeout" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: return -1
                    when {
                        v in setOf("-k", "-s", "--kill-after", "--signal") -> j = after(after(j))
                        v.startsWith("--kill-after=") || v.startsWith("--signal=") -> j = after(j)
                        v in setOf("--foreground", "--preserve-status", "-v", "--verbose") -> j = after(j)
                        v.startsWith("-") && v != "-" -> return -1
                        else -> break
                    }
                }
                if (word(j) == null) return -1
                after(j) - i // also consume the duration
            }
            "nice" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: break
                    when {
                        v == "-n" || v == "--adjustment" -> j = after(after(j))
                        v.startsWith("--adjustment=") || v.matches(Regex("-\\d+")) -> j = after(j)
                        v.startsWith("-") -> return -1
                        else -> break
                    }
                }
                j - i
            }
            "stdbuf" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: break
                    when {
                        v in setOf("-i", "-o", "-e", "--input", "--output", "--error") ->
                            j = after(after(j))
                        v.matches(Regex("-[ioe].+")) ||
                            v.startsWith("--input=") || v.startsWith("--output=") ||
                            v.startsWith("--error=") -> j = after(j)
                        v.startsWith("-") -> return -1
                        else -> break
                    }
                }
                j - i
            }
            "sudo" -> {
                var j = i + 1
                while (true) {
                    val t = word(j) ?: break
                    val v = t.value
                    when {
                        isAssignment(t) -> j = after(j)
                        v == "--" -> { j = after(j); break }
                        v in setOf("-u", "-g", "-h", "-p", "-C", "-T", "-U", "-D",
                            "--user", "--group", "--host", "--prompt", "--chdir") ->
                            j = after(after(j))
                        v.startsWith("--user=") || v.startsWith("--group=") ||
                            v.startsWith("--host=") || v.startsWith("--prompt=") ||
                            v.startsWith("--chdir=") -> j = after(j)
                        v in setOf("-E", "-H", "-n", "-b", "-i", "-s", "-S", "-A",
                            "--preserve-env", "--set-home", "--non-interactive",
                            "--background", "--login", "--shell", "--stdin", "--askpass") ->
                            j = after(j)
                        v.startsWith("-") -> return -1 // -l/-v/-k/-e: no command runs
                        else -> break
                    }
                }
                j - i
            }
            "doas" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: break
                    when {
                        v == "--" -> { j = after(j); break }
                        v == "-u" || v == "-C" -> j = after(after(j))
                        v in setOf("-L", "-n", "-s") -> j = after(j)
                        v.startsWith("-") -> return -1
                        else -> break
                    }
                }
                j - i
            }
            "flock" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: return -1
                    when {
                        v in setOf("-w", "--timeout", "-E", "--conflict-exit-code") ->
                            j = after(after(j))
                        v.startsWith("--timeout=") || v.startsWith("--conflict-exit-code=") ->
                            j = after(j)
                        v in setOf("-s", "-x", "-n", "-u", "-o", "-e", "--shared",
                            "--exclusive", "--nonblock", "--nb", "--unlock", "--close",
                            "--no-fork", "-F") -> j = after(j)
                        v.startsWith("-") && v != "-" -> return -1
                        else -> break
                    }
                }
                if (word(j) == null) return -1
                after(j) - i // also consume the lockfile/fd
            }
            "runuser" -> {
                var j = i + 1
                while (true) {
                    val v = word(j)?.value ?: break
                    when {
                        v == "--" -> { j = after(j); break }
                        v in setOf("-u", "--user", "-g", "--group", "-G", "--supp-group",
                            "-s", "--shell") -> j = after(after(j))
                        v.startsWith("--user=") || v.startsWith("--group=") ||
                            v.startsWith("--supp-group=") || v.startsWith("--shell=") ->
                            j = after(j)
                        v in setOf("-l", "--login", "-m", "-p", "--preserve-environment",
                            "--pty", "-P", "--reset-env", "-w") -> j = after(j)
                        v.startsWith("-") -> return -1 // -c/--command: inline command, not a script file
                        else -> break
                    }
                }
                j - i
            }
            else -> null
        }
    }

    private fun isAssignment(t: Token): Boolean =
        t.raw.firstOrNull()?.let { it.isLetter() || it == '_' } == true &&
            t.value.matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL))

    private fun basename(path: String): String =
        path.substringAfterLast('/').lowercase(Locale.ROOT)

    /** Next non-redirect token at/after [from], with the index after it. */
    private fun nextWord(tokens: List<Token>, from: Int): Pair<Token, Int>? {
        var j = from
        while (j < tokens.size) {
            val t = tokens[j]
            if (t.redirect) {
                j++
                if (t.redirectNeedsTarget && j < tokens.size) j++
            } else return t to j + 1
        }
        return null
    }

    // -- segment splitting ------------------------------------------------------

    /**
     * One heredoc operator and, once its body line range is scanned, where
     * the body sits in the full command. [bodyStart]/[bodyEnd] delimit the
     * raw body (excluding the terminator line); [terminated] is false when
     * no terminator line was found before EOF.
     */
    private class HeredocInfo(
        val operatorStart: Int,
        val delim: String,
        val stripTabs: Boolean,
        val quoted: Boolean,
        val ambiguousDelimiter: Boolean = false,
    ) {
        var bodyStart: Int = -1
        var bodyEnd: Int = -1
        var terminated: Boolean = false
    }

    /**
     * Splits into top-level segments at `;`, `&&`, `||`, `|`, `&`, newline,
     * `;;`, and standalone `(`/`)`. Quotes, `$(...)`, backticks, comments,
     * and heredoc bodies are opaque. Each segment records the operator that
     * preceded it. Also returns every heredoc found, with body ranges, so
     * [pythonHeredocCheck] can recover a Python heredoc's source.
     */
    private fun splitSegments(command: String): Pair<List<Segment>, List<HeredocInfo>> {
        val segments = mutableListOf<Segment>()
        val heredocs = ArrayDeque<HeredocInfo>()
        val allHeredocs = mutableListOf<HeredocInfo>()
        var start = 0
        var prevOp = ""
        var i = 0
        val n = command.length

        fun emit(end: Int, nextOp: String, nextStart: Int) {
            if (command.substring(start, end).isNotBlank()) {
                segments += Segment(start, end, prevOp)
            }
            prevOp = nextOp
            start = nextStart
        }

        while (i < n) {
            val c = command[i]
            when {
                c == '\'' -> i = skipQuoted(command, i, '\'')
                c == '"' -> i = skipQuoted(command, i, '"')
                c == '\\' -> i += 2
                c == '`' -> i = skipBacktick(command, i)
                c == '$' && i + 1 < n && command[i + 1] in "({" ->
                    i = skipBalanced(command, i + 1)
                c == '#' && (i == 0 || command[i - 1] in " \t\n;&|()") -> {
                    while (i < n && command[i] != '\n') i++
                }
                c == '<' && command.startsWith("<<", i) && !command.startsWith("<<<", i) -> {
                    val parsed = parseHeredoc(command, i)
                    if (parsed != null) {
                        heredocs.addLast(parsed.first)
                        allHeredocs += parsed.first
                        i = parsed.second
                    } else i++
                }
                c == '\n' -> {
                    emit(i, "\n", i + 1)
                    i++
                    while (heredocs.isNotEmpty() && i < n) {
                        val heredoc = heredocs.removeFirst()
                        val (next, bodyEnd, terminated) =
                            skipHeredocBody(command, i, heredoc.delim, heredoc.stripTabs)
                        heredoc.bodyStart = i
                        heredoc.bodyEnd = bodyEnd
                        heredoc.terminated = terminated
                        i = next
                    }
                    start = i
                }
                command.startsWith("&&", i) -> { emit(i, "&&", i + 2); i += 2 }
                command.startsWith("||", i) -> { emit(i, "||", i + 2); i += 2 }
                command.startsWith(";;&", i) -> { emit(i, ";;", i + 3); i += 3 }
                command.startsWith(";;", i) || command.startsWith(";&", i) -> {
                    emit(i, ";;", i + 2); i += 2
                }
                command.startsWith("|&", i) -> { emit(i, "|&", i + 2); i += 2 }
                c == '|' -> { emit(i, "|", i + 1); i++ }
                c == ';' -> { emit(i, ";", i + 1); i++ }
                c == '&' && (i + 1 >= n || command[i + 1] != '>') &&
                    (i == 0 || command[i - 1] !in "><") -> { emit(i, "&", i + 1); i++ }
                c == '(' -> { emit(i, "(", i + 1); i++ }
                c == ')' -> { emit(i, ")", i + 1); i++ }
                else -> i++
            }
        }
        emit(n, "", n)
        return segments to allHeredocs
    }

    /** Parses `<<[-]['"]DELIM['"]` at [i]; returns the heredoc to end offset. */
    private fun parseHeredoc(command: String, i: Int): Pair<HeredocInfo, Int>? {
        var j = i + 2
        var stripTabs = false
        if (j < command.length && command[j] == '-') { stripTabs = true; j++ }
        while (j < command.length && command[j] in " \t") j++
        if (j >= command.length) return null
        val quote = command[j].takeIf { it == '\'' || it == '"' }
        if (quote != null) j++
        val delimStart = j
        while (j < command.length &&
            (command[j].isLetterOrDigit() || command[j] in "_.-")
        ) j++
        if (j == delimStart) return null
        val delim = command.substring(delimStart, j)
        if (quote != null) {
            if (j >= command.length || command[j] != quote) return null
            j++
        }
        if (j >= command.length || command[j] in " \t\r\n;&|<>()") {
            return HeredocInfo(i, delim, stripTabs, quoted = quote != null) to j
        }
        // Concatenated delimiter word <<'PY'x: true delim is PYx.
        val full = StringBuilder(delim)
        while (j < command.length && command[j] !in " \t\r\n;&|<>()") {
            when (command[j]) {
                '\'', '"' -> {
                    val end = skipQuoted(command, j, command[j])
                    val closed = end > j + 1 && end <= command.length && command[end - 1] == command[j]
                    full.append(command.substring(j + 1, if (closed) end - 1 else end))
                    j = end
                }
                '\\' -> { if (j + 1 < command.length && command[j + 1] != '\n') full.append(command[j + 1]); j += 2 }
                else -> { full.append(command[j]); j++ }
            }
        }
        return HeredocInfo(i, full.toString(), stripTabs, quoted = quote != null, ambiguousDelimiter = true) to j
    }

    /**
     * Skips a heredoc body starting at [from]. Returns (offset after the
     * terminator line, offset where the body ends, terminator found). The
     * skip itself is unchanged from before body ranges were recorded.
     */
    private fun skipHeredocBody(
        command: String,
        from: Int,
        delim: String,
        stripTabs: Boolean,
    ): Triple<Int, Int, Boolean> {
        var i = from
        while (i < command.length) {
            val lineEnd = command.indexOf('\n', i).let { if (it < 0) command.length else it }
            val line = command.substring(i, lineEnd)
            val candidate = if (stripTabs) line.trimStart('\t') else line
            val next = if (lineEnd < command.length) lineEnd + 1 else lineEnd
            if (candidate == delim) return Triple(next, i, true)
            i = next
        }
        return Triple(i, command.length, false)
    }

    private fun skipQuoted(s: String, i: Int, quote: Char): Int {
        var j = i + 1
        while (j < s.length) {
            when {
                quote == '"' && s[j] == '\\' -> j += 2
                quote == '"' && s[j] == '$' && j + 1 < s.length && s[j + 1] in "({" ->
                    j = skipBalanced(s, j + 1)
                quote == '"' && s[j] == '`' -> j = skipBacktick(s, j)
                s[j] == quote -> return j + 1
                else -> j++
            }
        }
        return j
    }

    private fun skipBacktick(s: String, i: Int): Int {
        var j = i + 1
        while (j < s.length) {
            if (s[j] == '\\') j += 2
            else if (s[j] == '`') return j + 1
            else j++
        }
        return j
    }

    /** Skips a balanced `(...)` or `{...}` starting at the opening char. */
    private fun skipBalanced(s: String, i: Int): Int {
        val open = s[i]
        val close = if (open == '(') ')' else '}'
        var depth = 0
        var j = i
        while (j < s.length) {
            when (s[j]) {
                '\'' -> j = skipQuoted(s, j, '\'')
                '"' -> j = skipQuoted(s, j, '"')
                '`' -> j = skipBacktick(s, j)
                '\\' -> j += 2
                open -> { depth++; j++ }
                close -> { depth--; j++; if (depth == 0) return j }
                else -> j++
            }
        }
        return j
    }

    // -- tokenizing -------------------------------------------------------------

    /**
     * Tokenizes one segment. [base] is the segment offset in the full
     * command, so token starts are absolute. Redirect operators become their
     * own tokens; quoted text is unquoted into [Token.value] while
     * [Token.raw] keeps the exact source text for verbatim reuse in the
     * inserted check.
     */
    private fun tokenize(text: String, base: Int): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c in " \t\r") { i++; continue }
            if (c == '#' && (i == 0 || text[i - 1] in " \t")) break // comment to segment end
            val start = i
            // Redirect operator, optionally fd-prefixed (2>, >>, <, &>, 2>&1).
            val redirectEnd = redirectOperatorEnd(text, i)
            if (redirectEnd != null) {
                val raw = text.substring(i, redirectEnd)
                val needsTarget = !raw.matches(Regex(".*[<>]&[0-9-]+"))
                tokens += Token(raw, raw, base + start, redirect = true,
                    redirectNeedsTarget = needsTarget)
                i = redirectEnd
                continue
            }
            val value = StringBuilder()
            var substitution = false
            var glob = false
            while (i < n) {
                val ch = text[i]
                when {
                    ch in " \t\r" -> break
                    ch == '\'' -> {
                        val end = skipQuoted(text, i, '\'')
                        val innerEnd = if (end > i + 1 && text[end - 1] == '\'') end - 1 else end
                        value.append(text.substring(i + 1, innerEnd))
                        i = end
                    }
                    ch == '"' -> {
                        val end = skipQuoted(text, i, '"')
                        val innerEnd = if (end > i + 1 && text[end - 1] == '"') end - 1 else end
                        value.append(unquoteDouble(text.substring(i + 1, innerEnd)))
                        if (text.substring(i, end).contains("$(") ||
                            text.substring(i, end).contains('`')
                        ) substitution = true
                        i = end
                    }
                    ch == '\\' && i + 1 < n -> { value.append(text[i + 1]); i += 2 }
                    ch == '$' && i + 1 < n && text[i + 1] in "({" -> {
                        val end = skipBalanced(text, i + 1)
                        value.append(text.substring(i, end))
                        if (text[i + 1] == '(') substitution = true
                        i = end
                    }
                    ch == '`' -> {
                        val end = skipBacktick(text, i)
                        value.append(text.substring(i, end))
                        substitution = true
                        i = end
                    }
                    ch == '<' || ch == '>' -> {
                        // Process substitution <(...) / >(...) is one word.
                        if (i + 1 < n && text[i + 1] == '(' && i == start) {
                            val end = skipBalanced(text, i + 1)
                            value.append(text.substring(i, end))
                            substitution = true
                            i = end
                        } else break
                    }
                    else -> {
                        if (ch in "*?[") glob = true
                        value.append(ch)
                        i++
                    }
                }
            }
            if (i > start) {
                tokens += Token(text.substring(start, i), value.toString(), base + start,
                    hasSubstitution = substitution, hasGlob = glob)
            } else i++ // defensive: never spin
        }
        return tokens
    }

    /** End offset of a redirect operator at [i], or null if none starts there. */
    private fun redirectOperatorEnd(text: String, i: Int): Int? {
        var j = i
        while (j < text.length && text[j].isDigit()) j++
        if (j >= text.length || text[j] !in "<>&") return null
        if (text[j] == '&' && (j + 1 >= text.length || text[j + 1] != '>')) return null
        if (j > i && text[j] == '&') return null
        // A bare number not followed by < or > is a word, handled above.
        if (text[j] == '&') { // &> or &>>
            j += 2
            if (j < text.length && text[j] == '>') j++
            return j
        }
        j++
        if (j < text.length && text[j] == text[j - 1] && text[j] in "<>") j++
        if (j < text.length && text[j - 1] == '<' && text[j] == '>') j++ // <>
        if (j < text.length && text[j] == '-') j++ // <<- heredoc
        if (j < text.length && text[j] == '&') {
            j++
            while (j < text.length && (text[j].isDigit() || text[j] == '-')) j++
        } else if (j < text.length && text[j] == '|') j++ // >| clobber
        return j
    }

    private fun unquoteDouble(inner: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < inner.length) {
            if (inner[i] == '\\' && i + 1 < inner.length && inner[i + 1] in "$`\"\\\n") {
                if (inner[i + 1] != '\n') sb.append(inner[i + 1])
                i += 2
            } else {
                sb.append(inner[i])
                i++
            }
        }
        return sb.toString()
    }
}
