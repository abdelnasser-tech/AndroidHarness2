package com.androidharness.app.agent

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    /** Hash of exact inserted bodies (AGENTS/memory/repo/skills/routing). */
    val bodiesHash: String = "",
    /**
     * Version of the prompt-building code itself. Bump whenever the
     * frozen system text template changes, so an app update rebuilds
     * once instead of the persisted volatile deferral below serving
     * the previous build's bytes forever.
     */
    val templateVersion: String = "",
)

/**
 * Per-session frozen stable system prompt, byte-identical across executions
 * (new user turns) and tool rounds while [SystemKeyInputs] is unchanged.
 * This is the money path: provider prompt caches match from token zero, so
 * one changed byte early in the system prompt re-bills the whole history
 * behind it at uncached rates (measured 2.52% hit on request 1 of a turn
 * before this, 9,844 of 390,684 tokens).
 *
 * Multi-entry per session keyed by non-volatile input hash: toggling a
 * setting back and forth reuses the earlier snapshot instead of rebuilding
 * (and re-snapshotting AGENTS.md, memory and the repo map) each time, even
 * when volatile inputs moved while the other setting was active. When [dir]
 * is set, entries also persist on disk under a hash of the session id, so
 * the exact bytes survive process death and are reused whenever the key
 * inputs are unchanged. A real input change builds a new entry and keeps
 * the old one for a toggle back. Disk use is bounded by session count,
 * entries per session, entry size, and total bytes, evicting least
 * recently used entries first and never the entry just written.
 *
 * Call [invalidate] on session deletion only. Compaction must NOT
 * invalidate: it rewrites history, not system inputs, and rebuilding
 * would re-snapshot AGENTS.md, memory, and the repo map into different
 * system bytes, cold-missing the whole compacted prefix and re-routing
 * the Meta prefix-class key. [getOrBuild] rebuilds exactly when a
 * [SystemKeyInputs] field actually changes, which is the only rebuild
 * trigger compaction-era code needs.
 */
class FrozenSystemCache(
    private val dir: File? = null,
    private val maxSessions: Int = MAX_SESSIONS,
    // Disk session bound is deliberately far above the in-memory
    // bound: memory holds whole prompt texts, disk holds files under
    // the total-bytes cap. Sharing one bound meant a swarm of
    // subagent/side-chat sessions could session-evict a main chat's
    // last-used bytes (whole directory deleted) even with total
    // bytes to spare, forcing a restart rebuild of its prefix.
    private val maxDiskSessions: Int = MAX_DISK_SESSIONS,
    private val maxEntriesPerSession: Int = MAX_ENTRIES_PER_SESSION,
    private val maxEntryBytes: Long = MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
) {
    init {
        require(maxSessions > 0 && maxDiskSessions > 0 && maxEntriesPerSession > 0)
        require(maxEntryBytes > 0 && maxTotalBytes > 0)
    }

    private val lock = Any()

    // Last inputs/text actually served per session this process. A change
    // confined to volatile inputs (file bodies, worldbook system text,
    // skill catalog, project config, enabled skills, caveman install)
    // is deferred: serving pinned bytes keeps the
    // provider prefix and routing key stable mid-session, and the new
    // content still reaches the model through tail/harness-context
    // appends or the next process/session. Intentional inputs (settings,
    // conversation, pinned instructions, enabled skills) still rebuild.
    private data class Pinned(val inputs: SystemKeyInputs, val text: String, val key: String,
        // Inputs the served bytes were built from; null when restored
        // from disk/memory, where the volatile origin is unknown and a
        // fold mark must adopt rather than assume nothing is pending.
        val originInputs: SystemKeyInputs? = inputs)
    private val pinned = object : LinkedHashMap<String, Pinned>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pinned>) =
            size > maxSessions
    }

    // Fields whose non-volatile change forced the most recent rebuild
    // per session, for cache diagnostics: a cold request after restart
    // used to say only "system changed", never which input moved.
    // Cleared on the next serve-without-rebuild, so it attributes the
    // rebuild turn only. Names only, never values.
    private val rebuildFields = object : LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>) =
            size > maxSessions
    }

    /** Non-volatile fields that forced the latest rebuild, or null. */
    fun lastRebuildFields(sessionId: String): List<String>? =
        synchronized(lock) { rebuildFields[sessionId] }
    // Sessions whose history just rewrote at a compaction fold. The
    // fold is the cheap adoption point for deferred volatile/template
    // changes, mirroring tool-schema fold adoption: the prefix behind
    // system[0] is already cold and short (summary plus tail), so
    // rebuilding the frozen system at the fold (same round for an
    // automatic fold, next run after a manual one) re-bills only that
    // small prefix instead of letting the pending template piggyback
    // on a later incidental non-volatile rebuild at full warm size
    // (measured 303k tokens, 0% cached, on the first request after a
    // restart plus non-volatile change). Memory-only on purpose: if
    // the process dies before the next turn, deferral simply resumes
    // and the next fold marks again, which is the safe direction.
    private val foldAdoptionPending = mutableSetOf<String>()

    /**
     * Mark [sessionId] as just folded: the next [getOrBuild] adopts
     * pending volatile/template changes instead of deferring them.
     * No-op cost when nothing is pending (identical inputs serve the
     * pinned bytes and clear the mark without rebuilding).
     */
    fun markFoldAdoption(sessionId: String) {
        synchronized(lock) { foldAdoptionPending += sessionId }
    }

    private fun blankVolatile(inputs: SystemKeyInputs): SystemKeyInputs {
        val base = inputs.copy(
            bodiesHash = "",
            worldBookSystemHash = "",
            skillCatalogHash = "",
            // Project config is file-backed prompt and policy data.
            // Editing it while a chat is warm used to rebuild
            // system[0] and the Meta routing key on the next request.
            // Defer it like other file bodies; a new session picks it
            // up, and execution policy still reads current config.
            projectConfigHash = "",
            // Plugin and skill updates can move the enabled list or
            // caveman-installed flag while a chat is warm. Defer those
            // file-backed changes to a new session; execution gates
            // still read current state.
            enabledSkillNames = emptyList(),
            cavemanInstalled = false,
            // Template bumps ship with app updates, and deferring them
            // here is intentional: existing sessions keep exact bytes
            // and routing across update, so a long-lived chat can
            // serve an older build's template until a non-volatile
            // input changes, the session is deleted, or a new chat
            // starts (new chats and intentional rebuilds adopt the
            // new template immediately). That is the cache trade,
            // chosen deliberately: silently rebuilding system[0] on
            // update re-bills the whole warm prefix. A prompt fix
            // critical enough to break warm chats must therefore ship
            // with a non-volatile key change or an explicit
            // invalidation, never by relying on the template bump
            // alone; a compaction fold marks the session so the next
            // turn adopts the pending template while the post-fold
            // prefix is still short (markFoldAdoption), the same
            // adoption point pending tool schemas use.
            templateVersion = "",
        ).let { blanked ->
            // Intensity/wenyan only move bytes when caveman is
            // installed (CavemanPolicy.apply is a no-op otherwise),
            // so canonicalize them to the OFF state while
            // uninstalled: flipping style settings before installing
            // must not rebuild a warm prefix (and drag pending
            // volatile bodies in). "OFF" rather than "" keeps the
            // entry key of existing uninstalled-OFF sessions
            // unchanged across this narrowing. The install
            // transition itself defers via volatileOnlyChange and
            // the restart caveman-transition deferral below.
            if (inputs.cavemanInstalled) blanked else blanked.copy(
                cavemanIntensity = "OFF",
                cavemanWenyan = false,
            )
        }
        // Inputs that never enter this kind's system text must not
        // rebuild it. Chat text ignores caveman, pinned instructions,
        // skills, project config, repo map, and workspace path; its
        // personalization toggle already rides conversationHash
        // (RunSystemPrompt folds personalizationEnabled into it), so
        // memoryAllowed is a duplicate signal there. Code text
        // ignores search depth and image frequency, and never sees
        // the chat agent/instructions conversationHash hashes
        // (effectiveInstructions is empty for code; the agent prompt
        // is chat-only), so conversationHash must not rebuild code
        // either — its only code-relevant bit, personalization, is
        // memoryAllowed, which stays keyed for code.
        return if (inputs.isChat) base.copy(
            cavemanIntensity = "",
            cavemanWenyan = false,
            pinnedInstructions = "",
            repoMapEnabled = false,
            workspaceDisplayPath = "",
            memoryAllowed = false,
        ) else base.copy(
            searchDepth = "",
            imageFrequency = "",
            conversationHash = "",
        )
    }

    /** Non-volatile key under the pre-narrowing scope, accepted once. */
    private fun previousScopeKey(inputs: SystemKeyInputs): String {
        val narrowed = blankVolatile(inputs)
        return buildKey(
            if (inputs.isChat) narrowed.copy(memoryAllowed = inputs.memoryAllowed)
            else narrowed.copy(conversationHash = inputs.conversationHash),
        )
    }

    private fun volatileOnlyChange(a: SystemKeyInputs, b: SystemKeyInputs): Boolean {
        var blankedA = blankVolatile(a)
        var blankedB = blankVolatile(b)
        if (a.cavemanInstalled != b.cavemanInstalled) {
            // Install/uninstall is file/plugin state and defers like
            // the other volatile inputs: the style block adopts at
            // the next fold or intentional rebuild instead of
            // re-billing a warm prefix on install. Canonicalizing
            // intensity/wenyan while uninstalled (blankVolatile,
            // PrefixSettings.hashInput) would otherwise turn the
            // transition into a non-volatile settingsHash/intensity
            // change and rebuild. settingsHash is blanked only for
            // this transition, so a components toggle made in the
            // same interval defers with it; with install state
            // unchanged on both sides, settingsHash still rebuilds.
            blankedA = blankedA.copy(
                cavemanIntensity = "OFF", cavemanWenyan = false, settingsHash = "")
            blankedB = blankedB.copy(
                cavemanIntensity = "OFF", cavemanWenyan = false, settingsHash = "")
        }
        return blankedA == blankedB
    }

    /** Key with volatile inputs blanked: equality means deferral applies. */
    private fun nonVolatileKey(inputs: SystemKeyInputs): String =
        buildKey(blankVolatile(inputs))

    /**
     * Per-field hashes of every input (non-volatile fields blanked
     * for kind-irrelevance exactly as the entry key sees them,
     * volatile fields raw). Persisted in the last-used record so a
     * rebuild after process death can name the fields that moved,
     * including volatile ones adopted at a fold: hashing only
     * non-volatile fields made a fold adoption that added a whole
     * system section (5->6 on device) diff to empty and report
     * systemKeyChanged=unknownLegacy. Hashes only: raw values
     * (pinned instructions, workspace path) never reach disk.
     */
    private fun fieldHashes(inputs: SystemKeyInputs): Map<String, String> {
        val b = blankVolatile(inputs)
        val fields = linkedMapOf(
            "isChat" to b.isChat.toString(),
            "cavemanIntensity" to b.cavemanIntensity,
            "cavemanWenyan" to b.cavemanWenyan.toString(),
            "pinnedInstructions" to b.pinnedInstructions,
            "repoMapEnabled" to b.repoMapEnabled.toString(),
            "memoryAllowed" to b.memoryAllowed.toString(),
            "workspaceDisplayPath" to b.workspaceDisplayPath,
            "searchDepth" to b.searchDepth,
            "imageFrequency" to b.imageFrequency,
            "conversationHash" to b.conversationHash,
            "settingsHash" to b.settingsHash,
            "agentContextEnabled" to b.agentContextEnabled.toString(),
            // Raw install state (blanked out of the entry key): the
            // restart deferral needs it to tell an install/uninstall
            // transition, which defers, from a style toggle while
            // installed, which rebuilds.
            "cavemanInstalled" to inputs.cavemanInstalled.toString(),
            // Volatile fields, raw: deferred while pinned, adopted
            // at a fold or an intentional rebuild. Attribution must
            // name them or that adoption reads as unknownLegacy.
            "enabledSkillNames" to inputs.enabledSkillNames.sorted()
                .joinToString("\u0000"),
            "skillCatalogHash" to inputs.skillCatalogHash,
            "projectConfigHash" to inputs.projectConfigHash,
            "worldBookSystemHash" to inputs.worldBookSystemHash,
            "bodiesHash" to inputs.bodiesHash,
            "templateVersion" to inputs.templateVersion,
        )
        return fields.mapValues { (name, value) ->
            sha256("$name=${value.length}:$value").take(16)
        }
    }

    private fun changedFields(
        previous: Map<String, String>?,
        inputs: SystemKeyInputs,
        emptyFallback: String = "entryMissing",
    ): List<String> {
        if (previous == null) return listOf("unknownLegacy")
        val current = fieldHashes(inputs)
        return current.keys.filter {
            // Absence in an older record is not a change: fields
            // hashed by later builds (cavemanInstalled, then the
            // volatile set) have no stored value to compare.
            it in previous && previous[it] != current[it]
        }.ifEmpty {
            // Identical inputs yet rebuilding: the snapshot entry
            // itself was missing (evicted, corrupt, oversized
            // memory-only), or a fold adopted bytes whose origin
            // predates origin tracking. Name that, never
            // unknownLegacy, which is reserved for records with
            // no field hashes at all.
            listOf(emptyFallback)
        }
    }

    /**
     * True when the only fields that moved since [previous] was
     * served are the caveman install transition and the style fields
     * it canonicalizes. Installing or uninstalling while the process
     * was dead defers exactly like installing mid-process
     * ([volatileOnlyChange]): serve the last-used bytes and adopt
     * the style block at the next fold or intentional rebuild. A
     * style toggle while installed on both sides is intentional and
     * rebuilds. Legacy records without the cavemanInstalled hash
     * (written before uninstalled style canonicalization) also
     * defer: their stored key was computed from raw uninstalled
     * intensity, and the first serve after update rewrites the
     * record with the install hash, closing the window.
     */
    private fun cavemanTransitionOnly(
        previous: LastUsed,
        inputs: SystemKeyInputs,
    ): Boolean {
        val previousHashes = previous.fieldHashes ?: return false
        val current = fieldHashes(inputs)
        // Volatile moves ride along with any transition and must
        // not veto the deferral; only non-volatile names decide.
        val changed = current.keys.filter {
            it !in VOLATILE_FIELDS && previousHashes[it] != current[it]
        }.toSet()
        if (changed.isEmpty()) return false
        if (!changed.all { it in CAVEMAN_TRANSITION_FIELDS }) return false
        return "cavemanInstalled" in changed || "cavemanInstalled" !in previousHashes
    }

    /** Pre-4.1-62 non-volatile key, accepted once after update. */
    private fun legacyNonVolatileKey(inputs: SystemKeyInputs): String = buildKey(
        inputs.copy(bodiesHash = "", worldBookSystemHash = "", skillCatalogHash = ""))

    // Access-ordered so the eldest session is the least recently used.
    private val entries = object : LinkedHashMap<String, LinkedHashMap<String, String>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, LinkedHashMap<String, String>>,
        ) = size > maxSessions
    }

    // Bumped on invalidate so a build that was in flight across a session
    // deletion cannot resurrect the deleted snapshot in memory or on disk.
    private var globalGeneration = 0L
    private val generations = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) = size > 256
    }

    private fun generation(sessionId: String): Pair<Long, Long> =
        synchronized(lock) { globalGeneration to (generations[sessionId] ?: 0L) }

    private fun generationCurrent(sessionId: String, expected: Pair<Long, Long>): Boolean =
        generation(sessionId) == expected

    suspend fun getOrBuild(
        sessionId: String,
        inputs: SystemKeyInputs,
        build: suspend () -> String,
    ): String {
        // Fold adoption: pending volatile/template diffs adopt on
        // this first post-fold build. Identical inputs have nothing
        // to adopt, so the mark clears and pinned bytes serve.
        val adopting = synchronized(lock) {
            val pending = sessionId in foldAdoptionPending
            val pinnedOrigin = pinned[sessionId]?.originInputs
            when {
                !pending -> false
                pinnedOrigin == inputs -> {
                    foldAdoptionPending -= sessionId
                    false
                }
                else -> true
            }
        }
        val pinnedHit = if (adopting) null else synchronized(lock) {
            pinned[sessionId]?.takeIf { volatileOnlyChange(it.inputs, inputs) }
        }
        if (pinnedHit != null) {
            synchronized(lock) {
                rebuildFields.remove(sessionId)
                // Advance the pinned baseline to the inputs just
                // served (origin preserved for fold adoption):
                // after a caveman install deferral, a later style
                // toggle must compare installed-vs-installed and
                // rebuild, not defer again against pre-install
                // inputs.
                pinned[sessionId] = pinnedHit.copy(inputs = inputs)
            }
            if (dir != null) withContext(Dispatchers.IO) {
                // Refresh last-used on every serve path so a deferral
                // hit migrates the record and prune protection follows
                // the bytes actually served.
                writeLastUsed(sessionId, pinnedHit.key, inputs,
                    originInputs = pinnedHit.originInputs)
            }
            return pinnedHit.text
        }
        // Canonical entry key excludes volatile inputs: they are deferred
        // while pinned, so an entry differing only in volatile inputs is
        // the same snapshot. Keying entries by the full input hash made
        // toggle-back miss whenever bodies/worldbook/etc. had moved while
        // the other setting was active, rebuilding (and re-billing) bytes
        // that were already frozen. Entries persisted under the old full
        // key are still read once and migrated to the canonical key.
        val previousPinned = synchronized(lock) { pinned[sessionId]?.inputs }
        // Bytes last served, for append-only section ordering on
        // rebuild (see appendOnlySections). Disk fills this in after
        // a restart when no pinned entry survived.
        var previousText = synchronized(lock) { pinned[sessionId]?.text }
        // Attribution compares against the inputs the served bytes
        // were built from, not the latest served inputs: pinnedHit
        // advances inputs on every deferral, so comparing there
        // erased exactly the volatile diff a fold then adopted.
        val previousOrigin = synchronized(lock) { pinned[sessionId]?.originInputs }
        val key = nonVolatileKey(inputs)
        val legacyKey = buildKey(inputs)
        val expectedGeneration = generation(sessionId)
        var legacyMemoryHit = false
        var memoryOrigin: SystemKeyInputs? = null
        val memoryHit = if (adopting) null else synchronized(lock) {
            val byKey = entries[sessionId]
            (byKey?.get(key) ?: byKey?.get(legacyKey)?.also {
                legacyMemoryHit = true
                byKey.remove(legacyKey)
                byKey[key] = it
            })?.also {
                val origin = pinned[sessionId]?.takeIf { p -> p.key == key }?.originInputs
                memoryOrigin = origin
                pinned[sessionId] = Pinned(inputs, it, key, origin)
            }
        }
        if (memoryHit != null) {
            synchronized(lock) { rebuildFields.remove(sessionId) }
            if (dir != null) withContext(Dispatchers.IO) {
                if (legacyMemoryHit) {
                    writeDisk(sessionId, key, memoryHit, expectedGeneration)
                }
                writeLastUsed(sessionId, key, inputs, originInputs = memoryOrigin)
            }
            return memoryHit
        }

        val root = dir
        // Fold adoption after restart: pinned origin is memory-only,
        // so read the persisted origin hashes for attribution even
        // though adoption must not serve the disk bytes. The disk
        // bytes still seed append-only section ordering: a cold
        // return is exactly when adoption runs, and without the
        // last-served text a section the builder now prepends (or
        // an order accumulated by earlier appends) diverges at
        // system[0] instead of appending past the previous bytes.
        var adoptingOriginHashes: Map<String, String>? = null
        if (root != null && adopting) {
            adoptingOriginHashes = withContext(Dispatchers.IO) {
                val prev = readLastUsed(sessionDir(root, sessionId), inputs.isChat)
                if (prev != null && prev.kind == inputs.isChat && previousText == null) {
                    previousText = readDisk(sessionId, prev.key)
                }
                prev?.let { it.originFieldHashes ?: it.fieldHashes }
            }
        }
        var previousFieldHashes: Map<String, String>? = null
        var previousOriginHashes: Map<String, String>? = null
        var hadPreviousRecord = false
        var hadDiskEntry = false
        if (root != null && !adopting) {
            val fromDisk = withContext(Dispatchers.IO) {
                val previousRecord = readLastUsed(sessionDir(root, sessionId), inputs.isChat)
                previousRecord?.let { prev ->
                    hadPreviousRecord = true
                    previousFieldHashes = prev.fieldHashes
                    if (prev.kind == inputs.isChat && previousText == null) {
                        previousText = readDisk(sessionId, prev.key)
                    }
                    previousOriginHashes = prev.originFieldHashes
                }
                hadDiskEntry = entryFiles(sessionDir(root, sessionId)).isNotEmpty()
                // Caveman install/uninstall while away defers to the
                // last-used bytes even when an exact entry for the
                // new key survives from before the transition (e.g.
                // the pre-install snapshot): serving that entry
                // would change system[0] against the warm prefix,
                // which is what deferral exists to avoid. Adoption
                // happens at the next fold or intentional rebuild,
                // same as the in-process transition.
                val transition = previousRecord?.takeIf {
                    it.kind == inputs.isChat && it.key != key &&
                        cavemanTransitionOnly(it, inputs)
                }
                val transitionText = transition?.let { readDisk(sessionId, it.key) }
                if (transition != null && transitionText != null) {
                    writeDisk(sessionId, key, transitionText, expectedGeneration)
                    if (entryFile(root, sessionId, key).isFile) {
                        entryFile(root, sessionId, transition.key).delete()
                    }
                    writeLastUsed(sessionId, key, inputs)
                    return@withContext transitionText
                }
                val exact = readDisk(sessionId, key)
                val legacy = if (exact == null && legacyKey != key) {
                    readDisk(sessionId, legacyKey)
                } else {
                    null
                }
                val direct = exact ?: legacy
                if (direct != null) {
                    if (legacy != null) {
                        writeDisk(sessionId, key, direct, expectedGeneration)
                        if (entryFile(root, sessionId, key).isFile) {
                            entryFile(root, sessionId, legacyKey).delete()
                        }
                    }
                    writeLastUsed(sessionId, key, inputs)
                    direct
                } else {
                    // Restart deferral: the pinned map is memory-only, so
                    // without this a volatile-only change while away
                    // (repo map transiently empty, guide skill not yet
                    // loaded, AGENTS edited) rebuilt the head on the
                    // first request after restart, dropping a whole
                    // system section (6->5 on device) and re-billing a
                    // 350k-token prefix. When the last-used entry's
                    // non-volatile key matches, serve its exact bytes;
                    // intentional changes still rebuild.
                    val session = sessionDir(root, sessionId)
                    val lastUsed = readLastUsed(session, inputs.isChat)
                    val thisKind = lastUsed?.takeIf { it.kind == inputs.isChat }
                    // Entry known to belong to the other kind (legacy
                    // single record, or the other kind's own record):
                    // never a deferral candidate for this kind.
                    val otherKindKey = listOf(lastUsed, readLastUsed(session, !inputs.isChat))
                        .firstOrNull { it != null && it.kind != inputs.isChat }?.key
                    val deferralKey = when {
                        thisKind != null && (thisKind.nonVolatileKey == null ||
                            thisKind.nonVolatileKey == key ||
                            thisKind.nonVolatileKey == previousScopeKey(inputs) ||
                            thisKind.nonVolatileKey == legacyNonVolatileKey(inputs)) ->
                            thisKind.key
                        // Caveman installed/uninstalled while away:
                        // defer like the in-process transition
                        // instead of rebuilding the warm head.
                        thisKind != null && cavemanTransitionOnly(thisKind, inputs) ->
                            thisKind.key
                        // No record identifies this kind's last-used entry:
                        // legacy sessions predating last-used records, a
                        // lost/corrupt record, or a legacy record naming
                        // only the other kind. A sole surviving entry
                        // (excluding the other kind's) is then the bytes
                        // last served, exactly as latestPersisted already
                        // assumes; without this, a volatile-only change
                        // after restart rebuilt over a legacy full-key
                        // entry sitting on disk. A record for this kind
                        // with a mismatched non-volatile key (intentional
                        // change) or an evicted entry never falls back:
                        // the sole survivor could be a toggle-back entry
                        // for different settings.
                        thisKind == null -> entryFiles(session)
                            .filter { it.name != "$otherKindKey.frozen" }
                            .singleOrNull()?.name?.removeSuffix(".frozen")
                        else -> null
                    }
                    deferralKey?.let { deferKey ->
                        readDisk(sessionId, deferKey)?.also { text ->
                            // Migrate the deferral hit to the canonical
                            // key so a later toggle-back finds it even
                            // after last-used moves to another setting.
                            if (deferKey != key) {
                                writeDisk(sessionId, key, text, expectedGeneration)
                                if (entryFile(root, sessionId, key).isFile) {
                                    entryFile(root, sessionId, deferKey).delete()
                                }
                            }
                            writeLastUsed(sessionId, key, inputs)
                        }
                    }
                }
            }
            if (fromDisk != null && generationCurrent(sessionId, expectedGeneration)) {
                synchronized(lock) { rebuildFields.remove(sessionId) }
                synchronized(lock) {
                    val byKey = entries.getOrPut(sessionId) { LinkedHashMap() }
                    byKey[key]?.let { return it }
                    byKey[key] = fromDisk
                    trimToSessionCap(byKey)
                    pinned[sessionId] = Pinned(inputs, fromDisk, key, originInputs = null)
                }
                return fromDisk
            }
        }

        val originHashes = previousOrigin?.let { fieldHashes(it) }
            ?: adoptingOriginHashes
            ?: previousOriginHashes ?: previousFieldHashes
        val rebuildReason = when {
            adopting && originHashes == null -> listOf("foldAdoption")
            originHashes != null -> changedFields(
                originHashes, inputs,
                emptyFallback = if (adopting) "foldAdoption" else "entryMissing")
            hadPreviousRecord -> listOf("unknownLegacy")
            // A snapshot entry existed but no record named it and
            // none matched: not an initial build.
            hadDiskEntry -> listOf("entryMissing")
            previousPinned != null ->
                changedFields(fieldHashes(previousPinned), inputs)
            else -> listOf("initial")
        }
        synchronized(lock) { rebuildFields[sessionId] = rebuildReason }
        val built = build()
        val text = previousText?.let { appendOnlySections(it, built) } ?: built
        // A concurrent build for the same inputs may have landed while
        // this one ran. First text wins, so every caller in the session
        // sends byte-identical system bytes instead of flip-flopping
        // between two snapshots of the same inputs.
        val winner = synchronized(lock) {
            if (!generationCurrentLocked(sessionId, expectedGeneration)) return@synchronized null
            val byKey = entries.getOrPut(sessionId) { LinkedHashMap() }
            // Adoption replaces the deferred bytes under the same
            // non-volatile key; first-text-wins only guards the
            // ordinary concurrent-build race.
            if (!adopting) byKey[key]?.let { return@synchronized it }
            byKey[key] = text
            trimToSessionCap(byKey)
            if (adopting) foldAdoptionPending -= sessionId
            text
        } ?: return text.also { synchronized(lock) { pinned[sessionId] = Pinned(inputs, it, key) } }
        if (winner === text && dir != null) {
            withContext(Dispatchers.IO) {
                writeDisk(sessionId, key, text, expectedGeneration)
                if (generationCurrent(sessionId, expectedGeneration)) {
                    writeLastUsed(sessionId, key, inputs, originInputs = inputs)
                }
            }
        }
        synchronized(lock) { pinned[sessionId] = Pinned(inputs, winner, key) }
        return winner
    }

    /**
     * Most recently used persisted system prompt for [sessionId], or null
     * when none survived. Used to reconstruct a warm compaction or
     * keepalive prefix after process death, when the in-memory side
     * context is gone but the frozen bytes are on disk. When the
     * last-used record names the other kind (chat vs code), returns null
     * instead of replaying the wrong system prompt. Legacy entries with
     * no last-used record fall back to the newest entry by mtime.
     */
    suspend fun latestPersisted(sessionId: String, isChat: Boolean): String? {
        val root = dir ?: return synchronized(lock) {
            entries[sessionId]?.values?.lastOrNull()
        }
        return withContext(Dispatchers.IO) {
            val session = sessionDir(root, sessionId)
            val lastUsed = readLastUsed(session, isChat)
            if (lastUsed != null) {
                if (lastUsed.kind != isChat) return@withContext null
                readDisk(sessionId, lastUsed.key)?.let { return@withContext it }
                // Last-used entry evicted by bounds; fall through to the
                // newest surviving entry instead of giving up.
            } else if (readLastUsed(session, !isChat) != null) {
                // Only the other kind was ever served here. Refuse
                // instead of falling back to a wrong-kind entry.
                return@withContext null
            }
            entryFiles(session).maxByOrNull { it.lastModified() }
                ?.let { readDiskFile(it) }
        }
    }

    /**
     * Persisted system prompt whose SHA-256 is [hash], or null. Keepalive
     * records the hash at schedule time and verifies reconstruction
     * against it before pinging, so a rebuilt or wrong-kind prompt stops
     * the ping instead of billing a cold call.
     */
    suspend fun persistedByHash(sessionId: String, hash: String): String? {
        synchronized(lock) {
            entries[sessionId]?.values?.firstOrNull { sha256(it) == hash }?.let { return it }
        }
        val root = dir ?: return null
        return withContext(Dispatchers.IO) {
            entryFiles(sessionDir(root, sessionId))
                .firstNotNullOfOrNull { file ->
                    readDiskFile(file)?.takeIf { sha256(it) == hash }
                }
        }
    }

    /**
     * Persisted system prompt whose SHA-256 starts with [hashPrefix].
     * Cache snapshots store a 16-hex system hash; warm compaction
     * uses it to recover the exact last sent frozen bytes even after
     * prepareRun rebuilt and repointed last-used for the current run.
     */
    suspend fun persistedByHashPrefix(sessionId: String, hashPrefix: String): String? {
        if (!hashPrefix.matches(Regex("[0-9a-f]{16,64}"))) return null
        synchronized(lock) {
            entries[sessionId]?.values?.firstOrNull { sha256(it).startsWith(hashPrefix) }
                ?.let { return it }
            pinned[sessionId]?.text?.takeIf { sha256(it).startsWith(hashPrefix) }
                ?.let { return it }
        }
        val root = dir ?: return null
        return withContext(Dispatchers.IO) {
            entryFiles(sessionDir(root, sessionId))
                .firstNotNullOfOrNull { file ->
                    readDiskFile(file)?.takeIf { sha256(it).startsWith(hashPrefix) }
                }
        }
    }

    private fun generationCurrentLocked(sessionId: String, expected: Pair<Long, Long>): Boolean =
        globalGeneration == expected.first && (generations[sessionId] ?: 0L) == expected.second

    // First-served text per session and pin key (always-active ephemeral
    // worldbook insertions). Those insertions sit at a fixed anchor
    // inside history, so a heading rename or content edit changing
    // their bytes rewrites the sent prefix from the anchor on. Pinning
    // first-served bytes gives them the same deferral the frozen
    // system prompt gets from volatile-input blanking: existing chats
    // keep exact bytes, new chats pin the current text. A changed pin
    // key (different entry set, target, or depth) is a different
    // insertion and pins fresh.
    private val pins = object :
        LinkedHashMap<String, LinkedHashMap<String, String>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, LinkedHashMap<String, String>>,
        ) = size > maxSessions
    }

    private fun pinFile(root: File, sessionId: String, key: String): File =
        File(sessionDir(root, sessionId), "pin-${sha256(key)}.frozen")

    /**
     * First text served for [key] in [sessionId] wins, in memory and
     * (when [dir] is set) on disk across process death, so a rename
     * landing while a chat is warm never changes bytes already sent
     * at a history anchor. Session deletion ([invalidate]) drops pins
     * with the rest of the session snapshots.
     */
    /** Read a pin without writing; null when absent. Empty is valid. */
    suspend fun peekPin(sessionId: String, key: String): String? {
        synchronized(lock) { pins[sessionId]?.get(key)?.let { return it } }
        val root = dir ?: return null
        return withContext(Dispatchers.IO) {
            readDiskFile(pinFile(root, sessionId, key))
        }?.also { fromDisk ->
            synchronized(lock) {
                val byKey = pins.getOrPut(sessionId) { LinkedHashMap() }
                if (key !in byKey) {
                    byKey[key] = fromDisk
                    trimToSessionCap(byKey, pinCap = true)
                }
            }
        }
    }

    suspend fun pinText(sessionId: String, key: String, text: String): String {
        synchronized(lock) { pins[sessionId]?.get(key)?.let { return it } }
        val root = dir
        if (root != null) {
            val fromDisk = withContext(Dispatchers.IO) {
                readDiskFile(pinFile(root, sessionId, key))
            }
            if (fromDisk != null) {
                synchronized(lock) {
                    val byKey = pins.getOrPut(sessionId) { LinkedHashMap() }
                    byKey[key]?.let { return it }
                    byKey[key] = fromDisk
                    trimToSessionCap(byKey, pinCap = true)
                }
                return fromDisk
            }
        }
        val winner = synchronized(lock) {
            val byKey = pins.getOrPut(sessionId) { LinkedHashMap() }
            byKey[key]?.let { return@synchronized it }
            byKey[key] = text
            trimToSessionCap(byKey, pinCap = true)
            text
        }
        if (winner === text && root != null &&
            text.toByteArray(Charsets.UTF_8).size.toLong() <= maxEntryBytes
        ) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val session = sessionDir(root, sessionId)
                    session.mkdirs()
                    val target = pinFile(root, sessionId, key)
                    if (!target.isFile) {
                        val payload = text.toByteArray(Charsets.UTF_8)
                        val tmp = File(session, "${target.name}.tmp-${System.nanoTime()}")
                        try {
                            FileOutputStream(tmp).use { out ->
                                out.write(
                                    "$FORMAT ${payload.size} ${sha256(payload)}\n"
                                        .toByteArray(Charsets.US_ASCII))
                                out.write(payload)
                                out.flush()
                                out.fd.sync()
                            }
                            if (!tmp.renameTo(target)) tmp.delete()
                        } finally {
                            tmp.delete()
                        }
                    }
                    // Pins count toward the total-bytes bound (see
                    // pruneDisk); writing one is a prune trigger,
                    // like writing an entry.
                    synchronized(lock) { pruneDisk(root, keep = target) }
                }
            }
        }
        return winner
    }

    private fun trimToSessionCap(
        byKey: LinkedHashMap<String, String>,
        pinCap: Boolean = false,
    ) {
        val cap = if (pinCap) maxOf(64, maxEntriesPerSession)
            else maxEntriesPerSession
        while (byKey.size > cap) {
            // The worldbook baseline manifest must never be evicted:
            // losing it re-baselines the current set mid-chat.
            val victim = byKey.keys.firstOrNull { it != "wb-baseline|v1" }
                ?: break
            byKey.remove(victim)
        }
    }

    /** Session deletion only. Drops memory and disk entries for [sessionId]. */
    fun invalidate(sessionId: String) {
        synchronized(lock) {
            entries.remove(sessionId)
            pinned.remove(sessionId)
            rebuildFields.remove(sessionId)
            pins.remove(sessionId)
            foldAdoptionPending.remove(sessionId)
            generations[sessionId] = (generations[sessionId] ?: 0L) + 1
        }
        dir?.let { runCatching { sessionDir(it, sessionId).deleteRecursively() } }
    }

    /** Clone all entries to a fresh session id (fork/copy). Never overwrites. */
    fun copySession(fromId: String, toId: String): Boolean {
        synchronized(lock) {
            if (entries.containsKey(toId)) return false
            entries[fromId]?.let { entries[toId] = LinkedHashMap(it) }
            pins[fromId]?.let { pins[toId] = LinkedHashMap(it) }
        }
        val root = dir ?: return entries.containsKey(toId)
        return runCatching {
            val from = sessionDir(root, fromId)
            val to = sessionDir(root, toId)
            if (!from.isDirectory || to.exists()) return@runCatching entries.containsKey(toId)
            to.mkdirs()
            var copied = false
            from.listFiles()?.filter { ENTRY_NAME.matches(it.name) ||
                it.name.startsWith("last-used") || it.name.startsWith("pin-") }
                ?.forEach { src ->
                    val dst = File(to, src.name)
                    if (!dst.exists()) { src.copyTo(dst); copied = true }
                }
            if (!copied) to.delete()
            copied || entries.containsKey(toId)
        }.getOrDefault(false)
    }

    fun invalidateAll() {
        synchronized(lock) {
            entries.clear()
            pinned.clear()
            rebuildFields.clear()
            pins.clear()
            foldAdoptionPending.clear()
            generations.clear()
            globalGeneration++
        }
        dir?.let { root -> runCatching { root.listFiles()?.forEach { it.deleteRecursively() } } }
    }

    internal fun size(): Int = synchronized(lock) { entries.size }

    internal fun diskEntryCount(): Int {
        val root = dir ?: return 0
        return sessionDirs(root).sumOf { session ->
            session.listFiles()?.count { ENTRY_NAME.matches(it.name) } ?: 0
        }
    }

    private fun sessionDir(root: File, sessionId: String): File = File(root, sha256(sessionId))

    private fun entryFile(root: File, sessionId: String, key: String): File =
        File(sessionDir(root, sessionId), "$key.frozen")

    /**
     * File format version 1: one header line, then the exact UTF-8 payload.
     * The header carries payload length and SHA-256 so a torn or corrupt
     * entry is detected and rebuilt instead of being reused as wrong bytes.
     */
    private fun readDisk(sessionId: String, key: String): String? {
        val root = dir ?: return null
        return readDiskFile(entryFile(root, sessionId, key))
    }

    private fun readDiskFile(file: File): String? {
        return runCatching {
            if (!file.isFile) return null
            if (file.length() > maxEntryBytes + HEADER_SLACK_BYTES) {
                file.delete()
                return null
            }
            val bytes = file.readBytes()
            val newline = bytes.indexOf('\n'.code.toByte())
            if (newline < 0 || newline > HEADER_SLACK_BYTES) {
                file.delete()
                return null
            }
            val header = String(bytes, 0, newline, Charsets.US_ASCII).split(' ')
            val payload = bytes.copyOfRange(newline + 1, bytes.size)
            val valid = header.size == 3 && header[0] == FORMAT &&
                header[1].toLongOrNull() == payload.size.toLong() &&
                header[2] == sha256(payload)
            if (!valid) {
                file.delete()
                return null
            }
            file.setLastModified(System.currentTimeMillis())
            String(payload, Charsets.UTF_8)
        }.getOrNull()
    }

    private data class LastUsed(
        val key: String,
        val kind: Boolean,
        val nonVolatileKey: String?,
        val fieldHashes: Map<String, String>? = null,
        // Hashes of the inputs the named bytes were built from.
        // fieldHashes tracks latest served inputs (caveman
        // transition detection); origin survives deferral serves
        // so a later fold adoption can name what it adopted.
        val originFieldHashes: Map<String, String>? = null,
    )

    private fun lastUsedName(isChat: Boolean): String =
        if (isChat) "last-used-chat.txt" else "last-used-code.txt"

    /** Last-used entry key, kind, and non-volatile key (v2 records). */
    private fun readLastUsed(session: File, isChat: Boolean? = null): LastUsed? {
        // First parseable candidate wins: a torn/corrupt kind-specific
        // record must not shadow a valid legacy record behind it.
        val candidates = listOfNotNull(
            isChat?.let { File(session, lastUsedName(it)) },
            File(session, LAST_USED_NAME),
        ).filter { it.isFile }
        for (file in candidates) {
            val parsed = runCatching {
                val parts = file.readText(Charsets.US_ASCII).trim().split(' ')
                if (parts.size !in 2..5 || !parts[0].matches(Regex("[0-9a-f]{64}"))) {
                    return@runCatching null
                }
                val kind = when (parts[1]) {
                    "chat" -> true
                    "code" -> false
                    else -> return@runCatching null
                }
                val nonVolatile = parts.getOrNull(2)
                    ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                if (parts.size >= 3 && nonVolatile == null) return@runCatching null
                fun parseFields(token: String, prefix: String): Map<String, String>? {
                    if (!token.startsWith(prefix)) return null
                    val parsed = token.removePrefix(prefix).split(',')
                        .mapNotNull { pair ->
                            val name = pair.substringBefore('=', "")
                            val hash = pair.substringAfter('=', "")
                            if (name.matches(Regex("[a-zA-Z]{1,32}")) &&
                                hash.matches(Regex("[0-9a-f]{16}"))
                            ) name to hash else null
                        }.toMap()
                    return parsed.takeIf { it.isNotEmpty() }
                }
                val fieldHashes = parts.getOrNull(3)?.let { token ->
                    parseFields(token, "fields:") ?: return@runCatching null
                }
                val originHashes = parts.getOrNull(4)?.let { token ->
                    parseFields(token, "origin:") ?: return@runCatching null
                }
                LastUsed(parts[0], kind, nonVolatile, fieldHashes, originHashes)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun writeLastUsed(
        sessionId: String,
        key: String,
        inputs: SystemKeyInputs,
        // Inputs the served bytes were built from; null preserves
        // the existing record's origin (disk/memory serves whose
        // origin this process never knew).
        originInputs: SystemKeyInputs? = null,
    ) {
        val root = dir ?: return
        runCatching {
            val session = sessionDir(root, sessionId)
            // Oversized entries stay memory-only; never point last-used
            // at a file that does not exist.
            val entry = entryFile(root, sessionId, key)
            if (!entry.isFile) return
            // Serving is use: pinned/memory hits never rewrite the
            // entry, so without this its mtime stays at first write
            // and prune ranks a chat served all day as ancient once
            // the process (and its active-session protection) dies.
            entry.setLastModified(System.currentTimeMillis())
            session.mkdirs()
            val target = File(session, lastUsedName(inputs.isChat))
            val tmp = File(session, "${target.name}.tmp-${System.nanoTime()}")
            try {
                val fields = fieldHashes(inputs).entries
                    .joinToString(",") { "${it.key}=${it.value}" }
                val origin = originInputs?.let { fieldHashes(it) }
                    ?: readLastUsed(session, inputs.isChat)
                        ?.let { it.originFieldHashes ?: it.fieldHashes }
                    ?: fieldHashes(inputs)
                val originToken = origin.entries
                    .joinToString(",") { "${it.key}=${it.value}" }
                tmp.writeText(
                    "$key ${if (inputs.isChat) "chat" else "code"} " +
                        "${nonVolatileKey(inputs)} fields:$fields origin:$originToken\n",
                    Charsets.US_ASCII)
                if (!tmp.renameTo(target)) {
                    target.delete()
                    tmp.renameTo(target)
                }
            } finally {
                tmp.delete()
            }
        }
    }

    private fun writeDisk(
        sessionId: String,
        key: String,
        text: String,
        expectedGeneration: Pair<Long, Long>,
    ) {
        val root = dir ?: return
        val payload = text.toByteArray(Charsets.UTF_8)
        // Oversized snapshots stay memory-only rather than breaking the
        // disk bound; they rebuild once after process death.
        if (payload.size.toLong() > maxEntryBytes) return
        runCatching {
            val session = sessionDir(root, sessionId)
            session.mkdirs()
            val target = entryFile(root, sessionId, key)
            val tmp = File(session, "$key.tmp-${System.nanoTime()}")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write("$FORMAT ${payload.size} ${sha256(payload)}\n".toByteArray(Charsets.US_ASCII))
                    out.write(payload)
                    out.flush()
                    out.fd.sync()
                }
                synchronized(lock) {
                    if (!generationCurrentLocked(sessionId, expectedGeneration)) {
                        tmp.delete()
                        return@runCatching
                    }
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        check(tmp.renameTo(target)) { "frozen system rename failed" }
                    }
                    target.setLastModified(System.currentTimeMillis())
                    pruneDisk(root, keep = target)
                }
            } finally {
                tmp.delete()
            }
        }
    }

    private fun sessionDirs(root: File): List<File> =
        root.listFiles()?.filter { it.isDirectory && SESSION_DIR_NAME.matches(it.name) }.orEmpty()

    private fun entryFiles(session: File): List<File> =
        session.listFiles()?.filter { it.isFile && ENTRY_NAME.matches(it.name) }.orEmpty()

    /**
     * Bounded eviction. Caller holds [lock]. [keep] is never evicted.
     *
     * Protection ranking, strongest first: [keep], then the last-used
     * entry of every session active in this process (pinned, in-memory
     * entries, or pins), then any session's last-used entry, then
     * everything else by least-recent use. The global session/byte
     * loops used to protect only [keep], so writing one chat could
     * evict an older active chat's last-used bytes and force its next
     * request to rebuild (and possibly diverge from) the prefix the
     * provider cached. Bounds stay hard: when only protected entries
     * remain and a bound is still exceeded, the oldest protected
     * entry goes, because unbounded disk is worse than one rebuild.
     */
    private fun pruneDisk(root: File, keep: File) {
        val activeSessionDirs = (pinned.keys + entries.keys + pins.keys)
            .map { sessionDir(root, it).absolutePath }.toSet()
        fun lastUsedRecords(session: File): List<Pair<File, File>> =
            listOf(true, false).mapNotNull { kind ->
                readLastUsed(session, kind)?.let {
                    File(session, "${it.key}.frozen") to File(session, lastUsedName(kind))
                }
            }
        val records = sessionDirs(root).flatMap { lastUsedRecords(it) }
        val allLastUsed = records.map { it.first.absolutePath }.toSet()
        val activeLastUsed = records
            .filter { it.first.parentFile.absolutePath in activeSessionDirs }
            .map { it.first.absolutePath }.toSet()
        // Recency is when bytes were last served, not first written:
        // the last-used record is rewritten on every serve path, so
        // its mtime is authoritative even for entries written long
        // ago and served from memory since.
        val recordMtime = records.associate { it.first.absolutePath to it.second.lastModified() }
        fun recency(file: File): Long =
            maxOf(file.lastModified(), recordMtime[file.absolutePath] ?: 0L)
        fun protectionRank(file: File): Int = when {
            file.absolutePath == keep.absolutePath -> 3
            file.absolutePath in activeLastUsed -> 2
            file.absolutePath in allLastUsed -> 1
            else -> 0
        }
        fun pinFiles(session: File): List<File> =
            session.listFiles()?.filter { it.isFile && it.name.startsWith("pin-") &&
                it.name.endsWith(".frozen") }.orEmpty()
        // Stale temp files from a process death mid-write.
        sessionDirs(root).forEach { session ->
            session.listFiles()?.filter { it.name.contains(".tmp-") }?.forEach { it.delete() }
        }
        // Entries per session, least protected / least recently used first.
        sessionDirs(root).forEach { session ->
            val files = entryFiles(session).toMutableList()
            while (files.size > maxEntriesPerSession) {
                val victim = files
                    .filter { it.absolutePath != keep.absolutePath }
                    .minWithOrNull(compareBy({ protectionRank(it) }, { recency(it) }))
                    ?: break
                victim.delete()
                files.remove(victim)
            }
        }
        // Sessions, inactive before active, then by most recent serve.
        // Disk cap, not the in-memory cap: see maxDiskSessions.
        var sessions = sessionDirs(root)
        while (sessions.size > maxDiskSessions) {
            val victim = sessions
                .filter { keep.parentFile != it }
                .minWithOrNull(compareBy(
                    { if (it.absolutePath in activeSessionDirs) 1 else 0 },
                    { session ->
                        entryFiles(session).maxOfOrNull { recency(it) }
                            ?: session.lastModified()
                    },
                )) ?: break
            victim.deleteRecursively()
            sessions = sessionDirs(root)
        }
        // Total bytes across all sessions, pin files included: pins
        // used to sit outside the bound entirely, so anchor pins
        // could grow disk without limit and never trigger a prune.
        // Victim order: unprotected entries, then oldest pins, then
        // protected entries by rank — a pin re-pins current text on
        // eviction, so it outranks only entries nobody last-used.
        while (true) {
            val dirs = sessionDirs(root)
            val files = dirs.flatMap { entryFiles(it) }
            val pinList = dirs.flatMap { pinFiles(it) }
            if (files.sumOf { it.length() } + pinList.sumOf { it.length() } <=
                maxTotalBytes) break
            val entryVictim = files
                .filter { it.absolutePath != keep.absolutePath }
                .minWithOrNull(compareBy({ protectionRank(it) }, { recency(it) }))
            val baselinePinName = "pin-${sha256("wb-baseline|v1")}.frozen"
            val pinVictim = pinList
                .filter { it.absolutePath != keep.absolutePath &&
                    it.name != baselinePinName }
                .minByOrNull { it.lastModified() }
            val victim = when {
                entryVictim != null && protectionRank(entryVictim) == 0 -> entryVictim
                pinVictim != null -> pinVictim
                // The just-written pin is keep, but a pin re-pins
                // current text on eviction: it yields before a
                // protected last-used entry does.
                keep.name.startsWith("pin-") &&
                    (entryVictim == null || protectionRank(entryVictim) > 0) -> keep
                else -> entryVictim
            } ?: break
            victim.delete()
        }
        sessionDirs(root).forEach { session ->
            if (entryFiles(session).isEmpty() && session != keep.parentFile &&
                session.listFiles()?.none { it.name.startsWith("pin-") } != false
            ) session.delete()
        }
    }

    companion object {
        // 128, not 32: subagents and side chats each hold a session, and
        // evicting a live chat's frozen bytes forces a rebuild that can
        // diverge from the prefix the provider cached. Total bytes stay
        // capped below, so the session bound is not the storage bound.
        const val MAX_SESSIONS = 128
        // Disk-only session bound. Total bytes (32MB) remain the
        // storage bound; this only stops unbounded directory count.
        // At ~100KB per last-used entry, 512 sessions' last-used
        // bytes alone exceed the byte cap, so bytes bind first and
        // eviction follows protection rank + serve recency instead
        // of deleting whole session directories by count.
        const val MAX_DISK_SESSIONS = 512
        const val MAX_ENTRIES_PER_SESSION = 8
        const val MAX_ENTRY_BYTES = 2L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024

        /**
         * Frozen prompt template version, passed in SystemKeyInputs.
         * Bump on any change to the frozen system text or its section
         * structure. Existing sessions defer the bump and keep exact
         * bytes across update (intentional template drift; see
         * blankVolatile); new sessions, intentional non-volatile
         * rebuilds, and the first turn after a compaction fold adopt
         * it. A critical prompt fix that cannot wait for a fold must
         * pair the bump with a non-volatile key change or explicit
         * invalidation to reach warm chats sooner.
         */
        // 4: project prompt gains the enabled-plugin inventory section.
        const val TEMPLATE_VERSION = "4"

        private val VOLATILE_FIELDS = setOf(
            "enabledSkillNames", "skillCatalogHash", "projectConfigHash",
            "worldBookSystemHash", "bodiesHash", "templateVersion")
        private val CAVEMAN_TRANSITION_FIELDS = setOf(
            "cavemanInstalled", "cavemanIntensity", "cavemanWenyan", "settingsHash")
        private const val FORMAT = "AH2F1"
        private const val LAST_USED_NAME = "last-used.txt"
        private const val HEADER_SLACK_BYTES = 128
        private val SESSION_DIR_NAME = Regex("[0-9a-f]{64}")
        private val ENTRY_NAME = Regex("[0-9a-f]{64}\\.frozen")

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
                inputs.bodiesHash, inputs.templateVersion,
            )
            return sha256(fields.joinToString("") { "${it.length}:${it};" })
        }

        /**
         * Append-only section ordering across a rebuild/restart
         * adoption. Conditional sections (skill catalog, AGENTS.md,
         * project config, memory, repo map, worldbook) insert at
         * fixed mid-prompt positions in the builder, so a section
         * appearing (5->6 on device, 586k tokens cold) shifted every
         * later section and diverged the prefix at the insertion
         * point — at system[0] for a prepended section. Reorder the
         * rebuilt text so sections that existed before keep their
         * previous relative order and genuinely new sections append
         * at the end: when only a section was added, the previous
         * bytes remain a prefix of the new system text and the warm
         * history behind it stays cached. Removed sections simply
         * drop out. Same order in, exact bytes out.
         */
        internal fun appendOnlySections(previous: String, built: String): String {
            fun split(text: String): Pair<String, List<Pair<String, String>>> {
                val matches = Regex("^# .+", RegexOption.MULTILINE).findAll(text).toList()
                if (matches.isEmpty()) return text to emptyList()
                val sections = matches.mapIndexed { i, match ->
                    val end = if (i + 1 < matches.size) matches[i + 1].range.first
                        else text.length
                    match.value.trim() to text.substring(match.range.first, end)
                }
                return text.substring(0, matches.first().range.first) to sections
            }
            var (preamble, builtSections) = split(built)
            val (previousPreamble, previousSections) = split(previous)
            // A prepended section swallows the old preamble into its
            // body; lift the exact previous preamble back to the head
            // so core identity text never migrates to the end.
            if (preamble.isBlank() && previousPreamble.isNotBlank()) {
                val host = builtSections.indexOfFirst {
                    previousPreamble.trim() in it.second
                }
                if (host >= 0) {
                    val (heading, body) = builtSections[host]
                    preamble = previousPreamble
                    builtSections = builtSections.toMutableList().also {
                        it[host] = heading to body.replace(previousPreamble, "")
                            .replace(previousPreamble.trim(), "")
                    }
                }
            }
            if (builtSections.isEmpty() || previousSections.isEmpty()) return built
            // Match built sections to previous occurrences by heading,
            // in order, so duplicate headings keep their identity.
            val unmatched = builtSections.toMutableList()
            val ordered = mutableListOf<Pair<String, String>>()
            for ((heading, _) in previousSections) {
                val index = unmatched.indexOfFirst { it.first == heading }
                if (index >= 0) ordered += unmatched.removeAt(index)
            }
            if (ordered == builtSections) return built
            // Section bodies carry the blank-line separator of the
            // position they were built in; moving a section verbatim
            // loses the separator before the next section and leaves
            // a stray one at the end. Normalize separators on reorder
            // (same-order above stays byte-exact): previous bytes
            // remain a prefix when only a section was appended.
            val sections = ordered + unmatched
            return buildString {
                append(preamble)
                sections.forEachIndexed { index, section ->
                    if (index > 0) append("\n\n")
                    append(section.second.trimEnd())
                }
                if (built.endsWith("\n")) append("\n")
            }
        }

        fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

        internal fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
