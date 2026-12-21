package com.androidharness.app.agent

import java.security.MessageDigest
import java.util.Collections

/**
 * Every input that determines the STABLE system prompt bytes.
 *
 * Adapted from PR #78 (Epersonf, closed unmerged) and expanded for HEAD:
 * chat/code kind, search depth, image frequency, conversation fingerprint,
 * project-config fingerprint, skill catalog hash, and the settings that are
 * baked into system text. Volatile content (query-ranked memory, todo,
 * runtime environment, hook notes, date, image inventory) is deliberately
 * NOT here: it travels in the ephemeral tail, so it can change every round
 * without rewriting the cached prefix.
 *
 * Intentionally frozen as a session snapshot (rebuilt only on a key
 * change, never on compaction): AGENTS.md/HARNESS.md bodies, workspace memory file, repo map,
 * auto-loaded skill bodies. Fresh memory recall still arrives every round
 * via the tail; the model is told to use file tools for live workspace state.
 */
data class SystemKeyInputs(
    val isChat: Boolean,
    // Mode, permission, provider, model and base URL are deliberately
    // absent: none of them change the frozen system bytes any more.
    // Mode and model identity ride the committed harness context, so
    // switching plan/act, full access, provider or model appends one
    // small context version instead of rebuilding the prefix head.
    val cavemanInstalled: Boolean,
    val cavemanIntensity: String,
    val cavemanWenyan: Boolean,
    val pinnedInstructions: String,
    val enabledSkillNames: List<String>,
    val skillCatalogHash: String,
    val projectConfigHash: String,
    val repoMapEnabled: Boolean,
    val memoryAllowed: Boolean,
    val workspaceDisplayPath: String,
    val searchDepth: String,
    val imageFrequency: String,
    val conversationHash: String,
    val settingsHash: String,
    val agentContextEnabled: Boolean,
    /** Hash of always-active system-targeted worldbook text in the snapshot. */
    val worldBookSystemHash: String = "",
)

/**
 * Per-session frozen stable system prompt, byte-identical across executions
 * (new user turns) and tool rounds while [SystemKeyInputs] is unchanged.
 * This is the money path: provider prompt caches match from token zero, so
 * one changed byte early in the system prompt re-bills the whole history
 * behind it at uncached rates (measured 2.52% hit on request 1 of a turn
 * before this, 9,844 of 390,684 tokens).
 *
 * In-memory only, LRU-bounded, multi-entry per session. Process death
 * rebuilds once; persisting snapshots on disk is deferred.
 * Call [invalidate] on session deletion only. Compaction must NOT
 * invalidate: it rewrites history, not system inputs, and rebuilding
 * would re-snapshot AGENTS.md, memory, and the repo map into different
 * system bytes, cold-missing the whole compacted prefix and re-routing
 * the Meta prefix-class key. [getOrBuild] rebuilds exactly when a
 * [SystemKeyInputs] field actually changes, which is the only rebuild
 * trigger compaction-era code needs.
 */
class FrozenSystemCache {

    // Multi-entry per session keyed by input hash: toggling a setting
    // back and forth reuses the earlier snapshot instead of rebuilding
    // (and re-snapshotting AGENTS.md, memory and the repo map) each time.
    private val entries: MutableMap<String, LinkedHashMap<String, String>> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, LinkedHashMap<String, String>>(16, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: Map.Entry<String, LinkedHashMap<String, String>>,
                ) = size > MAX_SESSIONS
            },
        )

    suspend fun getOrBuild(
        sessionId: String,
        inputs: SystemKeyInputs,
        build: suspend () -> String,
    ): String {
        val key = buildKey(inputs)
        synchronized(entries) { entries[sessionId]?.get(key)?.let { return it } }
        val text = build()
        // A concurrent build for the same inputs may have landed while
        // this one ran. First text wins, so every caller in the session
        // sends byte-identical system bytes instead of flip-flopping
        // between two snapshots of the same inputs.
        synchronized(entries) {
            val byKey = entries.getOrPut(sessionId) { LinkedHashMap() }
            byKey[key]?.let { return it }
            byKey[key] = text
            while (byKey.size > MAX_ENTRIES_PER_SESSION) {
                byKey.remove(byKey.keys.first())
            }
        }
        return text
    }

    fun invalidate(sessionId: String) {
        entries.remove(sessionId)
    }

    fun invalidateAll() = entries.clear()

    internal fun size(): Int = entries.size

    companion object {
        const val MAX_SESSIONS = 32
        const val MAX_ENTRIES_PER_SESSION = 8

        /** Length-prefixed fields, SHA-256: no delimiter collisions. */
        fun buildKey(inputs: SystemKeyInputs): String {
            val fields = listOf(
                inputs.isChat.toString(),
                inputs.cavemanInstalled.toString(), inputs.cavemanIntensity,
                inputs.cavemanWenyan.toString(), inputs.pinnedInstructions,
                // Count plus one length-prefixed field per name, sorted:
                // a comma join would alias ["a,b"] with ["a", "b"].
                inputs.enabledSkillNames.size.toString(),
                *inputs.enabledSkillNames.sorted().toTypedArray(),
                inputs.skillCatalogHash, inputs.projectConfigHash,
                inputs.repoMapEnabled.toString(), inputs.memoryAllowed.toString(),
                inputs.workspaceDisplayPath, inputs.searchDepth, inputs.imageFrequency,
                inputs.conversationHash, inputs.settingsHash,
                inputs.agentContextEnabled.toString(), inputs.worldBookSystemHash,
            )
            return sha256(fields.joinToString("") { "${it.length}:${it};" })
        }

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
