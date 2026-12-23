package com.androidharness.app.data.env

/**
 * How much a privileged command can do to the phone, which decides whether the
 * agent has to ask first.
 *
 * - [READ] only looks at non-personal device state (battery, build properties,
 *   installed package names, a short allowlist of system files). It runs
 *   without a card.
 * - [CONTROL] acts on the phone or reads personal state: taps, opening apps,
 *   changing settings, reading the screen, logs, notifications or personal
 *   files. One Allow covers the rest of the chat.
 * - [DESTRUCTIVE] is hard or impossible to undo: uninstalling apps, wiping app
 *   data, deleting files, rebooting — and running a script or interpreter
 *   program file, whose contents this classifier cannot see and which can do
 *   any of the above. It asks every time, even in an allowed chat.
 *
 * Anything the classifier does not recognise is [CONTROL], so a command only
 * skips the card when every part of it is known to be a non-personal read.
 * The allowlists below are deliberately narrow: a new dumpsys service, a new
 * settings key or a new /proc file asks once per chat instead of silently
 * becoming a free read.
 */
enum class PhoneCommandRisk {
    READ, CONTROL, DESTRUCTIVE;

    companion object {
        fun of(command: String?): PhoneCommandRisk {
            // 2>&1, >/dev/null and 2>/dev/null only redirect output; drop them before splitting on & and |.
            val text = command?.trim().orEmpty()
                .replace(Regex("""\d?>&\d"""), " ").replace(Regex("""\d?>>?\s*/dev/null"""), " ")
            if (text.isBlank()) return CONTROL
            // A destructive command hidden in a substitution is still destructive.
            if (substitutions(text).any { of(it) == DESTRUCTIVE }) return DESTRUCTIVE
            val segments = splitSegments(text)
            if (segments.any { destructive(words(it), it) }) return DESTRUCTIVE
            // Substitutions and writes to files can hide anything, so they never count as reads.
            if ("$(" in text || '`' in text || '>' in text) return CONTROL
            return if (segments.isNotEmpty() && segments.all { read(words(it)) }) READ else CONTROL
        }

        /** Contents of `$(...)` and backtick substitutions, for recursive classification. */
        private fun substitutions(text: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            while (i < text.length) {
                when {
                    text.startsWith("$(", i) -> {
                        var depth = 1
                        var j = i + 2
                        while (j < text.length && depth > 0) {
                            if (text.startsWith("$(", j)) depth++ else if (text[j] == ')') depth--
                            j++
                        }
                        out += text.substring(i + 2, (j - 1).coerceAtLeast(i + 2))
                        i = j
                    }
                    text[i] == '`' -> {
                        val end = text.indexOf('`', i + 1)
                        if (end < 0) return out
                        out += text.substring(i + 1, end)
                        i = end + 1
                    }
                    else -> i++
                }
            }
            return out
        }

        private fun splitSegments(text: String): List<String> =
            text.split(Regex("""\|\||&&|[|;\n&]""")).map { it.trim() }.filter { it.isNotEmpty() }

        /** Words with quotes stripped and leading env assignments dropped; the program is reduced to its file name. */
        private fun words(segment: String): List<String> {
            val raw = Regex("""'[^']*'|"[^"]*"|\S+""").findAll(segment).map { it.value.trim('\'', '"') }.toList()
            val rest = raw.dropWhile { Regex("""[A-Za-z_][A-Za-z0-9_]*=.*""").matches(it) }
            return rest.mapIndexed { i, w -> if (i == 0) w.substringAfterLast('/') else w }
        }

        /** The subcommand: `pm list` and `cmd package list` both give "list". */
        private fun sub(w: List<String>): String? = if (w.firstOrNull() == "cmd") w.getOrNull(2) else w.getOrNull(1)

        private fun isPackageManager(w: List<String>) = w.firstOrNull() == "pm" || (w.firstOrNull() == "cmd" && w.getOrNull(1) == "package")

        private val destructivePackage = setOf(
            "uninstall", "clear", "disable", "disable-user", "disable-until-used", "hide", "suspend",
            "uninstall-system-updates", "remove-user", "trim-caches", "reset-permissions",
        )
        private val destructiveCommands = setOf("rm", "rmdir", "reboot", "wipe", "mkfs", "dd", "shred", "truncate", "format", "recovery", "fastboot")

        /** Programs that run another command; what they run is what counts. */
        private val wrappers = setOf("xargs", "busybox", "toybox", "nohup", "timeout", "env", "nice", "ionice", "su", "sudo", "time", "exec", "command")
        private val shells = setOf("sh", "bash", "ash", "mksh", "zsh", "dash")

        /**
         * Interpreters: given a program file they run code this classifier
         * cannot inspect, so they ask every time, like other destructive
         * commands. Given inline code, the code itself is classified.
         */
        private val interpreters = setOf(
            "python", "python3", "node", "nodejs", "perl", "ruby", "php", "lua", "tclsh",
            "awk", "gawk", "mawk", "busybox-awk",
        )

        /** Inline-code flags per interpreter family (`python -c`, `node -e`, `perl -e`…). */
        private val inlineFlags = setOf("-c", "-e", "--eval", "-r")

        private fun destructive(w: List<String>, segment: String = ""): Boolean {
            val program = w.firstOrNull() ?: return false
            // A program invoked by path from outside the system bin dirs is a
            // script or binary from storage: uninspectable, asks every time.
            val rawProgram = segment.trim().split(Regex("\\s+"))
                .dropWhile { Regex("[A-Za-z_][A-Za-z0-9_]*=.*").matches(it) }
                .firstOrNull().orEmpty().trim('\'', '"')
            if ('/' in rawProgram && listOf("/system/bin/", "/system/xbin/", "/vendor/bin/", "/apex/", "/bin/", "/usr/bin/")
                    .none { rawProgram.startsWith(it) }) return true
            if (program in shells || (program in setOf("su", "sudo") && w.any { it == "-c" || (it.startsWith("-") && 'c' in it.drop(1) && program == "su") })) {
                val script = inlineScript(w) ?: return program in shells && w.drop(1).any { !it.startsWith("-") }
                return of(script) == DESTRUCTIVE || scriptRunsDestructive(script)
            }
            if (program in interpreters) return interpreterDestructive(program, w)
            // A path-like program is a script or binary from storage: uninspectable, asks every time.
            if (program.contains('.') && program !in plainReaders) return true
            if (program in wrappers) {
                // Skip the wrapper's own options, numbers and env assignments
                // (timeout 10, nice -n 5, env FOO=1) to reach the command it runs.
                var inner = w.drop(1)
                while (inner.isNotEmpty()) {
                    val head = inner[0]
                    inner = when {
                        // Options that take a separate value: sudo -u root, timeout -k 5, env -u FOO.
                        head in setOf("-u", "-g", "-k", "-s", "-n", "-c", "--user", "--group", "--signal", "--kill-after") ->
                            inner.drop(2)
                        head.startsWith("-") || head.toDoubleOrNull() != null ||
                            head.matches(Regex("""\d+[smhd]""")) ||
                            Regex("""[A-Za-z_][A-Za-z0-9_]*=.*""").matches(head) -> inner.drop(1)
                        else -> break
                    }
                }
                return inner.isNotEmpty() && destructive(listOf(inner[0].substringAfterLast('/')) + inner.drop(1), inner.joinToString(" "))
            }
            return when {
                program in destructiveCommands -> true
                program == "eval" -> of(w.drop(1).joinToString(" ")) == DESTRUCTIVE
                isPackageManager(w) -> sub(w) in destructivePackage
                program == "svc" && w.getOrNull(1) == "power" && w.getOrNull(2) in setOf("shutdown", "reboot") -> true
                program == "settings" && w.getOrNull(1) in setOf("delete", "reset") -> true
                program == "am" && (w.any { "FACTORY_RESET" in it || "MASTER_CLEAR" in it } || w.getOrNull(1) == "kill-all") -> true
                program == "locksettings" && w.getOrNull(1) in setOf("clear", "set-pin", "set-password", "set-pattern") -> true
                program == "dpm" && w.getOrNull(1)?.startsWith("remove") == true -> true
                program == "find" && ("-delete" in w || w.windowed(2).any {
                    (it[0] == "-exec" || it[0] == "-execdir") && it[1].substringAfterLast('/') in destructiveCommands + interpreters + shells
                }) -> true
                else -> false
            }
        }

        /** The script after a `-c`-style flag (combined flags like `-lc` count), or null. */
        private fun inlineScript(w: List<String>): String? {
            for (i in 1 until w.size) {
                val arg = w[i]
                if (arg == "-c" || (arg.startsWith("-") && !arg.startsWith("--") && arg.length > 2 && arg.endsWith("c"))) {
                    return w.getOrNull(i + 1)
                }
            }
            return null
        }

        /**
         * Destructive verbs inside inline code that is not itself a shell
         * command list (`python -c "os.system('rm -rf /')"`). Word-boundary
         * matches only, so `warm` or `formatDate` do not trip it.
         */
        private fun scriptRunsDestructive(script: String): Boolean {
            val verbs = setOf("rm", "rmdir", "reboot", "wipe", "mkfs", "shred", "uninstall", "unlink", "rmtree", "removedirs", "factory_reset")
            return verbs.any { Regex("""(?<![A-Za-z0-9_])${Regex.escape(it)}(?![A-Za-z0-9_])""").containsMatchIn(script) }
        }

        private fun interpreterDestructive(program: String, w: List<String>): Boolean {
            val args = w.drop(1)
            // Inline code: classify the code, and scan it for destructive verbs.
            val inlineIndex = args.indexOfFirst { it in inlineFlags }
            if (inlineIndex >= 0) {
                val code = args.getOrNull(inlineIndex + 1) ?: return false
                return of(code) == DESTRUCTIVE || scriptRunsDestructive(code)
            }
            if (program in setOf("awk", "gawk", "mawk", "busybox-awk")) {
                // The first non-option argument is the program; system()/getline
                // can run or read anything, and a program file (-f) is uninspectable.
                if (args.any { it == "-f" || it.startsWith("-f") }) return true
                val code = args.firstOrNull { !it.startsWith("-") } ?: return false
                return "system" in code || "getline" in code || scriptRunsDestructive(code)
            }
            // A program file (or module) is code we cannot see: asks every time.
            // Bare `python3 --version` and friends stay CONTROL via read().
            return args.any { !it.startsWith("-") }
        }

        /** Programs that only print what they are given or what they find. */
        private val plainReaders = setOf(
            "getprop", "id", "whoami", "uname", "uptime", "date", "echo", "printf", "pwd", "which", "true",
            "df", "free", "nproc", "ps", "pidof", "sort", "uniq", "cut", "tr", "wc", "head", "tail", "cat",
            "grep", "egrep", "fgrep", "ls", "stat", "file", "du", "basename", "dirname",
        )
        private val readOnlyPackage = setOf(
            "list", "path", "has-feature", "resolve-activity", "query-activities", "query-services",
            "query-receivers", "get-app-links", "get-install-location", "get-max-users", "get-max-running-users",
        )

        /**
         * dumpsys services whose output is device state, not personal data.
         * Everything else — activity, window, notification, clipboard,
         * location, wifi, telephony, usagestats, appops, package, user… —
         * can name apps, networks, places or content, so it asks. A bare
         * `dumpsys` dumps every service and always asks.
         */
        private val readOnlyDumpsys = setOf(
            "battery", "meminfo", "cpuinfo", "gfxinfo", "diskstats", "thermalservice",
            "hardware_properties", "procstats", "power_manager", "batterystats-summary",
        )
        private val dumpsysChanges = setOf("set", "reset", "unplug", "force-idle", "unforce", "enable", "disable", "whitelist",
            "tempwhitelist", "kill", "clear", "put", "delete", "add", "remove", "step", "--reset")

        /**
         * settings keys that are plain device state. `settings list` dumps a
         * whole namespace (including identifiers like android_id) and always
         * asks; `settings get` asks unless the key is listed here.
         */
        private val readOnlySettings = setOf(
            "global:airplane_mode_on", "global:wifi_on", "global:bluetooth_on", "global:mobile_data",
            "global:zen_mode", "global:stay_on_while_plugged_in", "global:adb_enabled",
            "system:screen_brightness", "system:screen_off_timeout", "system:accelerometer_rotation",
            "system:user_rotation", "system:font_scale", "system:time_12_24",
            "secure:location_mode", "secure:accessibility_enabled", "secure:install_non_market_apps",
        )

        /** /proc files that are aggregate device state, never per-process or kernel internals. */
        private val readOnlyProc = setOf(
            "/proc/meminfo", "/proc/cpuinfo", "/proc/uptime", "/proc/loadavg", "/proc/version",
            "/proc/stat", "/proc/vmstat", "/proc/diskstats", "/proc/interrupts", "/proc/softirqs",
            "/proc/filesystems", "/proc/swaps", "/proc/pressure/cpu", "/proc/pressure/memory",
            "/proc/pressure/io", "/proc/sys/kernel/hostname", "/proc/sys/kernel/osrelease",
        )

        /**
         * File reads are free only for system state, never personal files or
         * other apps' data. /proc is an allowlist: /proc/<pid>/root, environ,
         * maps, cmdline and friends are a window into every process (with
         * privilege, into every app's private data), so they always ask.
         */
        private fun isSystemPath(path: String): Boolean = when {
            path in readOnlyProc -> true
            path.startsWith("/proc/") -> false
            path.startsWith("/sys/kernel/debug") || path.startsWith("/sys/kernel/security") ||
                path.startsWith("/sys/fs/pstore") -> false
            else -> listOf("/sys/", "/system/", "/vendor/", "/product/", "/odm/", "/apex/", "/dev/null")
                .any { path.startsWith(it) || "$path/" == it }
        }

        /**
         * Every path-like argument must be an allowlisted system path.
         * Relative paths ask: the privileged shell's working directory is
         * not something this classifier can promise is harmless.
         */
        private fun pathsAreSystem(args: List<String>) = args
            .filter { !it.startsWith("-") }
            .all { isSystemPath(it) }

        /** getprop keys that identify the device or subscriber rather than describe it. */
        private fun sensitiveProp(key: String): Boolean {
            val k = key.lowercase()
            return listOf("serial", "imei", "meid", "mac", "android_id", "subscriber", "iccid", "imsi")
                .any { it in k } || k.startsWith("persist.radio") || k.startsWith("gsm.") || k.startsWith("ril.")
        }

        private fun read(w: List<String>): Boolean {
            val program = w.firstOrNull() ?: return false
            val args = w.drop(1)
            return when {
                // Disk usage of any mount point says nothing about the files on it.
                program == "df" -> true
                program == "dumpsys" -> args.firstOrNull()?.substringBefore(':') in readOnlyDumpsys &&
                    args.none { it in dumpsysChanges } &&
                    args.drop(1).all { it.startsWith("-") || it.toLongOrNull() != null }
                isPackageManager(w) -> sub(w) in readOnlyPackage
                program == "settings" -> w.getOrNull(1) == "get" &&
                    "${w.getOrNull(2)}:${w.getOrNull(3)}" in readOnlySettings
                program == "service" -> w.getOrNull(1) in setOf("list", "check")
                program == "wm" -> w.getOrNull(1) in setOf("size", "density") && w.size == 2
                // Logs carry other apps' and the user's activity: always ask.
                program == "logcat" -> false
                program == "top" -> "-n" in w || w.any { it.startsWith("-bn") }
                program == "getprop" -> args.size == 1 && !sensitiveProp(args[0])
                // Bare `date` and `date +FORMAT` read the clock; any other
                // argument can set it.
                program == "date" -> args.all { it.startsWith("+") || it in setOf("-u", "--utc", "-R", "--rfc-2822", "-I", "--iso-8601") }
                program == "sed" -> sedIsRead(args)
                program == "find" -> args.none {
                    it in setOf("-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprintf", "-fls", "-ls")
                } && args.firstOrNull()?.let(::isSystemPath) == true &&
                    pathsAreSystem(args.filter { it.startsWith("/") })
                program == "grep" || program == "egrep" || program == "fgrep" -> grepIsRead(args)
                program in plainReaders -> plainReaderIsRead(program, args)
                else -> false
            }
        }

        /**
         * sed reads only with a plain substitution/print/delete script over
         * system files. The `e`, `r` and `w` commands execute and read/write
         * arbitrary files, and -i edits in place, so anything beyond a simple
         * s///, p or d script asks.
         */
        private fun sedIsRead(args: List<String>): Boolean {
            if (args.any { it.startsWith("-i") || it == "-f" || it.startsWith("--file") }) return false
            val script = args.firstOrNull { !it.startsWith("-") } ?: return false
            val files = args.dropWhile { it.startsWith("-") }.drop(1)
            val simple = Regex("""^(\d+|[$]|\/\S+\/)?\s*(p|d)$""").matches(script) ||
                Regex("""^s(.)(?:(?!\1).)*\1(?:(?!\1).)*\1[gip0-9]*$""").matches(script)
            return simple && pathsAreSystem(files)
        }

        /** grep's first non-option argument is the pattern; the rest must be system files (or stdin). */
        private fun grepIsRead(args: List<String>): Boolean {
            if (args.any { it == "-f" || it.startsWith("--file") || it == "-r" || it == "-R" || it == "--recursive" }) return false
            val positional = args.filter { !it.startsWith("-") }
            // Options that take a value (-A 2, -m 5, -e pattern) leave that
            // value looking positional; it is only mistaken for a file when a
            // real file follows, and then it fails the system-path check and
            // asks — the safe direction.
            return pathsAreSystem(positional.drop(1))
        }

        private fun plainReaderIsRead(program: String, args: List<String>): Boolean = when (program) {
            // No file arguments at all: these only describe the device or transform stdin.
            "id", "whoami", "uname", "uptime", "pwd", "true", "free", "nproc", "echo", "printf",
            "basename", "dirname", "which", "tr" -> true
            "ps", "pidof" -> true
            // Stdin transforms; a file argument must be a system file.
            "sort", "uniq", "cut", "wc" -> pathsAreSystem(args)
            // head/tail options carry counts (-n 40); drop option values that are plain numbers.
            "head", "tail" -> pathsAreSystem(args.filter { it.toLongOrNull() == null })
            // cat/ls/stat/file/du name their files: each must be a system path,
            // and at least one must be named (bare `ls` lists an unknown cwd).
            else -> args.any { !it.startsWith("-") } && pathsAreSystem(args)
        }
    }
}
