package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import kotlinx.serialization.json.put

/**
 * Harness-context commit cluster extracted verbatim from AgentEngine
 * (god-object slice): stable sections committed into history once per
 * version plus this round's ephemeral tail (loop-guard note, pending
 * tail/nudge notes, worldbook tail, hook one-shots). This is the
 * prepareRun/runSystemPrompt/commitHarnessContext prefix-orchestration
 * cluster's safest piece: the only engine dependency is the memory
 * repository, carried through [Host] exactly as SystemPrompts does, and
 * the round's tail text/stable sections arrive as plain values (the
 * engine's RoundRequest stays private). Committed section bytes and
 * tail bytes are cache-prefix/tail bytes: wording must not change
 * without treating it as a deliberate prefix rebuild.
 */
internal object HarnessTailCommitter {

    /** Engine dependencies for [commitHarnessContext]. */
    internal class Host(
        val universalMemory: com.androidharness.app.data.MemoryRepository?,
    )

    data class HarnessTail(
        val text: String,
        val message: ChatMessage?,
        val suppliedMemories: List<com.androidharness.app.core.SuppliedMemory>,
    )

    /**
     * Event-triggered L1 verification nudge based on the most recent tool
     * result in [working]. Only appended inside the ephemeral
     * <harness-context> tail when SearchControls.maxIntelligenceNudge is on.
     */
    internal fun l1VerificationNudge(recentText: String): String? {
        if (recentText.isBlank()) return null
        val t = recentText.lowercase()
        val notes = mutableListOf<String>()
        val looksLikeError = listOf(
            "syntax error", "traceback", "exit code: 1", "exit code: 2",
            "command not found", "permission denied", "failed with an exception", "compilation error",
        ).any { it in t }
        if (looksLikeError) {
            notes += "Last tool output showed an error: diagnose the root cause and verify the fix with a re-run instead of repeating the same call."
        }
        val looksLikeThermalOrClock = listOf(
            "thermal_pwrlevel", "max_clock_mhz", "max_gpuclk",
            "thermal status 3", "thermal status 4", "cpufreq_max_limit", "160000000", "clock_mhz=160",
        ).any { it in t }
        if (looksLikeThermalOrClock) {
            notes += "Thermal/clock clamp seen: inspect sysfs votes (thermal_pwrlevel, cpufreq_max_limit) and active override apps/modules before naming a root cause."
        }
        val looksLikeEdit = listOf(
            "committed", "updated file", "wrote ", "file edited", "patch applied", "created file",
        ).any { it in t }
        if (looksLikeEdit) {
            notes += "Change detected: run a quick read-back or verification check on live state before concluding."
        }
        return notes.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Ephemeral-tail-only loaded-skills line (names only, capped). */
    internal fun loadedSkillsLine(names: List<String>): String? =
        names.distinct().takeIf { it.isNotEmpty() }?.let {
            "Loaded skills: " + it.take(24).joinToString(", ") +
                if (it.size > 24) " (+${it.size - 24} more)" else ""
        }

    /**
     * Skills actually loaded via skill_view in this session history,
     * in first-load order. A call whose tool result errored did not
     * load anything and is excluded; a call with no result yet (the
     * current round) counts, since its content is about to land.
     * Enabled-but-never-loaded skills are never listed: naming all of
     * them taught nothing and did not stop repeat skill_view dedups.
     */
    internal fun loadedSkillNames(working: List<ChatMessage>): List<String> {
        val failedIds = working.filter { it.role == Role.TOOL && it.isError }
            .mapNotNull { it.toolCallId }.toSet()
        val nameArg = Regex(""""name"\s*:\s*"([^"]+)"""")
        return working.flatMap { it.toolCalls }
            .filter { it.name == "skill_view" && it.id !in failedIds }
            .mapNotNull { nameArg.find(it.argumentsJson)?.groupValues?.get(1)?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    internal const val LARGE_CONTEXT_HYGIENE_THRESHOLD_TOKENS = 250_000

    /** Ephemeral-tail-only hygiene hint for very large contexts. */
    internal fun largeContextHygieneHint(contextTokens: Int, enabled: Boolean): String? =
        if (enabled && contextTokens > LARGE_CONTEXT_HYGIENE_THRESHOLD_TOKENS)
            "Large-context hygiene: keep todo_write plans brief and prefer one bounded check over sleep polling loops (which can trip the 180s hang guard)."
        else null

    /**
     * Ephemeral claim audit for the verify-on-stop continuation: dropped
     * caveats, chronology/causal direction, root-cause contradictions,
     * zero-delta "proof", and mutation/reset during a read-only diagnostic
     * question without approval or a prior delta. Heuristic triggers only;
     * the tail instructs the audit, it does not assert the claim is wrong.
     */
    internal fun claimAuditNotes(
        messages: List<ChatMessage>,
        turn: List<ChatMessage>,
        callsById: Map<String, com.androidharness.app.core.ToolCallData>,
    ): List<String> {
        val notes = mutableListOf<String>()
        val userText = messages.lastOrNull { it.role == Role.USER && !it.ephemeral }?.text.orEmpty().lowercase()
        val assistantText = turn.lastOrNull { it.role == Role.ASSISTANT && it.text.isNotBlank() }?.text.orEmpty()
        val a = assistantText.lowercase()
        // Historical reads (recall, skill_view, memory) quote old
        // incidents verbatim; their text is not current-turn evidence.
        // Dec 30, 2026: a recalled mistake log containing the words
        // "syntax error" and "unverified" fired verify-on-stop after a
        // substantive final, buying a verification round and a short
        // status repeat that buried the real answer.
        fun toolName(message: ChatMessage): String =
            message.toolName ?: message.toolCallId?.let { callsById[it]?.name }.orEmpty()
        val relevantTools = setOf("shell", "device_owner_shell", "read_file", "grep",
            "search_files", "list_files", "write_file", "edit_file", "multi_edit",
            "apply_patch", "move_file", "delete_file", "file_restore", "create_dir")
        val toolText = turn.filter { it.role == Role.TOOL && toolName(it) in relevantTools }
            .joinToString("\n") { it.text }.lowercase()
        val diagnosticQuestion = listOf("why", "what caused", "diagnose", "check", "investigate", "read-only", "read only")
            .any { it in userText }
        val approved = listOf("approve", "approved", "go ahead", "fix it", "apply", "reset it", "do it")
            .any { it in userText }
        val mutationTools = setOf("write_file", "edit_file", "multi_edit", "apply_patch", "move_file", "delete_file", "file_restore")
        val mutated = turn.any { msg ->
            val name = msg.toolName ?: msg.toolCallId?.let { callsById[it]?.name }.orEmpty()
            name in mutationTools ||
                (name in setOf("shell", "device_owner_shell") &&
                    Regex("\\b(rm|mv|cp|sed -i|reset|reboot|settings put|pm clear|kill)\\b")
                        .containsMatchIn(msg.toolCallId?.let { callsById[it]?.argumentsJson }.orEmpty().lowercase()))
        }
        val priorDelta = listOf("delta", "before:", "after:", "changed from", "diff").any { it in toolText }
        if (diagnosticQuestion && mutated && !approved && !priorDelta) {
            notes += "Read-only diagnostic: no mutation or state reset without explicit approval or a measured prior delta; report findings first."
        }
        val caveatInTools = listOf("unverified", "not proven", "pending", "unconfirmed", "device verification pending")
            .any { it in toolText }
        val definitive = listOf("fixed", "root cause is", "verified", "proven", "resolved").any { it in a }
        if (caveatInTools && definitive && !listOf("unverified", "pending", "not proven").any { it in a }) {
            notes += "A caveat from tool output (unverified/pending) was dropped from the conclusion; restore it unless the check now proves it."
        }
        if (listOf("predates", "before install", "already present", "pre-existing").any { it in toolText } &&
            listOf("caused by", "root cause").any { it in a }) {
            notes += "Root-cause contradiction check: evidence says the symptom predates the blamed change; verify chronological and causal direction before naming a cause."
        }
        if (Regex("\\b(caused|because of|due to)\\b").containsMatchIn(a) &&
            Regex("\\b(after|later|following)\\b").containsMatchIn(a) && definitive) {
            notes += "Chronology check: confirm the claimed cause precedes the effect in time; sequence alone is not causation."
        }
        val zeroDelta = listOf("no change", "unchanged", "delta: 0", "delta 0", "same as before", "0 difference")
            .any { it in toolText }
        if (zeroDelta && listOf("fixed", "improved", "resolved", "proof").any { it in a }) {
            notes += "Zero-delta proof check: measured delta is zero/unchanged, so do not claim a fix or improvement without a nontrivial delta."
        }
        return notes
    }

    /**
     * Bounded verify-on-stop decision. Returns the ephemeral tail for the
     * single automatic continuation allowed per user turn, or null when
     * disabled, already used, no trigger, or a later verification check
     * already ran. The Recheck needed card remains the fallback.
     */
    internal fun verifyOnStopTail(
        messages: List<ChatMessage>,
        enabled: Boolean,
        alreadyUsed: Boolean,
    ): String? {
        if (!enabled || alreadyUsed) return null
        val turnStart = messages.indexOfLast { it.role == Role.USER && !it.ephemeral }
        val turn = if (turnStart >= 0) messages.drop(turnStart + 1) else messages
        val callsById = turn.flatMap { it.toolCalls }.associateBy { it.id }
        val editTools = setOf("write_file", "edit_file", "multi_edit", "apply_patch", "move_file", "delete_file", "file_restore", "create_dir")
        fun toolName(message: ChatMessage): String =
            message.toolName ?: message.toolCallId?.let { callsById[it]?.name }.orEmpty()
        fun isTrigger(message: ChatMessage): Boolean {
            if (message.role != Role.TOOL) return false
            val name = toolName(message)
            // Only current work tools trigger. A failed remember, a
            // recalled historical log, or a loaded skill quoting old
            // errors is not unverified work (Dec 30, 2026).
            if (name != "shell" && name != "device_owner_shell" && name !in editTools) return false
            // Intra-call verification (Dec 30, 2026 strict-rule
            // edit): stdout proves the mutation and its grep
            // verify stage counted 1 with json valid; a later
            // expected-probe final exit 1 is not unverified work.
            val intraCallVerified =
                Regex("""(?im)^verify:\s*\n\s*[1-9]\d*\s*$""")
                    .containsMatchIn(message.text) &&
                Regex("""(?im)\b(?:json valid|written|appended)\b""")
                    .containsMatchIn(message.text)
            if (intraCallVerified) return false
            return message.isError || l1VerificationNudge(message.text) != null
        }

        // Check-like means a verification command in command position
        // (start, or after ; && || | (), never a substring mention:
        // "echo test" or "ls /sdcard/check" must not false-recover a
        // failed shell call (4.1-172, Gemini 171 minor). Gradle task
        // names count after a gradle/gradlew invocation; distinctive
        // thermal node names count anywhere.
        fun checkLikeCommand(argsJson: String): Boolean {
            val command = Regex("\"command\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                .find(argsJson)?.groupValues?.get(1)
                ?.replace("\\n", "\n")?.replace("\\\"", "\"")
                ?: argsJson
            val c = command.lowercase()
            val atCommand = Regex(
                "(?m)(^|[;&|]\\s*|&&\\s*|\\|\\|\\s*|\\(\\s*|\\bsudo\\s+|\\bdoas\\s+)" +
                    "(test|check|verify|lint|assemble|build|sha256sum)\\b")
            val gitCheck = Regex(
                "(?m)(^|[;&|]\\s*|&&\\s*|\\|\\|\\s*|\\(\\s*)git\\s+(status|diff)\\b")
            val ghCheck = Regex(
                "(?m)(^|[;&|]\\s*|&&\\s*|\\|\\|\\s*|\\(\\s*)gh\\s+(run|release)\\s+view\\b")
            val gradleCheck = Regex(
                "(?m)(^|[;&|]\\s*|&&\\s*|\\|\\|\\s*|\\(\\s*)(\\./)?gradle(w)?\\b" +
                    "[^;&|\\n]*\\b(test\\w*|check\\w*|lint\\w*|assemble\\w*|build\\w*)\\b")
            return atCommand.containsMatchIn(c) || gitCheck.containsMatchIn(c) ||
                ghCheck.containsMatchIn(c) || gradleCheck.containsMatchIn(c) ||
                "thermal_pwrlevel" in c || "max_clock_mhz" in c
        }

        fun recoveredAfter(index: Int): Boolean {
            val trigger = turn[index]
            val name = toolName(trigger)
            if (!trigger.isError) return false
            // Target matching (4.1-171): a later unrelated successful
            // same-tool call (ls exit 0 after pm suspend exit 1) does
            // not recover the failure. Recovery needs a shared
            // distinctive target token between the two calls' arguments
            // (package, path, file), or a check-like command. Generic
            // shell words never count as a target. When neither call
            // carries arguments, same-tool success still recovers, the
            // pre-171 behavior for argument-less records. Check-like
            // recovery needs command position (4.1-172), not a
            // substring mention in a path or echo.
            fun argsOf(message: ChatMessage): String =
                message.toolCallId?.let { callsById[it]?.argumentsJson }.orEmpty().lowercase()
            val generic = setOf("command", "shell", "exit", "code", "echo", "true",
                "false", "test", "check", "verify", "grep", "cat", "head", "tail",
                "ls", "pwd", "sudo", "bash", "output", "error", "failed", "success")
            fun targets(text: String): Set<String> =
                Regex("[a-z0-9][a-z0-9._/-]{3,}").findAll(text)
                    .map { it.value.trim('.', '/', '-') }
                    .filter { it.length >= 4 && it !in generic }
                    .toSet()
            val triggerTargets = targets(argsOf(trigger))
            return turn.drop(index + 1).any { later ->
                if (later.role != Role.TOOL || later.isError || toolName(later) != name) {
                    false
                } else if (name in setOf("shell", "device_owner_shell") &&
                    "exit code: 0" !in later.text.lowercase()) {
                    false
                } else {
                    val laterArgs = argsOf(later)
                    // Empty trigger targets recover only for truly
                    // argument-less records on both sides; a later
                    // call carrying unrelated arguments proves nothing.
                    checkLikeCommand(laterArgs) ||
                        (triggerTargets.isEmpty() &&
                            laterArgs.trim() in setOf("", "{}", "[]")) ||
                        targets(laterArgs).intersect(triggerTargets).isNotEmpty()
                }
            }
        }
        fun isVerification(message: ChatMessage): Boolean {
            if (message.role != Role.TOOL || message.isError) return false
            val name = toolName(message)
            if (name in setOf("read_file", "grep", "search_files", "list_files")) return true
            if (name != "shell" && name != "device_owner_shell") return false
            val command = message.toolCallId?.let { callsById[it]?.argumentsJson }.orEmpty().lowercase()
            val text = message.text.lowercase()
            val exitZero = "exit code: 0" in text
            // Bare cat read-back counts as verification here only;
            // checkLikeCommand (recovery) stays stricter (4.1-173).
            val catReadBack = Regex(
                "(?m)(^|[;&|]\\s*|&&\\s*|\\|\\|\\s*|\\(\\s*)cat\\s+\\S")
                .containsMatchIn(command)
            val checkLike = checkLikeCommand(command) || catReadBack ||
                listOf("verified", "passed", "read-back", "read back").any { it in text }
            return exitZero && checkLike
        }
        val triggerIndex = turn.indexOfLast(::isTrigger)
        val audit = claimAuditNotes(messages, turn, callsById)
        if (triggerIndex < 0 && audit.isEmpty()) return null
        if (triggerIndex >= 0 && recoveredAfter(triggerIndex) && audit.isEmpty()) return null
        if (triggerIndex >= 0 && turn.drop(triggerIndex + 1).any(::isVerification) && audit.isEmpty()) return null
        val l1 = (if (triggerIndex >= 0) l1VerificationNudge(turn[triggerIndex].text) else null)
            ?: "Last tool output needs verification before concluding."
        val auditText = if (audit.isEmpty()) "" else " Claim audit: " + audit.joinToString(" ")
        return "\n\nVerify-on-stop: $l1$auditText Run exactly one bounded verification check now. " +
            "If it confirms the delivered final, end with no text or one line leading with the substantive outcome; " +
            "never replace the delivered final with a short status repeat. If it fails or contradicts the final, " +
            "lead with the correction. Do not loop."
    }

    /**
     * Commits stable harness-context sections into [working] once per
     * version and builds this round's ephemeral tail. Extracted from
     * [run] for the JVM method size limit; behavior identical.
     */
    suspend fun commitHarnessContext(
        host: Host,
        roundTailText: String,
        stableSections: List<Pair<String, String>>,
        loopStage: LoopGuardStage,
        loopNote: String,
        pendingTailNotes: String,
        pendingNudgeTail: String,
        agentContextEnabled: Boolean,
        hooksActive: Boolean,
        hook: suspend (String, kotlinx.serialization.json.JsonObject) -> com.androidharness.app.config.HookResult,
        earlyNotices: MutableList<String>,
        conversation: com.androidharness.app.data.ConversationConfig,
        sessionId: String,
        memoryQuery: String,
        memoryChars: () -> Int,
        countMemoryUse: () -> Boolean,
        working: MutableList<ChatMessage>,
        worldBookTail: String,
        startNotes: String,
        runContext: com.androidharness.app.config.ConfigRunContext,
        iterations: Int,
        suppliedMemoriesIn: List<com.androidharness.app.core.SuppliedMemory>,
        contextTokens: Int = 0,
        emit: suspend (AgentEvent) -> Unit,
    ): HarnessTail {
        var supplied = suppliedMemoriesIn
        var volatileTailText = roundTailText + PromptBlocks.loopTail(loopStage, loopNote) +
            pendingTailNotes + pendingNudgeTail
        if (agentContextEnabled) {
            val before = if (hooksActive) hook(com.androidharness.app.config.HookEvents.PROMPT, kotlinx.serialization.json.buildJsonObject {
                put("agent", runContext.agent); put("iteration", iterations)
            }) else com.androidharness.app.config.HookResult()
            earlyNotices.forEach { emit(AgentEvent.Notice(it)) }; earlyNotices.clear()
            supplied = emptyList()
            val memoryBlock = if (conversation.personalizationEnabled)
                host.universalMemory?.promptBlock(sessionId, memoryQuery,
                    { memories -> supplied = memories.map {
                        com.androidharness.app.core.SuppliedMemory(it.id, it.text) } },
                    maxChars = memoryChars(), countUse = countMemoryUse()) else null
            val sections = stableSections +
                ("memory" to PromptBlocks.stableBlock(conversation.isChat, memoryBlock))
            for ((section, text) in sections) {
                HarnessContext.appendIfChanged(working, section, text)?.let { committed ->
                    working += committed
                    emit(AgentEvent.ToolMessageCommitted(committed))
                }
            }
            volatileTailText += PromptBlocks.tailBlock(worldBookTail,
                HookTailText.build(startNotes, runContext.drainInstructions(), before.instructions, firstRound = iterations == 1))
        }
        val effectiveTailText = (if (com.androidharness.app.tools.SearchControls.searchMoreNudge) {
                val nudge = "Search preference: Call web_search proactively to verify current facts, specs, prices, and changing details before answering."
                if (volatileTailText.isBlank()) nudge else "$volatileTailText\n$nudge"
            } else volatileTailText).let { base ->
            if (com.androidharness.app.tools.SearchControls.maxIntelligenceNudge) {
                val nudge = "Reasoning & debug preference: Drill down to root causes (sysfs clamps like thermal_pwrlevel/max_freq, active override apps/tiles/scripts), read full per-app overrides before concluding, run a short controlled before/after test, and avoid ask_user on read-only diagnostic steps."
                val l1 = l1VerificationNudge(working.asReversed().firstOrNull { it.role == Role.TOOL }?.text.orEmpty())
                val hygiene = largeContextHygieneHint(contextTokens, enabled = true)
                val combined = listOfNotNull(nudge, l1, hygiene).joinToString("\n")
                if (base.isBlank()) combined else "$base\n$combined"
            } else base
        }
        // Every iteration, not just the first: the line names skills
        // actually loaded via skill_view in this session so later
        // rounds and turns do not reload them. Ephemeral tail only.
        val withSkills = run {
            val line = runCatching {
                loadedSkillsLine(loadedSkillNames(working))
            }.getOrNull()
            when {
                line == null -> effectiveTailText
                effectiveTailText.isBlank() -> line
                else -> "$effectiveTailText\n$line"
            }
        }
        var volatileTailMessage: ChatMessage? = withSkills.takeIf { it.isNotBlank() }
            ?.let { ChatMessage(role = Role.USER,
                text = "<harness-context>\n${it.trimStart()}\n</harness-context>", ephemeral = true) }
        return HarnessTail(volatileTailText, volatileTailMessage, supplied)
    }
}
