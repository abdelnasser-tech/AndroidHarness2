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
                val combined = if (l1 != null) "$nudge\n$l1" else nudge
                if (base.isBlank()) combined else "$base\n$combined"
            } else base
        }
        var volatileTailMessage: ChatMessage? = effectiveTailText.takeIf { it.isNotBlank() }
            ?.let { ChatMessage(role = Role.USER,
                text = "<harness-context>\n${it.trimStart()}\n</harness-context>", ephemeral = true) }
        return HarnessTail(volatileTailText, volatileTailMessage, supplied)
    }
}
