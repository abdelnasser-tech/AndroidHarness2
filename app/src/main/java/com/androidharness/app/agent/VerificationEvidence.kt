package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// NOT_RUN: a shell/mutation tool failed and no verification check
// ran after it. Explicit flag instead of a silent "checks not run".
internal enum class CheckStatus { PASSED, FAILED, UNKNOWN, STALE, NOT_RUN }
internal data class VerificationCheck(val command: String, val status: CheckStatus)

internal object VerificationEvidence {
    private val checkCommand = Regex("^(?:(?:\\./)?gradlew?|mvnw?|npm|pnpm|yarn|bun|pytest|python3?|cargo|go|make|npx)\\s+", RegexOption.IGNORE_CASE)
    private val checkTask = Regex("(?:^|[\\s:])(?:test\\w*|check\\w*|lint\\w*|build|assemble\\w*|verify|typecheck|tsc|pytest|connected\\w*AndroidTest|unittest)(?:$|[\\s:])", RegexOption.IGNORE_CASE)
    private val edits = setOf("write_file", "edit_file", "multi_edit", "apply_patch", "move_file", "delete_file", "file_restore", "shell_background", "task", "git_checkout", "git_pull", "git_branch_manage", "github_file", "skill_manage", "pkg_install", "android_sdk_install", "create_dir")
    private val exit = Regex("(?m)^exit code: (-?\\d+)(?:; timeout: (?:true|false))?\\s*$")
    private val readOnlyShell = Regex("^(?:ls|cat|head|tail|wc|grep|rg|find|stat|file|pwd|git\\s+(?:status|diff|log|show))\\b")

    fun collect(messages: List<ChatMessage>): List<VerificationCheck> {
        val callQueues = messages.filter { it.role == Role.ASSISTANT && it.toolCallId == null }
            .flatMap { it.toolCalls }.groupBy { it.id }
            .mapValues { ArrayDeque(it.value) }
        val checks = linkedMapOf<String, VerificationCheck>()
        fun invalidate() { checks.replaceAll { _, check -> if (check.status == CheckStatus.PASSED) check.copy(status = CheckStatus.STALE) else check } }
        val pendingFailures = linkedSetOf<String>()
        for (message in messages) {
            if (message.role != Role.TOOL) continue
            val call = message.toolCallId?.let { callQueues[it]?.removeFirstOrNull() } ?: continue
            if (call.name in edits) {
                invalidate()
                if (message.isError) pendingFailures += call.name else pendingFailures -= call.name
            }
            if (call.name != "shell" && call.name != "device_owner_shell") continue
            val command = runCatching {
                Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.trim() ?: continue
            // A verification stage inside an && or ; chain counts:
            // the shell error flag and exit line are the evidence,
            // and a masked early chain failure reports as an error.
            // Fake checks (echo npm test) still never count.
            val masked = command.contains("||") || command.trimEnd().endsWith("&") ||
                Regex("(?:;|&&|\\n)\\s*(?:true|echo|printf)(?:\\s|$)").containsMatchIn(command)
            val stages = command.split(Regex("&&|;|\\n")).map { it.trim() }
            val isCheck = !masked && stages.any { stage ->
                val clean = stage.replace(Regex("""['"]([A-Za-z0-9:_-]+)['"]"""), "$1")
                    .replace(Regex("^(?:[A-Za-z_][A-Za-z0-9_]*=\\S+\\s+)+"), "")
                    .replace(Regex("^timeout\\s+\\d+\\s+"), "")
                val pythonOk = !Regex("^python3?\\s").containsMatchIn(clean) ||
                    Regex("^python3?\\s+-m\\s+(?:pytest|unittest)\\b").containsMatchIn(clean) ||
                    Regex("^python3?\\s+\\S*(?:run_tests|check|verify)\\S*\\.py\\b").containsMatchIn(clean)
                !stage.contains(Regex("[|`]|\\$\\(")) &&
                    !stage.contains(Regex("(?:^|\\s)(?:echo|printf)(?:\\s|$)")) &&
                    !Regex("--dry-run|--collect-only|--help|--watch|-x\\s+test\\b").containsMatchIn(clean) &&
                    pythonOk && checkCommand.containsMatchIn(clean) && checkTask.containsMatchIn(clean)
            }
            if (!isCheck) {
                // Cleanup/verification evidence in output counts even
                // when the command shape is not a known test runner:
                // device case failed shell, then cleanup verified
                // 33/33 exit 0, yet recheck was falsely owed.
                val code0 = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull() == 0
                val commandIsVerify = Regex("\\b(?:verify|cleanup|check|test)\\b", RegexOption.IGNORE_CASE)
                    .containsMatchIn(command) &&
                    !Regex("^(?:echo|printf|cat|ls|head|tail)\\b").containsMatchIn(command.trim())
                val fractionLine = message.text.lineSequence().lastOrNull { line ->
                    Regex("\\d+\\s*/\\s*\\d+").containsMatchIn(line) &&
                        Regex("\\b(?:verified|passed|clean|ok)\\b", RegexOption.IGNORE_CASE).containsMatchIn(line)
                }
                val fractions = fractionLine?.let { Regex("(\\d+)\\s*/\\s*(\\d+)").findAll(it).toList() }.orEmpty()
                val lastFraction = fractions.lastOrNull()
                val verifiedFraction = code0 && commandIsVerify && lastFraction != null &&
                    lastFraction.groupValues[1].toIntOrNull()?.let { it > 0 } == true &&
                    lastFraction.groupValues[1].toIntOrNull() == lastFraction.groupValues[2].toIntOrNull()
                if (!message.isError && verifiedFraction) {
                    pendingFailures.clear()
                    val key = normalizedKey(command)
                    checks.entries.removeAll { normalizedKey(it.key) == key && it.value.status != CheckStatus.PASSED }
                    checks.remove(command); checks[command] = VerificationCheck(command, CheckStatus.PASSED)
                    continue
                }
                // Read-only inspection after a pass does not stale it
                // and its failure does not owe a verification recheck.
                val harmless = !command.contains(Regex("[;\\n]|&&|[<>]")) &&
                    Regex("^(?:echo|printf|date|pwd|true|cd\\s+\\S+)\\b").containsMatchIn(command.trim())
                val readOnly = !command.contains(Regex("[<>|]|\\$\\(|;|&&")) &&
                    readOnlyShell.containsMatchIn(command) &&
                    !Regex("\\bfind\\b[^\\n]*(?:-delete|-exec)").containsMatchIn(command)
                if (!readOnly && !harmless) {
                    invalidate()
                    // Only the exact same shell command succeeding clears
                    // its owed recheck; an unrelated echo/ls success does not.
                    if (message.isError) pendingFailures += call.name + ":" + normalizedKey(command)
                    else pendingFailures -= call.name + ":" + normalizedKey(command)
                }
                continue
            }
            val code = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull()
            val status = when {
                message.isError || (code != null && code != 0) -> CheckStatus.FAILED
                code == 0 -> CheckStatus.PASSED
                else -> CheckStatus.UNKNOWN
            }
            when (status) {
                CheckStatus.PASSED -> pendingFailures.clear()
                CheckStatus.FAILED -> pendingFailures.removeAll { it == call.name || it.startsWith(call.name + ":") }
                // UNKNOWN proves nothing: a prior owed recheck stays owed,
                // but an unknown check alone creates no synthetic row.
                CheckStatus.UNKNOWN -> {}
                else -> {}
            }
            // Recovery is scoped: only the same normalized check passing
            // supersedes its FAILED/STALE/UNKNOWN rows. Lint passing does
            // not erase a failed test run.
            val key = normalizedKey(command)
            if (status == CheckStatus.PASSED) {
                checks.entries.removeAll { normalizedKey(it.key) == key && it.value.status != CheckStatus.PASSED }
            }
            checks.remove(command); checks[command] = VerificationCheck(command, status)
        }
        val result = checks.values.toMutableList()
        pendingFailures.firstOrNull()?.let {
            result += VerificationCheck(
                "No verification check ran after failed ${it.substringBefore(':')}", CheckStatus.NOT_RUN)
        }
        return result
    }
    private fun normalizedKey(command: String): String = command.trim()
        .replace(Regex("^cd\\s+\\S+\\s*&&\\s*"), "")
        .replace(Regex("\\s+"), " ")
        .replace("./gradlew", "gradlew")
        .replace("npm run test", "npm test")
        .lowercase()
}
