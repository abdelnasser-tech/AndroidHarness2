package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.tools.shellStageReadOnlyOrHarmless
import com.androidharness.app.tools.shellStages
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// NOT_RUN: a shell/mutation tool failed and no verification check
// ran after it. Explicit flag instead of a silent "checks not run".
internal enum class CheckStatus { PASSED, FAILED, UNKNOWN, STALE, NOT_RUN }
internal data class VerificationCheck(val command: String, val status: CheckStatus, val evidenceId: String? = null)

/** Short stable citation for one tool result; content-derived, never prefix material. */
internal object ToolEvidence {
    fun id(callId: String?, toolName: String?, argumentsJson: String, output: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(listOf(callId.orEmpty(), toolName.orEmpty(), argumentsJson, output).joinToString("\u0000").toByteArray(Charsets.UTF_8))
        return "ev-" + digest.take(5).joinToString("") { "%02x".format(it) }
    }
}

private data class PendingFailure(
    val key: String,
    val toolName: String,
    val snippet: String,
    val exitCode: Int?,
    val createdAt: Long,
    val nonMutating: Boolean,
    val stickyHealth: Boolean = false,
    val relevanceText: String = key,
    var greenAfter: Int = 0,
    val chainLabel: String? = null,
)

internal object VerificationEvidence {
    private val checkCommand = Regex("^(?:(?:\\./)?gradlew?|mvnw?|npm|pnpm|yarn|bun|pytest|python3?|cargo|go|make|npx)\\s+", RegexOption.IGNORE_CASE)
    private val checkTask = Regex("(?:^|[\\s:])(?:test\\w*|check\\w*|lint\\w*|build|assemble\\w*|verify|typecheck|tsc|pytest|connected\\w*AndroidTest|unittest)(?:$|[\\s:])", RegexOption.IGNORE_CASE)
    private val edits = setOf("write_file", "edit_file", "multi_edit", "apply_patch", "move_file", "delete_file", "file_restore", "shell_background", "task", "git_checkout", "git_pull", "git_branch_manage", "github_file", "skill_manage", "pkg_install", "android_sdk_install", "create_dir")
    private val exit = Regex("(?m)^exit code: (-?\\d+)(?:; timeout: (?:true|false))?\\s*$")

    private val checkTools = setOf("read_file", "file_info", "list_dir", "search_files",
        "grep", "read_image", "env_status", "doctor", "file_history", "search_chats")
    private val tokenStop = setOf("shell", "device", "owner", "exit", "code", "stdout",
        "stderr", "true", "false", "echo", "printf", "command", "path", "file", "the", "and",
        // Common non-distinctive directory/tool/extension tokens: sharing
        // /tmp or python3 must never make two commands "relevant".
        "tmp", "sdcard", "data", "bin", "lib", "python3", "python", "cat", "grep",
        "log", "json", "png", "app", "storage", "emulated", "usr", "etc", "var",
        "dumpsys", "service", "check", "pgrep", "pidof", "svc",
        "subprocess.run", "fix_failed", "verify_failed", "done", "getprop")
    private fun tokens(text: String): Set<String> =
        Regex("[a-z0-9_./-]+").findAll(text.lowercase()).map { it.value.trim('.', '/', '-') }
            .filter { it.length >= 3 && it !in tokenStop }.toSet()
    /** Relevant: share a distinctive token (path, package, task, script). */
    private fun relevant(a: String, b: String): Boolean {
        val ta = tokens(a); val tb = tokens(b)
        return ta.any { t -> tb.any { u -> t == u || t.endsWith("/$u") || u.endsWith("/$t") } }
    }

    fun collect(messages: List<ChatMessage>): List<VerificationCheck> {
        val callQueues = messages.filter { it.role == Role.ASSISTANT && it.toolCallId == null }
            .flatMap { it.toolCalls }.groupBy { it.id }
            .mapValues { ArrayDeque(it.value) }
        val checks = linkedMapOf<String, VerificationCheck>()
        fun invalidate() { checks.replaceAll { _, check -> if (check.status == CheckStatus.PASSED) check.copy(status = CheckStatus.STALE) else check } }
        val pendingFailures = linkedMapOf<String, PendingFailure>()
        fun snippet(text: String): String =
            text.replace(Regex("\\s+"), " ").trim().take(60)
        fun addPending(key: String, toolName: String, label: String,
                       exitCode: Int?, createdAt: Long, nonMutating: Boolean,
                       stickyHealth: Boolean = false,
                       relevanceText: String = key,
                       chainLabel: String? = null) {
            pendingFailures[key] = PendingFailure(
                key, toolName, snippet(label), exitCode, createdAt, nonMutating,
                stickyHealth, relevanceText, chainLabel = chainLabel)
        }
        fun sameTarget(pending: PendingFailure, identity: String): Boolean =
            normalizedKey(pending.key.substringAfter(':', pending.key)) ==
                normalizedKey(identity) || relevant(pending.relevanceText, identity)
        fun addShellPending(toolName: String, command: String,
                            message: ChatMessage, stages: List<String>) {
            val sticky = isStickyHealth(command, message.text)
            val markerLines = message.text.lineSequence()
                .filter { Regex("""\b(?:FIX_FAILED|VERIFY_FAILED)\b""").containsMatchIn(it) }
                .take(3).joinToString("\n").take(300)
            val chain = Regex(
                """\[chain failure\] Stage (\d+) of (\d+) failed \((.{0,60}?)\), masked by final exit 0""")
                .find(message.text)
            val chainLabel = chain?.let {
                "Recheck needed: failed stage ${it.groupValues[1]}/${it.groupValues[2]} (${it.groupValues[3]})"
            }
            addPending(toolName + ":" + normalizedKey(command), toolName, command,
                exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull(),
                message.createdAt,
                nonMutating = !sticky &&
                    isNonMutatingDiagnostic(command, stages, message.text),
                stickyHealth = sticky,
                relevanceText = command + "\n" + markerLines,
                chainLabel = chainLabel)
        }
        // Recovered diagnostic: a non-mutating probe failure clears
        // after a later clean shell/write, or after 10+ green calls
        // with no token overlap. Mutating failures never auto-clear
        // this way; they need a relevant check or exact rerun.
        fun noteGreenSuccess(currentIdentity: String, shellOrWrite: Boolean,
                             isShell: Boolean, stickyProbe: Boolean) {
            val iterator = pendingFailures.entries.iterator()
            while (iterator.hasNext()) {
                val pending = iterator.next().value
                pending.greenAfter++
                val exact = normalizedKey(pending.key.substringAfter(':', pending.key)) ==
                    normalizedKey(currentIdentity)
                val relevantSuccess = exact || relevant(pending.relevanceText, currentIdentity)
                val recovered = (pending.nonMutating && shellOrWrite && relevantSuccess) ||
                    (pending.stickyHealth && isShell &&
                        (exact || (stickyProbe && relevantSuccess)))
                val fallback = pending.nonMutating && !pending.stickyHealth &&
                    pending.greenAfter >= 10
                if (recovered || fallback) iterator.remove()
            }
        }
        fun clearPendingForSuccess(identity: String) {
            pendingFailures.entries.removeAll { (_, pending) ->
                !pending.stickyHealth || sameTarget(pending, identity)
            }
        }
        for (message in messages) {
            if (message.role != Role.TOOL) continue
            val call = message.toolCallId?.let { callQueues[it]?.removeFirstOrNull() } ?: continue
            if (!message.isError) {
                val successIdentity = if (call.name == "shell" ||
                    call.name == "device_owner_shell") {
                    runCatching {
                        Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]
                            ?.jsonPrimitive?.contentOrNull
                    }.getOrNull() ?: call.argumentsJson
                } else call.argumentsJson
                val isShell = call.name == "shell" ||
                    call.name == "device_owner_shell"
                noteGreenSuccess(successIdentity, call.name in edits || isShell,
                    isShell, isShell && (isLiveCheck(successIdentity) ||
                        isStickyHealthProbe(successIdentity)))
            }
            if (call.name in edits) {
                invalidate()
                if (message.isError) addPending(
                    call.name + ":" + call.argumentsJson, call.name,
                    call.argumentsJson, null, message.createdAt, false)
                else pendingFailures.keys.removeAll {
                    it == call.name || it.startsWith(call.name + ":") }
            }
            if (call.name != "shell" && call.name != "device_owner_shell") {
                // Recovered failure: a later relevant successful check
                // through any tool clears the owed banner. Only
                // unresolved final failures banner. Relevance is a
                // shared distinctive token with the failed command or
                // check; an unrelated successful read clears nothing.
                if (!message.isError && call.name in checkTools &&
                    (pendingFailures.isNotEmpty() ||
                        checks.values.any { it.status == CheckStatus.FAILED })) {
                    // Arguments only, never result body free text: a
                    // read_file body merely mentioning app.apk must not
                    // clear a failed pm install.
                    val probe = call.argumentsJson
                    val clearedPending = pendingFailures.entries.filter { sameTarget(it.value, probe) }.map { it.key }
                    val clearedChecks = checks.entries.filter {
                        it.value.status == CheckStatus.FAILED && relevant(it.key, probe)
                    }.map { it.key }
                    if (clearedPending.isNotEmpty() || clearedChecks.isNotEmpty()) {
                        clearedPending.forEach { pendingFailures.remove(it) }
                        clearedChecks.forEach { checks.remove(it) }
                        val label = call.name + " check"
                        checks[label] = VerificationCheck(label, CheckStatus.PASSED,
                            ToolEvidence.id(call.id, call.name, call.argumentsJson, message.text))
                    }
                }
                continue
            }
            val command = runCatching {
                Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.trim() ?: continue
            // A verification stage inside an && or ; chain counts:
            // the shell error flag and exit line are the evidence,
            // and a masked early chain failure reports as an error.
            // Fake checks (echo npm test) still never count.
            val shellStageList = shellStages(command)
            val stages = shellStageList.map { it.text }
            val lastCheck = stages.indices.lastOrNull { isCheckStage(stages[it]) }
            val hasOrOrBg = shellStageList.any {
                it.joinedBy == "||" || it.joinedBy == "&" } ||
                Regex("""(?<!&)&\s*$""").containsMatchIn(command.trimEnd())
            val afterCheck = if (lastCheck == null) emptyList()
                else shellStageList.drop(lastCheck + 1)
            val unconditionalAfter = afterCheck.any {
                it.joinedBy in setOf(";", "\n", "&") }
            val afterMutation = afterCheck.any {
                !shellStageReadOnlyOrHarmless(it.text) }
            val masked = hasOrOrBg ||
                (lastCheck != null && unconditionalAfter)
            if (masked && lastCheck != null) {
                invalidate()
                addShellPending(call.name, command, message, stages)
                continue
            }
            val isCheck = lastCheck != null
            if (!isCheck) {
                // Live-state inspection is verification evidence too:
                // one tool of five failed, then a read-only dumpsys/
                // getprop/settings chain (or an explicit check/verify
                // script) confirmed live state with exit 0, yet the
                // recheck stayed falsely owed. Only an unmasked,
                // explicit exit 0 clears it and earns PASSED; a failed
                // or exit-line-less inspection adds no row and clears
                // nothing, and never stales an earlier pass.
                val liveCommand = command.replace(
                    Regex("""\s*&&\s*(?:echo|printf|true|:)(?:\s+[^;&|\n]*)?$"""), "")
                if (isLiveCheck(liveCommand)) {
                    val code = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull()
                    val marker = hasStickyMarker(message.text)
                    if (!message.isError && !masked && code == 0 && !marker) {
                        clearPendingForSuccess(command)
                        val key = normalizedKey(command)
                        checks.entries.removeAll { normalizedKey(it.key) == key && it.value.status != CheckStatus.PASSED }
                        checks.remove(command); checks[command] = VerificationCheck(command, CheckStatus.PASSED, ToolEvidence.id(call.id, call.name, call.argumentsJson, message.text))
                    } else if (isStickyHealth(command, message.text) &&
                        (message.isError || marker || (code != null && code != 0))) {
                        addShellPending(call.name, command, message, stages)
                    }
                    continue
                }
                // Cleanup/verification evidence in output counts even
                // when the command shape is not a known test runner:
                // device case failed shell, then cleanup verified
                // 33/33 exit 0, yet recheck was falsely owed.
                val code0 = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull() == 0
                // A full verified fraction from any executed script
                // counts (audit.py printing 11/11 passed), not only
                // verify-named commands; echo/cat/ls spoofs stay out.
                val commandIsVerify = (Regex("\\b(?:verify|cleanup|check|test)\\b", RegexOption.IGNORE_CASE)
                    .containsMatchIn(command) ||
                    Regex("^(?:cd\\s+\\S+\\s*&&\\s*)?(?:python3?|bash|sh|node|\\./|/)\\S*").containsMatchIn(command.trim())) &&
                    !Regex("^(?:echo|printf|cat|ls|head|tail|grep|rg)\\b").containsMatchIn(command.trim())
                val fractionLine = message.text.lineSequence().lastOrNull { line ->
                    Regex("\\d+\\s*/\\s*\\d+").containsMatchIn(line) &&
                        Regex("\\b(?:verified|passed|clean|ok)\\b", RegexOption.IGNORE_CASE).containsMatchIn(line)
                }
                val fractions = fractionLine?.let { Regex("(\\d+)\\s*/\\s*(\\d+)").findAll(it).toList() }.orEmpty()
                val lastFraction = fractions.lastOrNull()
                val fractionSpoof = stages.any { stage ->
                    Regex("""^(?:echo|printf)\b""").containsMatchIn(stage.trim()) } ||
                    Regex("""\b(?:python3?|bash|sh|node)\s+-[a-z]*[cem]\b""")
                        .containsMatchIn(command)
                // Fraction producer is the last script stage; an
                // unconditional stage after it masks its exit, and a
                // mutating stage after it stales the verified state.
                val fractionProducer = stages.indices.lastOrNull { i ->
                    Regex("""^(?:python3?|bash|sh|node|\./|/)\S*""")
                        .containsMatchIn(stages[i].trim()) }
                val afterFraction = if (fractionProducer == null) emptyList()
                    else shellStageList.drop(fractionProducer + 1)
                val fractionMaskedAfter = afterFraction.any {
                    it.joinedBy in setOf(";", "\n", "&", "||") }
                val mutationAfterFraction = afterFraction.any {
                    !shellStageReadOnlyOrHarmless(it.text) }
                val verifiedFraction = code0 && !masked && !fractionSpoof && !hasStickyMarker(message.text) &&
                    !fractionMaskedAfter && !mutationAfterFraction &&
                    commandIsVerify && lastFraction != null &&
                    lastFraction.groupValues[1].toIntOrNull()?.let { it > 0 } == true &&
                    lastFraction.groupValues[1].toIntOrNull() == lastFraction.groupValues[2].toIntOrNull()
                if (!message.isError && verifiedFraction) {
                    clearPendingForSuccess(command)
                    val key = normalizedKey(command)
                    checks.entries.removeAll { normalizedKey(it.key) == key && it.value.status != CheckStatus.PASSED }
                    checks.remove(command); checks[command] = VerificationCheck(command, CheckStatus.PASSED, ToolEvidence.id(call.id, call.name, call.argumentsJson, message.text))
                    continue
                }
                // Read-only inspection after a pass does not stale it
                // and its failure does not owe a verification recheck.
                // Intra-call verification counts (Dec 30, 2026
                // 23:29 strict-rule edit): the same failed shell
                // call appended the rule, wrote and re-parsed JSON
                // valid, and its grep verify stage counted 1 in
                // stdout; only a later expected-probe stage exited
                // 1. That is verification evidence inside the call,
                // not an owed recheck. Spoof guard: a real grep
                // stage in the command plus a verify count line and
                // a write/valid marker in stdout; echo alone never
                // counts.
                val grepVerifyStage = stages.any { stage ->
                    Regex("""^(?:grep|rg)\b""").containsMatchIn(stage.trim()) }
                val verifyCount = Regex("""(?im)^verify:\s*\n\s*([1-9]\d*)\s*$""")
                    .containsMatchIn(message.text)
                val writeMarker = Regex(
                    """(?im)\b(?:json valid|written|appended)\b""")
                    .containsMatchIn(message.text)
                if (grepVerifyStage && verifyCount && writeMarker &&
                    !hasStickyMarker(message.text)) {
                    clearPendingForSuccess(command)
                    val key = normalizedKey(command)
                    checks.entries.removeAll {
                        normalizedKey(it.key) == key &&
                            it.value.status != CheckStatus.PASSED }
                    checks.remove(command)
                    checks[command] = VerificationCheck(command,
                        CheckStatus.PASSED,
                        ToolEvidence.id(call.id, call.name,
                            call.argumentsJson, message.text))
                    continue
                }
                val readOnlyChain = !hasOrOrBg && stages.isNotEmpty() &&
                    stages.all { shellStageReadOnlyOrHarmless(it) }
                val shellCode = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull()
                val stickyFailure = isStickyHealth(command, message.text) &&
                    (message.isError || hasStickyMarker(message.text) ||
                        (shellCode != null && shellCode != 0 &&
                            isStickyHealthProbe(command)))
                if (!readOnlyChain || stickyFailure) {
                    if (!readOnlyChain) invalidate()
                    if (message.isError || stickyFailure) {
                        addShellPending(call.name, command, message, stages)
                    } else {
                        pendingFailures.remove(call.name + ":" + normalizedKey(command))
                    }
                } else {
                    pendingFailures.remove(call.name + ":" + normalizedKey(command))
                }
                continue
            }
            val code = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull()
            val checkPiped = lastCheck != null &&
                splitPipes(stages[lastCheck]).size > 1
            val pipefailUnproven = checkPiped &&
                (Regex("""\bset\s+\+o\s+pipefail\b""").containsMatchIn(command) ||
                    message.text.contains("fell back to toybox sh"))
            val attributableFailure = lastCheck != null &&
                lastCheck == stages.lastIndex &&
                stages.dropLast(1).all { shellStageReadOnlyOrHarmless(it) }
            val status = when {
                !message.isError && code == 0 && afterMutation ->
                    CheckStatus.STALE
                !message.isError && code == 0 && pipefailUnproven ->
                    CheckStatus.UNKNOWN
                !message.isError && code == 0 -> CheckStatus.PASSED
                // Informational nonzero (sigpipe/grep/diff/test) with
                // ok=true proves neither pass nor fail.
                !message.isError && code != null -> CheckStatus.UNKNOWN
                message.isError && code == 0 -> CheckStatus.FAILED
                message.isError && attributableFailure -> CheckStatus.FAILED
                message.isError -> CheckStatus.UNKNOWN
                else -> CheckStatus.UNKNOWN
            }
            when (status) {
                CheckStatus.PASSED -> clearPendingForSuccess(command)
                CheckStatus.FAILED -> pendingFailures.entries.removeAll { (key, pending) ->
                    !pending.stickyHealth &&
                        (key == call.name || key.startsWith(call.name + ":")) }
                // UNKNOWN/STALE prove nothing: prior owed stays owed.
                CheckStatus.UNKNOWN, CheckStatus.STALE -> {}
                else -> {}
            }
            // Recovery is scoped: only the same normalized check passing
            // supersedes its FAILED/STALE/UNKNOWN rows. Lint passing does
            // not erase a failed test run.
            if (status == CheckStatus.STALE) invalidate()
            val key = normalizedKey(command)
            if (status == CheckStatus.PASSED) {
                checks.entries.removeAll {
                    it.value.status != CheckStatus.PASSED &&
                        (normalizedKey(it.key) == key || relevant(it.key, command))
                }
            }
            val keepPassed = status == CheckStatus.UNKNOWN &&
                checks.values.any {
                    normalizedKey(it.command) == key &&
                        it.status == CheckStatus.PASSED }
            if (!keepPassed) {
                checks.remove(command)
                checks[command] = VerificationCheck(command, status, ToolEvidence.id(call.id, call.name, call.argumentsJson, message.text))
            }
        }
        val result = checks.values.toMutableList()
        pendingFailures.values.firstOrNull()?.let { oldest ->
            val time = if (oldest.createdAt > 0) {
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(oldest.createdAt))
            } else "time unknown"
            val exitText = oldest.exitCode?.let { "exit $it" } ?: "exit n/a"
            val more = if (pendingFailures.size > 1)
                " +${pendingFailures.size - 1} more pending" else ""
            result += VerificationCheck(
                (oldest.chainLabel?.plus(". ") ?: "") +
                    "No verification check ran after failed ${oldest.toolName} " +
                    "`${oldest.snippet}` ($exitText, $time)$more",
                CheckStatus.NOT_RUN)
        }
        return result
    }
    // Allowlisted read-only live-state inspection: every stage of an
    // &&/;/newline chain must be one of these (or an explicit check/
    // verify script below), and pipe segments after the head may only
    // filter stdin. echo/printf and generic ls/cat never count, and
    // redirection, command substitution, backticks, || and background
    // & disqualify the whole command, so a masked or spoofed success
    // cannot clear an owed recheck. Pipefail is on in the shell tool,
    // so a pipeline exit 0 means every stage succeeded.

    /**
     * One &&/;/newline stage is a verification check when its head
     * segment is a known check command, optionally piped through
     * read-only filters only (gradlew test 2>&1 | tail -20 is the
     * exact shape agents run; pipefail makes the exit line real
     * evidence), or wrapped in bash/sh -lc. Echo/printf anywhere,
     * command substitution, backticks, dry-run/collect-only/help/
     * watch, and non-filter pipe segments (cat, tee, xargs) never
     * count.
     */
    private fun isCheckStage(stage: String): Boolean {
        if (stage.contains("$(") || stage.contains('`')) return false
        if (Regex("(?:^|\\s)(?:echo|printf)(?:\\s|$)").containsMatchIn(stage)) return false
        val segments = splitPipes(stage)
        if (segments.any { it.isEmpty() }) return false
        var head = segments.first()
        Regex("^(?:bash|sh)\\s+-[a-z]*c\\s+(['\"])(.*)\\1$").find(head)?.let { head = it.groupValues[2].trim() }
        val clean = head.replace(Regex("""['"]([A-Za-z0-9:_-]+)['"]"""), "$1")
            .replace(Regex("^(?:[A-Za-z_][A-Za-z0-9_]*=\\S+\\s+)+"), "")
            .replace(Regex("^timeout\\s+\\d+\\s+"), "")
        val pythonOk = !Regex("^python3?\\s").containsMatchIn(clean) ||
            Regex("^python3?\\s+-m\\s+(?:pytest|unittest)\\b").containsMatchIn(clean) ||
            Regex("^python3?\\s+\\S*(?:run_tests|check|verify)\\S*\\.py\\b").containsMatchIn(clean)
        if (!pythonOk || !checkCommand.containsMatchIn(clean) || !checkTask.containsMatchIn(clean)) return false
        if (Regex("--dry-run|--collect-only|--help|--watch|-x\\s+test\\b").containsMatchIn(clean)) return false
        return segments.drop(1).all { segment ->
            val program = segment.substringBefore(' ').substringAfterLast('/')
            program in liveFilters &&
                !segment.contains(Regex("--output|--compress-program|--pre")) &&
                !(program == "sort" && Regex("(?:^|\\s)-o").containsMatchIn(segment))
        }
    }


    /** Pipe segments split quote-aware, so grep -E 'a|b' stays one filter. */
    private fun splitPipes(stage: String): List<String> {
        val segments = mutableListOf<String>()
        val segment = StringBuilder()
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < stage.length) {
            val c = stage[i]
            when {
                inSingle -> { segment.append(c); if (c == '\'') inSingle = false; i++ }
                inDouble -> {
                    segment.append(c)
                    if (c == '\\' && i + 1 < stage.length) { segment.append(stage[i + 1]); i += 2 }
                    else { if (c == '"') inDouble = false; i++ }
                }
                c == '\'' -> { inSingle = true; segment.append(c); i++ }
                c == '"' -> { inDouble = true; segment.append(c); i++ }
                c == '\\' && i + 1 < stage.length -> { segment.append(c); segment.append(stage[i + 1]); i += 2 }
                c == '|' -> { segments += segment.toString().trim(); segment.clear(); i++ }
                else -> { segment.append(c); i++ }
            }
        }
        segments += segment.toString().trim()
        return segments
    }

    private val liveFilters = setOf("grep", "rg", "head", "tail", "wc", "sort", "uniq", "cut", "tr")
    private val dumpsysChanges = setOf("set", "reset", "--reset", "unplug", "force-idle", "unforce",
        "enable", "disable", "whitelist", "tempwhitelist", "kill", "clear", "put", "delete", "add", "remove", "step")
    private val systemBinPrefixes = listOf("/system/bin/", "/system/xbin/", "/vendor/bin/", "/apex/", "/bin/", "/usr/bin/")

    private fun isLiveCheck(command: String): Boolean {
        if (command.contains("$(") || command.contains('`') ||
            command.contains('<') || command.contains('>')) return false
        val stages = splitLiveStages(command) ?: return false
        var sawCheck = false
        for (segments in stages) {
            val head = liveWords(segments.first())
            if (head.any { it in setOf("--help", "-h", "--version", "--dry-run", "--collect-only") }) return false
            when {
                // A leading cd only scopes the script/inspection after it.
                head.firstOrNull()?.substringAfterLast('/') == "cd" && head.size == 2 && segments.size == 1 -> {}
                isLiveInspection(head) || isLiveScript(head) -> sawCheck = true
                else -> return false
            }
            for (segment in segments.drop(1)) {
                if (!isLiveFilter(liveWords(segment))) return false
            }
        }
        return sawCheck
    }

    /** Stages of pipeline segments, split quote-aware; null on || or a lone &. */
    private fun splitLiveStages(command: String): List<List<String>>? {
        val stages = mutableListOf<List<String>>()
        var stage = mutableListOf<String>()
        val segment = StringBuilder()
        fun endSegment() { stage += segment.toString(); segment.clear() }
        fun endStage() { endSegment(); stages += stage; stage = mutableListOf() }
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                inSingle -> { segment.append(c); if (c == '\'') inSingle = false; i++ }
                inDouble -> {
                    segment.append(c)
                    if (c == '\\' && i + 1 < command.length) { segment.append(command[i + 1]); i += 2 }
                    else { if (c == '"') inDouble = false; i++ }
                }
                c == '\'' -> { inSingle = true; segment.append(c); i++ }
                c == '"' -> { inDouble = true; segment.append(c); i++ }
                c == '\\' && i + 1 < command.length -> { segment.append(c); segment.append(command[i + 1]); i += 2 }
                c == '|' -> if (command.getOrNull(i + 1) == '|') return null else { endSegment(); i++ }
                c == '&' -> if (command.getOrNull(i + 1) == '&') { endStage(); i += 2 } else return null
                c == ';' || c == '\n' -> { endStage(); i++ }
                else -> { segment.append(c); i++ }
            }
        }
        if (inSingle || inDouble) return null
        endStage()
        // A trailing separator leaves one blank stage; a blank pipe
        // segment inside a real stage is malformed and disqualifies.
        val cleaned = stages.filterNot { it.size == 1 && it[0].isBlank() }
        if (cleaned.isEmpty() || cleaned.any { segments -> segments.any { it.isBlank() } }) return null
        return cleaned
    }

    /** Words with quotes stripped, leading env assignments and a timeout prefix dropped. */
    private fun liveWords(segment: String): List<String> {
        var words = Regex("""'[^']*'|"[^"]*"|\S+""").findAll(segment)
            .map { it.value.trim('\'', '"') }.toList()
        words = words.dropWhile { Regex("[A-Za-z_][A-Za-z0-9_]*=.*").matches(it) }
        val first = words.firstOrNull().orEmpty()
        if (first.substringAfterLast('/') == "timeout" && systemOrBare(first) &&
            words.getOrNull(1)?.matches(Regex("\\d+[smhd]?")) == true) {
            words = words.drop(2).dropWhile { Regex("[A-Za-z_][A-Za-z0-9_]*=.*").matches(it) }
        }
        return words
    }

    // An inspection/filter program invoked by a non-system path is a
    // same-named script from storage, not the system tool.
    private fun systemOrBare(program: String): Boolean =
        '/' !in program || systemBinPrefixes.any { program.startsWith(it) }

    private fun isLiveInspection(words: List<String>): Boolean {
        val programPath = words.firstOrNull() ?: return false
        if (!systemOrBare(programPath)) return false
        val args = words.drop(1)
        return when (programPath.substringAfterLast('/')) {
            "dumpsys" -> args.none { it.lowercase() in dumpsysChanges }
            "getprop", "pidof", "ps", "status" -> true
            "service" -> args.firstOrNull() in setOf("check", "list")
            "settings" -> {
                val verb = if (args.firstOrNull() == "--user") args.getOrNull(2) else args.firstOrNull()
                verb in setOf("get", "list")
            }
            "pm" -> args.firstOrNull() in setOf("list", "path", "dump")
            "appops" -> args.firstOrNull() == "get"
            // cmd <service> <verb>, or the bare cmd <verb> form.
            "cmd" -> args.getOrNull(0) in setOf("get", "list", "dump", "query", "status") ||
                args.getOrNull(1) in setOf("get", "list", "dump", "query", "status")
            else -> false
        }
    }

    // Explicit check/verify script: live_check, check_*, *_check.py or
    // verify*, run directly or through python/bash/sh. Inline code
    // (-c) and module (-m) forms never count.
    private fun isLiveScript(words: List<String>): Boolean {
        val programPath = words.firstOrNull() ?: return false
        val program = programPath.substringAfterLast('/')
        if (program !in setOf("python", "python3", "bash", "sh")) {
            return isCheckScriptName(program)
        }
        if (!systemOrBare(programPath)) return false
        var args = words.drop(1)
        while (args.firstOrNull()?.let { it.startsWith("-") && it != "-" } == true) {
            if (args.first().any { it == 'c' || it == 'm' }) return false
            args = args.drop(1)
        }
        val script = args.firstOrNull() ?: return false
        return isCheckScriptName(script.substringAfterLast('/'))
    }

    private fun isCheckScriptName(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "live_check" || (lower.startsWith("live_check.") && lower.length > "live_check.".length) ||
            (lower.startsWith("check_") && lower.getOrNull(6)?.isLetterOrDigit() == true) ||
            (lower.endsWith("_check.py") && lower.length > "_check.py".length) ||
            lower == "verify" || lower.startsWith("verify.") || lower.startsWith("verify_") ||
            lower.startsWith("verify-") ||
            (name.startsWith("verify") && name.getOrNull(6)?.isUpperCase() == true)
    }

    private fun isLiveFilter(words: List<String>): Boolean {
        val programPath = words.firstOrNull() ?: return false
        if (!systemOrBare(programPath)) return false
        val program = programPath.substringAfterLast('/')
        if (program !in liveFilters) return false
        // Filters that can write a file or run a helper program are not
        // read-only stdin filters.
        return words.drop(1).none {
            it.startsWith("--output") || it.startsWith("--compress-program") ||
                it.startsWith("--pre") || (program == "sort" && it.startsWith("-o"))
        }
    }

    /**
     * Non-mutating/diagnostic shell shape: every stage read-only, or
     * no obvious mutating verb, write redirect, or file-write API.
     * Conservative: a mutating token anywhere keeps the banner owed
     * until a relevant check or exact rerun clears it.
     */
    private fun isNonMutatingDiagnostic(command: String, stages: List<String>,
                                        output: String = ""): Boolean {
        if (isStickyHealth(command, output)) return false
        if (stages.isNotEmpty() && stages.all { shellStageReadOnlyOrHarmless(it) }) {
            return true
        }
        if (Regex("""(?<!>)>(?!/dev/null\b)""").containsMatchIn(command) ||
            command.contains(">>")) return false
        val mutating = Regex(
            """\b(?:rm|mv|cp|mkdir|rmdir|touch|chmod|chown|ln|dd|mkfs|mount|umount|""" +
            """kill|pkill|reboot|shutdown|install|uninstall|disable|enable|""" +
            """setprop|truncate|shred|tee)\b|""" +
            """\bctl\.restart\b|\bsvc\b|subprocess\.run\b|""" +
            """\bpm\s+(?:install|uninstall|disable|enable|clear)\b|""" +
            """\bsettings\s+put\b|\bcontent\s+(?:insert|update|delete|call)\b|""" +
            """\bsed\s+-i\b|\bam\s+(?:start|force-stop|kill)\b|""" +
            """os\.(?:remove|unlink|rename|replace|mkdir|rmdir)|shutil\.|""" +
            """write_text|write_bytes|open\([^)]*['"][wa]""",
            RegexOption.IGNORE_CASE)
        return !mutating.containsMatchIn(command)
    }

    private fun isStickyHealth(command: String, output: String): Boolean =
        Regex(
            """\b(?:pgrep|pidof)\b|/proc/|\bservice\s+check\b|""" +
            """\bdumpsys\s+(?:thermal\w*|battery\w*|siop\w*)\b|""" +
            """\b(?:thermal|battery|siop|keepalive|watchdog|daemon|study-guard)\b|""" +
            """\b(?:FIX_FAILED|VERIFY_FAILED)\b|\bctl\.restart\b|""" +
            """\bsvc\b|subprocess\.run\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(command + "\n" + output)

    private fun hasStickyMarker(output: String): Boolean =
        Regex("""\b(?:FIX_FAILED|VERIFY_FAILED)\b""").containsMatchIn(output)

    private fun isStickyHealthProbe(command: String): Boolean =
        Regex(
            """\b(?:pgrep|pidof)\b|/proc/|\bservice\s+check\b|""" +
            """\bdumpsys\s+(?:thermal\w*|battery\w*|siop\w*)\b|""" +
            """\bctl\.restart\b|\bsvc\b|subprocess\.run\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(command) ||
        (Regex("""\b(?:ps|pgrep|pidof|service|dumpsys|getprop)\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(command) &&
         Regex("""\b(?:thermal|battery|siop|keepalive|watchdog|daemon|study-guard)\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(command))

    private fun normalizedKey(command: String): String = command.trim()
        // A clean producer rerun clears a masked failure: trailing
        // trivial echo/true/: marker stages are not part of identity.
        .replace(Regex("""\s*(?:;|\n|&&)\s*(?:echo|printf|true|:)(?:\s+[^;&|\n]*)?$"""), "")
        .replace(Regex("^cd\\s+\\S+\\s*&&\\s*"), "")
        .replace(Regex("\\s+"), " ")
        .replace("./gradlew", "gradlew")
        .replace("npm run test", "npm test")
        .lowercase()
}
