package com.androidharness.app.agent

import com.androidharness.app.caveman.CavemanIntensity
import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.ToolSchema

/**
 * The slice of [AppSettings] that can change the cached prompt prefix:
 * system-prompt text (subagent/auto-continue wording, caveman transform,
 * compact component instructions) and the attached tool set (subagent and
 * storage-card switches, deferred-tool splitting).
 *
 * Snapshotted once per run. Mid-run settings writes, including the
 * engine's own learned-limit and buffered-model bookkeeping and any
 * unrelated preference the user toggles while a turn runs, must not
 * rebuild the system prompt or reshuffle tools between rounds: one early
 * byte change re-bills the whole history uncached. Prefix-relevant
 * changes apply from the next turn instead. Every other setting stays
 * live via [applyTo], so e.g. the stall timeout still reads fresh.
 *
 * Deliberately excluded: streamFileWritesAsText and the buffered/declined
 * model sets. File-block instructions ride the volatile tail only, so
 * learning them mid-run costs tail tokens, never the prefix.
 */
data class PrefixSettings(
    val subagentsEnabled: Boolean,
    val storageAccessCards: Boolean,
    val deferTools: Boolean,
    val componentsOnDemand: Boolean,
    val autoContinueQuestions: Boolean,
    val cavemanInstalled: Boolean,
    val cavemanIntensity: CavemanIntensity,
    val cavemanWenyan: Boolean,
) {
    /** [live] with the prefix-relevant fields pinned to this snapshot. */
    fun applyTo(live: AppSettings): AppSettings = live.copy(
        subagentsEnabled = subagentsEnabled,
        storageAccessCards = storageAccessCards,
        deferTools = deferTools,
        componentsOnDemand = componentsOnDemand,
        autoContinueQuestions = autoContinueQuestions,
        cavemanInstalled = cavemanInstalled,
        cavemanIntensity = cavemanIntensity,
        cavemanWenyan = cavemanWenyan,
    )

    /**
     * Stable identity for the frozen-system key: only fields that change
     * frozen system bytes or the attached tool split. Subagent, storage
     * card and auto-continue switches gate execution and ride the
     * committed harness context, so they are excluded.
     */
    fun hashInput(): String =
        "$deferTools|$componentsOnDemand|" +
            "$cavemanInstalled|${cavemanIntensity.name}|$cavemanWenyan"

    companion object {
        fun from(settings: AppSettings): PrefixSettings = PrefixSettings(
            subagentsEnabled = settings.subagentsEnabled,
            storageAccessCards = settings.storageAccessCards,
            deferTools = settings.deferTools,
            componentsOnDemand = settings.componentsOnDemand,
            autoContinueQuestions = settings.autoContinueQuestions,
            cavemanInstalled = settings.cavemanInstalled,
            cavemanIntensity = settings.cavemanIntensity,
            cavemanWenyan = settings.cavemanWenyan,
        )
    }
}

/**
 * Tool presence and schema snapshot for one run.
 *
 * Availability is re-evaluated every round upstream: global MCP servers
 * that finish connecting after round 1, CodeGraph indexing completing,
 * a shared screen appearing, or a live tool description changing all
 * insert or rewrite a schema mid-run and invalidate the cached prefix
 * from the tool list onward. First sighting per [key] wins for the rest
 * of the run; newly appearing tools join next turn. A tool that
 * disappears keeps its schema for prefix stability; calling it fails
 * gracefully through the normal unavailable-tool path.
 *
 * Mode, permission and vision no longer filter schemas (execution is
 * gated instead), so one key covers the whole run.
 */
class ToolPresenceSnapshot {
    private val byKey = HashMap<String, List<ToolSchema>>()

    fun stabilize(key: String, schemas: List<ToolSchema>): List<ToolSchema> =
        byKey.getOrPut(key) { schemas.sortedBy { it.name } }
}

/**
 * Hook text for the volatile tail, and only the volatile tail.
 *
 * Session-start/message notes describe the run, so they ride round 1
 * only instead of re-billing in every round's tail. Drained one-shot
 * instructions and per-round prompt-hook instructions are consumed
 * exactly once by construction and never enter the stable history, so
 * their appearance and disappearance cannot break the cached prefix.
 */
object HookTailText {
    fun build(
        startNotes: String,
        drain: String,
        promptInstructions: String,
        firstRound: Boolean,
    ): String = buildString {
        if (firstRound && startNotes.isNotBlank()) append(startNotes)
        if (drain.isNotBlank()) append("\n\n").append(drain)
        if (promptInstructions.isNotBlank()) append("\n\n").append(promptInstructions)
    }
}
