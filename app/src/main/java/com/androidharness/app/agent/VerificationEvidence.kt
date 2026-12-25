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
    private val checkTask = Regex("(?:^|[\\s:])(?:test\\w*|check\\w*|lint\\w*|build|assemble\\w*|verify|typecheck|tsc|pytest)(?:$|[\\s:])", RegexOption.IGNORE_CASE)
    private val edits = setOf("write_file", "edit_file", "multi_edit", "apply_patch", "move_file", "delete_file", "shell_background", "device_owner_shell", "task", "git_checkout", "git_pull", "create_dir")
    private val exit = Regex("(?m)^exit code: (-?\\d+)\\s*$")
    private val readOnlyShell = Regex("^(?:ls|cat|head|tail|wc|grep|rg|find|stat|file|pwd|git\\s+(?:status|diff|log|show))\\b")

    fun collect(messages: List<ChatMessage>): List<VerificationCheck> {
        val calls = messages.filter { it.role == Role.ASSISTANT && it.toolCallId == null }
            .flatMap { it.toolCalls }.associateBy { it.id }
        val checks = linkedMapOf<String, VerificationCheck>()
        fun invalidate() { checks.replaceAll { _, check -> if (check.status == CheckStatus.PASSED) check.copy(status = CheckStatus.STALE) else check } }
        var pendingFailure: String? = null
        for (message in messages) {
            if (message.role != Role.TOOL) continue
            val call = calls[message.toolCallId] ?: continue
            if (call.name in edits) {
                invalidate()
                if (message.isError) pendingFailure = call.name
            }
            if (call.name != "shell") continue
            val command = runCatching {
                Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.trim() ?: continue
            // A verification stage inside an && or ; chain counts:
            // the shell error flag and exit line are the evidence,
            // and a masked early chain failure reports as an error.
            // Fake checks (echo npm test) still never count.
            val stages = command.split(Regex("&&|;|\\n")).map { it.trim() }
            val isCheck = stages.any { stage ->
                val clean = stage.replace(Regex("""['"]([A-Za-z0-9:_-]+)['"]"""), "$1")
                !stage.contains(Regex("[|`]|\\$\\(")) &&
                    !stage.contains(Regex("(?:^|\\s)(?:echo|printf)(?:\\s|$)")) &&
                    checkCommand.containsMatchIn(clean) && checkTask.containsMatchIn(clean)
            }
            if (!isCheck) {
                // Cleanup/verification evidence in output counts even
                // when the command shape is not a known test runner:
                // device case failed shell, then cleanup verified
                // 33/33 exit 0, yet recheck was falsely owed.
                val fraction = Regex("(\\d+)\\s*/\\s*(\\d+)").find(message.text)
                val verifiedFraction = fraction != null &&
                    fraction.groupValues[1] == fraction.groupValues[2] &&
                    fraction.groupValues[1].toIntOrNull()?.let { it > 0 } == true &&
                    Regex("verified|passed|clean|ok", RegexOption.IGNORE_CASE)
                        .containsMatchIn(message.text)
                if (!message.isError && verifiedFraction) {
                    pendingFailure = null
                    checks.entries.removeAll { it.value.status == CheckStatus.FAILED }
                    checks[command] = VerificationCheck(command, CheckStatus.PASSED)
                    continue
                }
                // Read-only inspection after a pass does not stale it
                // and its failure does not owe a verification recheck.
                if (!readOnlyShell.containsMatchIn(command)) {
                    invalidate()
                    if (message.isError) pendingFailure = call.name
                }
                continue
            }
            pendingFailure = null
            val code = exit.find(message.text)?.groupValues?.get(1)?.toIntOrNull()
            val status = when {
                message.isError || (code != null && code != 0) -> CheckStatus.FAILED
                code == 0 -> CheckStatus.PASSED
                else -> CheckStatus.UNKNOWN
            }
            // A later passing recheck recovers earlier failed checks;
            // they are history, not the current verification state.
            if (status == CheckStatus.PASSED) {
                checks.entries.removeAll { it.value.status == CheckStatus.FAILED }
            }
            checks[command] = VerificationCheck(command, status)
        }
        val result = checks.values.toMutableList()
        pendingFailure?.let {
            result += VerificationCheck(
                "No verification check ran after failed $it", CheckStatus.NOT_RUN)
        }
        return result
    }
}
