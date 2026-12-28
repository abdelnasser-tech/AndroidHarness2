package com.androidharness.app.tools

/**
 * v4.1-152 staged-database and structured-shell-error helpers.
 *
 * Pure runtime logic only: no frozen prompt, tool schema, ordering,
 * description, or routing bytes are touched. These helpers exist so a
 * staged DB swap, an Android 17 mount-namespace probe, and a shell
 * failure all report structured facts instead of a wrapper exit 0 or a
 * bare integrity_check "ok" on an empty database.
 */
internal object StagedDbGuard {

    /** Saved ownership/permission/label facts for exact restore. */
    data class FileMeta(
        val uid: Int?,
        val gid: Int?,
        val mode: String?,
        val selinuxContext: String?,
    )

    private fun shq(path: String): String = "'" + path.replace("'", "'\\''") + "'"

    /**
     * Read-only Android 17 mount/SELinux probe. Classic zygote remains
     * and zygote_next is a gated native isolated-service path, so never
     * assume /data/data/... matches the target app's mount view: compare
     * the target mountinfo, the init-namespace path, and the local path.
     * Captures pid/uid/gid, ls -laZ context, mode, and -wal/-shm
     * presence. Never toggles setenforce.
     */
    fun mountProbeScript(pid: Int, dbPath: String, userId: Int = 0): String {
        val rel = dbPath.removePrefix("/data/user/$userId/").removePrefix("/data/data/")
        val initPath = "/proc/1/root/data/user/$userId/$rel"
        return listOf(
            "echo probe_pid=$pid",
            "grep -E '^(Name|Uid|Gid):' /proc/$pid/status 2>/dev/null",
            "echo mount_ns=$(readlink /proc/$pid/ns/mnt 2>/dev/null)",
            "grep -E ' /data(/| )| /storage(/| )' /proc/$pid/mountinfo 2>/dev/null | head -20",
            "ls -laZ ${shq(initPath)} ${shq(initPath + "-wal")} ${shq(initPath + "-shm")} 2>&1",
            "ls -laZ ${shq(dbPath)} ${shq(dbPath + "-wal")} ${shq(dbPath + "-shm")} 2>&1",
            "stat -c 'mode=%a uid=%u gid=%g size=%s' ${shq(initPath)} 2>&1",
        ).joinToString("; ")
    }

    /**
     * Exact metadata restore commands. Saved chown/chmod/chcon win;
     * restorecon is only the fallback when no saved label exists.
     */
    fun metadataRestoreCommands(path: String, meta: FileMeta): List<String> {
        val cmds = mutableListOf<String>()
        if (meta.uid != null && meta.gid != null) {
            cmds += "chown ${meta.uid}:${meta.gid} ${shq(path)}"
        }
        if (!meta.mode.isNullOrBlank()) cmds += "chmod ${meta.mode} ${shq(path)}"
        if (!meta.selinuxContext.isNullOrBlank()) {
            cmds += "chcon ${shq(meta.selinuxContext)} ${shq(path)}"
        } else {
            cmds += "restorecon ${shq(path)}"
        }
        return cmds
    }

    /**
     * Same-filesystem rename-swap sequence: live DB renamed to
     * .bak-swap, staged DB moved into place, stale -wal/-shm removed
     * only after the caller verified an offline checkpoint, exact
     * metadata restored, .bak-swap retained until post-restart recount
     * and logcat pass (cleanup is a separate explicit step).
     */
    fun renameSwapCommands(
        livePath: String,
        stagedPath: String,
        meta: FileMeta,
        checkpointVerified: Boolean,
        ownerPackage: String? = null,
    ): List<String> {
        val cmds = mutableListOf<String>()
        if (!ownerPackage.isNullOrBlank()) {
            // Race gate: owner must be absent before sidecar removal or
            // placement; abort if it respawns. Never swap under a live
            // provider holding the old inode/WAL.
            cmds += "p=\$(pidof ${shq(ownerPackage)}); [ -n \"\$p\" ] && kill \$p; sleep 3; " +
                "pidof ${shq(ownerPackage)} && { echo ABORT_OWNER_RESPAWNED; exit 93; } || echo owner_absent"
        }
        cmds += "mv ${shq(livePath)} ${shq("$livePath.bak-swap")}"
        cmds += "mv ${shq(stagedPath)} ${shq(livePath)}"
        if (checkpointVerified) {
            cmds += "rm -f ${shq("$livePath-wal")} ${shq("$livePath-shm")}"
        }
        cmds += metadataRestoreCommands(livePath, meta)
        cmds += "ls -laZ ${shq(livePath)}"
        return cmds
    }

    /** Rollback: drop the swapped DB and sidecars, rename .bak-swap back. */
    fun renameSwapRollbackCommands(livePath: String, meta: FileMeta): List<String> =
        listOf(
            "rm -f ${shq(livePath)} ${shq("$livePath-wal")} ${shq("$livePath-shm")}",
            "mv ${shq("$livePath.bak-swap")} ${shq(livePath)}",
        ) + metadataRestoreCommands(livePath, meta)

    data class VerifierResult(
        val ok: Boolean,
        val sizeRatio: Double?,
        val failures: List<String>,
        val summary: String,
    )

    /**
     * 4-check staged SQLite verifier. integrity_check alone passes an
     * empty 0-table DB, so require all of: (a) staged size > 0 with an
     * explicit ratio vs source, (b) integrity_check == ok, (c) table
     * count and expected table names match the source, (d) target and
     * non-target before/after row counts logged, non-target unchanged.
     */
    fun verifyStagedDb(
        sourceSize: Long,
        stagedSize: Long,
        integrityCheck: String?,
        sourceTables: Set<String>,
        stagedTables: Set<String>,
        targetBefore: Long,
        targetAfter: Long,
        nonTargetBefore: Long,
        nonTargetAfter: Long,
    ): VerifierResult {
        val failures = mutableListOf<String>()
        val ratio = if (sourceSize > 0) stagedSize.toDouble() / sourceSize.toDouble() else null
        if (stagedSize <= 0L) failures += "staged size is $stagedSize (empty file)"
        if (ratio == null) failures += "source size $sourceSize gives no size ratio"
        if (!integrityCheck.equals("ok", ignoreCase = true)) {
            failures += "integrity_check is '${integrityCheck ?: "missing"}', not ok"
        }
        if (stagedTables.isEmpty()) {
            failures += "staged DB has 0 tables (empty DB passes integrity_check)"
        }
        val missing = sourceTables - stagedTables
        if (missing.isNotEmpty()) {
            failures += "staged DB missing source tables: ${missing.sorted().joinToString(",")}"
        }
        if (nonTargetAfter != nonTargetBefore) {
            failures += "non-target rows changed $nonTargetBefore -> $nonTargetAfter"
        }
        val summary = "staged_db_verify size=$stagedSize source_size=$sourceSize " +
            "ratio=${ratio?.let { "%.4f".format(it) } ?: "unknown"} " +
            "integrity=${integrityCheck ?: "missing"} " +
            "tables=${stagedTables.size}/${sourceTables.size} " +
            "target_rows=$targetBefore->$targetAfter " +
            "non_target_rows=$nonTargetBefore->$nonTargetAfter " +
            if (failures.isEmpty()) "ok" else "FAIL: " + failures.joinToString("; ")
        return VerifierResult(failures.isEmpty(), ratio, failures, summary)
    }

    /** Trigger names referencing _INSERT/_UPDATE/_DELETE, for any DB. */
    fun customTriggerNames(triggerNames: List<String>): List<String> =
        triggerNames.filter {
            val u = it.uppercase()
            "_INSERT" in u || "_UPDATE" in u || "_DELETE" in u
        }

    /** Exact package enabled-state restore (0 default,1 enabled,4 disabled-until-used). */
    fun packageEnabledRestoreCommands(pkg: String, state: Int, userId: Int = 0): List<String> =
        listOf(when (state) {
            0 -> "pm default-state --user $userId ${shq(pkg)}"
            1 -> "pm enable --user $userId ${shq(pkg)}"
            2 -> "pm disable --user $userId ${shq(pkg)}"
            3 -> "pm disable-user --user $userId ${shq(pkg)}"
            4 -> "pm disable-until-used --user $userId ${shq(pkg)}"
            else -> "echo unknown_enabled_state=$state for ${shq(pkg)}"
        }, "dumpsys package ${shq(pkg)} | grep -m1 'enabled='")

    /** Recount protocol cannot complete missing timers unless early return moot. */
    fun recountProtocolComplete(atRestart: Boolean, plus60: Boolean, plus10m: Boolean,
        earlyReturnMoot: Boolean): Boolean =
        atRestart && (earlyReturnMoot || (plus60 && plus10m))

    fun triggerNote(dbPath: String, triggerNames: List<String>): String {
        val hits = customTriggerNames(triggerNames)
        return "[note: SQLite trigger guard for $dbPath: triggers referencing " +
            "_INSERT/_UPDATE/_DELETE: " +
            (if (hits.isEmpty()) "none found" else hits.joinToString(", ")) +
            ". Python sqlite3 can register opt-in no-op create_function hooks on an " +
            "offline copy only; stock sqlite3 CLI cannot register custom functions. " +
            "Never add no-op handlers to the live database.]"
    }
}

/** Transient vs terminal shell failure classification (v4.1-152). */
internal object ShellErrorClassifier {

    enum class Kind { TRANSIENT, TERMINAL, UNKNOWN }

    data class Classified(val kind: Kind, val cause: String, val nextProbe: String) {
        fun note(): String =
            "[error class: ${kind.name.lowercase()}; cause: $cause; " +
                "safest next read-only probe: $nextProbe]"
        val retryability: ToolRetryability
            get() = when (kind) {
                Kind.TRANSIENT -> ToolRetryability.TRANSIENT
                Kind.TERMINAL -> ToolRetryability.AFTER_CHANGE
                Kind.UNKNOWN -> ToolRetryability.AFTER_CHANGE
            }
    }

    private val childRc = Regex("""(?m)\b([A-Za-z][A-Za-z0-9_]*_rc|child_rc|python_rc|stage_rc)=([1-9][0-9]*)\b""")

    /**
     * A wrapper exit 0 must never mask a non-zero child stage. Scripts
     * that echo `python_rc=1` / `stage_rc=2` and then exit 0 are
     * failures, named with the child label and code.
     */
    fun maskedChildFailure(wrapperExitCode: Int, stdout: String, stderr: String,
        command: String = ""): String? {
        if (wrapperExitCode != 0) return null
        val m = childRc.findAll(stdout + "\n" + stripHarnessAdvisoryLines(stderr)).firstOrNull { hit ->
            val label = hit.groupValues[1].lowercase()
            val expectedProbe = label in setOf(
                "pm_path_rc", "dot_pm_path_rc", "appop_rc", "pidof_rc", "probe_rc") &&
                (label in command.lowercase() || "expected_nonzero" in command.lowercase() ||
                    "gate_baseline_done" in stdout.lowercase() ||
                    "freeze_done" in stdout.lowercase())
            !expectedProbe
        } ?: return null
        return "[structured error: wrapper exit 0 masked child failure " +
            "${m.groupValues[1]}=${m.groupValues[2]}; treat as failure, " +
            "fix the child stage or chain stages with && so the failure propagates]"
    }

    private val binderTransactionSignatures = listOf(
        "failed transaction", "deadobjectexception",
        "transactiontoolargeexception", "binder transaction failed",
        "android.os.deadobject", "remoteexception",
    )

    /** am/appops as a command word (bare or /system/bin/am), not a substring. */
    private val amAppopsWord =
        Regex("""(?:^|[\s;&|(])(?:\S+/)?(am|appops)(?=\s|$)""")

    /**
     * Background am/appops binder route guard. A Failed transaction /
     * DeadObject / TransactionTooLarge from am or appops, above all
     * from a background job, is a route failure: the binder call did
     * not complete, so it proves nothing about the target package,
     * the op, or whether a mutation landed. Retrying the same
     * background route repeats it; the fallback is one bounded
     * foreground shell run, verifying state first when the original
     * command could mutate (am force-stop, appops set). Returns the
     * diagnostic note, or null when the signature does not match.
     */
    fun binderTransactionNote(
        command: String,
        output: String,
        background: Boolean,
    ): String? {
        val tool = amAppopsWord.find(command.lowercase())
            ?.groupValues?.get(1) ?: return null
        val lower = output.lowercase()
        val signature = binderTransactionSignatures.firstOrNull { it in lower }
            ?: return null
        val route = if (background) "background" else "shell"
        return "[route guard: $tool failed with a binder transaction " +
            "error ($signature) on the $route route; the call did not " +
            "complete, so this proves nothing about the target package " +
            "or op state and a mutating $tool command may or may not " +
            "have landed. Do not retry the same " +
            (if (background) "background route; " else "route unchanged; ") +
            "verify current state read-only, then run one bounded " +
            "foreground shell fallback (same access tier) if still needed]"
    }

    /**
     * FileNotFoundError typo suggestion for shell tracebacks, even
     * when a trailing command masked the exit code to 0. A missing
     * path component within edit distance 1-2 of an existing sibling
     * (ZNodes -> ZNotes) or of a shell variable defined in the same
     * command ($VAULT=/storage/emulated/0/ZNotes) names the likely
     * intended exact path. Suggestion only: never auto-substitute,
     * auto-read, or auto-retry a different path. Silent when no
     * close candidate exists or ambiguity exceeds the cap.
     * [listSiblings] is injectable for tests; default reads the FS.
     */
    fun fileNotFoundTypoNote(
        command: String,
        stdout: String,
        stderr: String,
        listSiblings: (String) -> List<String> = { parent ->
            runCatching {
                java.io.File(parent).listFiles()?.map { it.name } ?: emptyList()
            }.getOrDefault(emptyList())
        },
    ): String? {
        val text = stdout + "\n" + stripHarnessAdvisoryLines(stderr)
        val quoted = Regex(
            """(?:FileNotFoundError|No such file or directory)[:\s]*(?:\[Errno 2\]\s*No such file or directory:\s*)?['"]([^'"]+)['"]""",
        ).find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.contains('/') }
        // Bash forms, unquoted: "cd: ../oaf-diag-work: No such file
        // or directory" (optionally "bash: line 3: cd: ...") and
        // generic "<path>: No such file or directory".
        val cdMatch = Regex(
            """(?:^|\n)(?:\S*bash:\s*line\s+\d+:\s*)?cd:\s*([^\s:]+):\s*No such file or directory""",
        ).find(text)
        val generic = Regex(
            """(?:^|\n)(?:[^:\n]*:\s*)?([^\s:'"]+/[^\s:'"]*):\s*No such file or directory""",
        ).find(text)?.groupValues?.get(1)?.trim()
        val missing = quoted ?: cdMatch?.groupValues?.get(1)?.trim()
            ?.takeIf { it.contains('/') } ?: generic?.takeIf { it.contains('/') }
            ?: return null
        val failedCd = cdMatch != null && quoted == null
        val segments = missing.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        val absolute = missing.startsWith("/")
        val candidates = linkedSetOf<String>()
        var variableHint: String? = null

        // Same-command shell variables: VAULT=/storage/emulated/0/ZNotes
        val variables = Regex("""(?:^|[\s;&|])(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=("[^"]+"|'[^']+'|[^\s;&|]+)""")
            .findAll(command).map {
                it.groupValues[1] to it.groupValues[2].trim('"', '\'')
            }.filter { it.second.contains('/') }.toList()
        for ((name, value) in variables) {
            val varSegments = value.split('/').filter { it.isNotEmpty() }
            val varLeaf = varSegments.lastOrNull() ?: continue
            for ((index, segment) in segments.withIndex()) {
                if (segment == varLeaf) continue
                // Parent prefix must match the variable value: an
                // unrelated variable with a similar leaf is not a
                // candidate for this missing path.
                val missingParent = segments.take(index)
                    .filter { it != "." && it != ".." }
                val varParent = varSegments.dropLast(1)
                if (missingParent != varParent) continue
                val distance = MissingPath.editDistance(
                    segment.lowercase(), varLeaf.lowercase(), 2)
                if (distance in 1..2) {
                    val remainder = segments.drop(index + 1)
                    candidates += (listOf(value.trimEnd('/')) + remainder)
                        .joinToString("/")
                    variableHint = name
                }
            }
        }

        // Existing siblings of the first missing component.
        var prefix = if (absolute) "" else "."
        for ((index, segment) in segments.withIndex()) {
            if (segment == "." || segment == "..") {
                prefix = when {
                    prefix.isEmpty() -> if (absolute) "" else segment
                    prefix == "." -> segment
                    else -> "$prefix/$segment"
                }
                continue
            }
            val parent = if (prefix.isEmpty()) "/" else prefix
            val siblings = listSiblings(parent)
            if (segment in siblings) {
                prefix = if (prefix.isEmpty() || prefix == ".") {
                    if (absolute) "/$segment" else segment
                } else "$prefix/$segment"
                continue
            }
            val remainder = segments.drop(index + 1)
            for (sibling in siblings) {
                if (sibling == segment) continue
                val distance = MissingPath.editDistance(
                    segment.lowercase(), sibling.lowercase(), 2)
                if (distance in 1..2) {
                    val base = if (parent == "/") "/$sibling"
                        else if (parent == ".") sibling else "$parent/$sibling"
                    candidates += (listOf(base) + remainder).joinToString("/")
                }
            }
            break
        }

        if (candidates.isEmpty() || candidates.size > MAX_TYPO_CANDIDATES) return null
        val listed = candidates.joinToString(", ")
        val lead = if (candidates.size == 1)
            "Likely intended exact path: $listed."
        else
            "Ambiguous close paths (${candidates.size}), choose one exact path: $listed."
        val reuse = variableHint?.let {
            " Reuse the variable already defined in this command " +
                "(\$$it, via os.environ[\"$it\"] in Python) instead of retyping the path."
        } ?: ""
        val wrongDir = if (failedCd)
            " The leading cd failed, so later relative stages ran in the " +
                "wrong directory and their output may be about the wrong repo; " +
                "rerun with absolute paths."
        else ""
        return "[path typo steer] $missing does not exist. $lead$reuse$wrongDir " +
            "Suggestion only: nothing was auto-substituted, auto-read, or auto-retried. " +
            "Chain with set -e or && so a trailing command cannot mask the failure exit code."
    }

    private const val MAX_TYPO_CANDIDATES = 10

    fun classify(command: String, exitCode: Int, stdout: String, stderr: String): Classified? {
        val text = (stdout + "\n" + stripHarnessAdvisoryLines(stderr))
        val lower = text.lowercase()
        val cmdLower = command.lowercase()
        return when {
            // Before the generic DeadObject/provider branch: an
            // am/appops binder failure is a route failure with a
            // foreground fallback, not a respawning provider.
            binderTransactionNote(command, text, background = false) != null ->
                Classified(Kind.TRANSIENT,
                    "binder transaction failure on the am/appops route " +
                        "(call did not complete; target state unproven)",
                    "verify state read-only, then one bounded foreground " +
                        "shell run of the same am/appops command; do not " +
                        "retry the background route")
            "attributeerror" in lower && "nonetype" in lower ->
                Classified(Kind.TERMINAL,
                    "Python None value used unguarded (AttributeError on NoneType; " +
                        "often a nullable field, not always JSON)",
                    "filter None / guard with (value or \"\") or isinstance(value, str) " +
                        "before .endswith/.strip/etc, then rerun the read-only parse")
            "database is locked" in lower || "database table is locked" in lower ||
                "sqlite_busy" in lower ->
                Classified(Kind.TRANSIENT, "SQLite busy lock",
                    "wait, then read-only PRAGMA integrity_check / row count on a copy")
            "deadobjectexception" in lower || "provider_not_started" in lower ||
                "error while accessing provider" in lower ->
                Classified(Kind.TRANSIENT, "provider process respawning or not yet started",
                    "pidof the provider and one content query recount after a short wait")
            "run-as" in cmdLower && ("not debuggable" in lower || "package not debuggable" in lower) ->
                Classified(Kind.TERMINAL, "run-as on a non-debuggable package",
                    "read-only mount/SELinux probe (mountinfo, ls -laZ) and staged-copy route")
            "content delete" in cmdLower && "content://media" in cmdLower ->
                Classified(Kind.TERMINAL, "content delete on MediaStore deletes the real file",
                    "read-only MediaStore row count; purge index rows only via staged DB")
            "avc:" in lower && "denied" in lower ->
                Classified(Kind.TERMINAL, "SELinux denial (avc denied)",
                    "ls -laZ plus id -Z read-only; restore exact saved context, never setenforce 0")
            "permission denied" in lower || "operation not permitted" in lower ||
                "eacces" in lower ->
                Classified(Kind.TERMINAL, "permission denied (EACCES/SELinux or namespace view)",
                    "read-only probe: /proc/<pid>/mountinfo, /proc/1/root path vs local path, ls -laZ")
            "no such file or directory" in lower &&
                ("/proc/1/root" in cmdLower || "/data/user/" in cmdLower || "/data/data/" in cmdLower) ->
                Classified(Kind.TERMINAL, "path missing in this mount namespace view",
                    "read-only mountinfo comparison for target pid vs init namespace")
            "no uid for" in lower ->
                Classified(Kind.TERMINAL, "package absent for this user (expected probe result)",
                    "verify exact package name read-only with pm list packages; do not retry absent name")
            expectedProbeExit1(command, exitCode, stdout, stderr) -> null
            exitCode != 0 ->
                Classified(Kind.UNKNOWN, "exit code $exitCode with no classified signature",
                    "one bounded read-only check of the exact failing stage before retrying")
            else -> null
        }
    }
}
