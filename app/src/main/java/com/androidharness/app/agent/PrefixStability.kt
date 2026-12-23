package com.androidharness.app.agent

import com.androidharness.app.caveman.CavemanIntensity
import com.androidharness.app.data.AppSettings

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
        // cavemanInstalled is file/plugin state and defers in
        // FrozenSystemCache; intensity and wenyan are user settings.
        // deferTools changes tool splitting, not system bytes.
        "$componentsOnDemand|${cavemanIntensity.name}|$cavemanWenyan"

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
    ): String = listOfNotNull(
        startNotes.takeIf { firstRound },
        drain,
        promptInstructions,
    ).filter { it.isNotBlank() }
        // Start notes arrive with a leading separator for the old
        // append-into-tail shape; joining owns separators now, so a
        // missing start note never leaves a leading blank line and
        // present parts are separated exactly once.
        .joinToString("\n\n") { it.trimStart('\n') }
}
