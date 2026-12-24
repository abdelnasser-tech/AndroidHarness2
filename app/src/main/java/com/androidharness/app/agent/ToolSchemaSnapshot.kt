package com.androidharness.app.agent

import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.tools.ToolSearchTool
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Per-session tool-schema snapshot, persisted across turns and process
 * restarts. Provider prompt caches match the tool list from the head, so
 * once a schema has been attached in a session it is never removed,
 * reordered, or rewritten:
 *
 * - Exact schemas and order are stored versioned on disk (when [dir] is
 *   set) and reused verbatim, even if the live tool later changes its
 *   description or parameters.
 * - A tool that becomes unavailable (MCP server gone, switch off, policy
 *   deny, workspace change) keeps its attached schema as a permanent stub
 *   and is gated at execution through [ToolSnapshotResult.blockedTools]
 *   instead of being deleted from the middle of the prefix.
 * - The attached list is frozen once built. It sits before every message
 *   in the provider prefix, so appending a schema there (a loaded deferred
 *   tool, a newly appearing core tool) discards the cached history after
 *   it. Newly appearing tools instead append to the deferred index in
 *   first-seen order and load through tool_search, whose result carries
 *   the schema at the end of history. Already-attached schemas from older
 *   builds stay attached; nothing is ever removed or reordered.
 * - App updates, plugin or MCP catalog changes, and changed live schemas
 *   never mutate an existing attached list. They are reported as pending
 *   fold changes and adopt only at a compaction fold or in a new chat.
 *   A chat already changed by an older build keeps that last-sent list;
 *   nothing changes it back. Turning deferral off is the one explicit
 *   user setting change that still appends every available tool;
 *   turning it back on never removes the ones that attached while off.
 *
 * Chat and code keep separate snapshots for the same session id, matching
 * the frozen system key. Call [invalidate] on session deletion only.
 * Disk use is bounded by session count and total bytes with least
 * recently used eviction; an unknown future format version is never
 * overwritten, it is served from memory for the life of the process.
 */
class ToolSchemaSnapshotStore(
    private val dir: File? = null,
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTools: Int = MAX_TOOLS,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    private val onPersistFailure: (String) -> Unit = {},
    /**
     * Exact attached tools from the keepalive prefix store, used only
     * when the snapshot file is corrupt or oversized: replaying the
     * last-sent tool bytes beats rebuilding from live candidates,
     * which rewrites tools[0] and busts the whole cached prefix.
     * Null when no exact fallback survived for that session/kind.
     */
    private val fallbackTools: (sessionId: String, chat: Boolean) -> List<ToolSchema>? = { _, _ -> null },
) {
    init {
        require(maxSessions > 0 && maxTools > 0)
        require(maxFileBytes > 0 && maxTotalBytes > 0)
        // One file larger than the total cap would make pruneDisk
        // evict every other session trying to fit it.
        require(maxFileBytes <= maxTotalBytes)
    }

    data class State(
        val chat: Boolean,
        /** Tool-search loading is active in this session (deferral enabled). */
        val deferralActive: Boolean,
        /** Exact attached schemas in wire order. Frozen once built; see class doc. */
        val attached: List<ToolSchema>,
        /**
         * Every deferrable tool ever seen, exact schema, first-seen order.
         * The deferred index lists all of these, loaded or not, so loading
         * a tool never changes the index bytes.
         */
        val knownDeferred: List<ToolSchema>,
        /** False for a snapshot read from a newer format version. */
        val persistable: Boolean = true,
        /** Newer on-disk format version, when [persistable] is false. */
        val unknownVersion: Int? = null,
    )

    data class Result(
        val attached: List<ToolSchema>,
        /** Deferred tools tool_search may still load this round. */
        val deferred: List<ToolSchema>,
        /** Deferred index section for the committed harness context. */
        val index: String,
        /** Execution gating for stub tools, by name, with refusal text. */
        val blockedTools: Map<String, String>,
        val deferralActive: Boolean,
        /** Live schema changes held for the next compaction fold. */
        val pendingSchemaChanges: List<String> = emptyList(),
        /**
         * Where the attached list came from, for cache diagnostics:
         * disk/memory (frozen bytes replayed), keepaliveFallbackCorrupt
         * / keepaliveFallbackOversizedFile (snapshot file unusable,
         * exact keepalive tool bytes replayed instead of a rebuild),
         * rebuiltMissing / rebuiltCorrupt / rebuiltOversizedFile /
         * rebuiltEmpty (no frozen bytes survived; the list rebuilt
         * from live candidates and may differ from last sent),
         * unknownVersionPending (newer format on disk: no silent
         * rebuild, see [snapshotError]), deferOff (explicit setting
         * appends), fold (inline auto-compaction adoption),
         * foldManual (manual /compact mark adopted on this resolve).
         * A persist
         * suffix (PersistFailed/PersistOversized/MemoryOnly) names a
         * snapshot that will not survive process death.
         */
        val freezeSource: String = "memory",
        /**
         * Explicit snapshot error state, never a silent rebuild: set
         * when the on-disk snapshot is a newer format this build
         * cannot read. Attached is empty and every candidate is
         * pending/blocked until the user folds (explicit adoption)
         * or a build that reads the format returns; the file is
         * preserved byte-identical either way.
         */
        val snapshotError: String? = null,
    )

    private val lock = Any()
    // Checksum last successfully persisted per key, and checksums known
    // oversized. A failed persist stays dirty and retries on the next
    // identical resolve instead of being forgotten once memory matches.
    private val lastPersisted = HashMap<String, String>()
    // Bounded set of checksums known oversized; unbounded growth
    // would leak one entry per distinct oversized snapshot forever.
    private val oversizedKnown = LinkedHashSet<String>()
    private val resolvedKeys = HashSet<String>()
    // Sessions whose history just rewrote at a manual /compact fold.
    // Automatic compaction adopts pending schemas inline (adoptAtFold)
    // because it runs inside the request loop with a live registry;
    // manual compaction runs in the UI layer with no registry, so it
    // only marks here and the next resolve adopts, mirroring
    // FrozenSystemCache.markFoldAdoption. Without this the manual
    // fold rewrote history (the cheap adoption point) yet pending
    // schemas kept waiting for an auto fold or a cold head that a
    // short post-fold chat may never produce, and the unknown-format
    // snapshotError text ("compact to adopt") promised a recovery
    // manual /compact could not perform. Memory-only on purpose: if
    // the process dies before the next turn, deferral simply resumes
    // and the next fold marks again, which is the safe direction.
    private val foldAdoptionPending = mutableSetOf<String>()

    /**
     * Mark [sessionId] as just folded by manual /compact: the next
     * [resolve] with a complete catalog adopts pending live schema
     * changes instead of holding them for a later fold. No-op cost
     * when nothing is pending (the fold rebuild of an unchanged
     * catalog is byte-identical). An incomplete catalog keeps the
     * mark for the next round instead of adopting a half-connected
     * MCP catalog as removals.
     */
    fun markFoldAdoption(sessionId: String) {
        synchronized(lock) { foldAdoptionPending += sessionId }
    }
    // Chat and code are separate keys, so the session bound is
    // maxSessions * 2 entries, not maxSessions.
    private val memory = LinkedHashMap<String, State>(16, 0.75f, true)

    /**
     * Insert and evict least-recently-used entries past the bound.
     * Eviction must also drop the key's persisted/resolved bookkeeping:
     * a stale lastPersisted checksum would make a later rebuild of the
     * same state look already-saved and skip the disk write, and a
     * stale resolvedKeys entry would let persistedAttached serve an
     * unknown-format state that is no longer in memory. Caller holds
     * [lock].
     */
    private fun putMemory(key: String, state: State) {
        memory[key] = state
        while (memory.size > maxSessions * 2) {
            val eldest = memory.keys.firstOrNull { it != key } ?: break
            memory.remove(eldest)
            lastPersisted.remove(eldest)
            resolvedKeys.remove(eldest)
        }
    }

    /**
     * Merges this round's available [candidates] into the session snapshot
     * and returns what to send. [loaded] is every tool the conversation has
     * called or loaded in first-use order; [searchLoaded] is the subset a
     * tool_search result explicitly loaded.
     */
    suspend fun resolve(
        sessionId: String,
        chat: Boolean,
        candidates: List<ToolSchema>,
        loaded: List<String>,
        searchLoaded: List<String>,
        deferEnabled: Boolean,
        catalogComplete: Boolean = true,
    ): Result = withContext(Dispatchers.IO) {
        var persistFailure: String? = null
        val outcome = synchronized(lock) {
            val key = memoryKey(sessionId, chat)
            val load = if (key in memory) LoadOutcome(null, "memory")
                else loadDiskOutcome(sessionId, chat)
            val fromDisk = load.state
            // Corrupt/oversized snapshot: the bad file was moved aside
            // (.corrupt, never deleted). Prefer the keepalive store's
            // exact last-sent tool bytes over rebuilding from live
            // candidates, which would rewrite tools[0] and discard
            // the cached history behind it.
            val fallback = if (fromDisk == null && key !in memory &&
                (load.source == "corrupt" || load.source == "oversizedFile")) {
                runCatching { fallbackTools(sessionId, chat) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.distinctBy { it.name }
                    ?.let { tools ->
                        State(chat, deferralActive = tools.any { it.name == ToolSearchTool.NAME },
                            attached = tools, knownDeferred = emptyList())
                    }
            } else null
            val existing = memory[key] ?: fromDisk?.also { putMemory(key, it) }
                ?: fallback?.also { putMemory(key, it) }
            // Only a state actually read from disk counts as persisted.
            // A memory state whose persist failed must stay dirty so an
            // identical resolve retries instead of marking it saved.
            if (fromDisk != null && fromDisk.persistable && key !in lastPersisted) {
                lastPersisted[key] = checksum(fromDisk)
            }
            val freezeBase = when {
                existing?.unknownVersion != null -> "unknownVersionPending"
                fallback != null ->
                    "keepaliveFallback" + load.source.replaceFirstChar { it.uppercase() }
                !deferEnabled && existing != null -> "deferOff"
                existing == null ->
                    "rebuilt" + load.source.replaceFirstChar { it.uppercase() }
                existing.attached.isEmpty() && existing.knownDeferred.isEmpty() &&
                    !existing.deferralActive -> "rebuiltEmpty"
                load.source == "disk" -> "disk"
                else -> "memory"
            }
            // Manual-fold adoption: history just rewrote, so pending
            // schema changes adopt on this first post-fold request
            // while the prefix behind the tools is short. Only a
            // complete catalog adopts; an incomplete one keeps the
            // mark so a still-connecting MCP server is not adopted
            // as a removed tool.
            val foldAdopt = catalogComplete && sessionId in foldAdoptionPending
            if (foldAdopt) foldAdoptionPending -= sessionId
            val merged = if (foldAdopt) {
                mergeFold(existing, chat, candidates, loaded, searchLoaded, deferEnabled, maxTools)
            } else {
                merge(existing, chat, candidates, loaded, searchLoaded, deferEnabled, maxTools, catalogComplete)
            }
            putMemory(key, merged)
            resolvedKeys += key
            val persist = persistMerged(sessionId, chat, key, merged)
            persistFailure = persist.failure
            result(merged, candidates, deferEnabled, searchLoaded, catalogComplete,
                freezeSource = (if (foldAdopt) "foldManual" else freezeBase) + persist.suffix)
        }
        // External callback never runs under the store lock: a slow or
        // re-entering listener would wedge every other session.
        persistFailure?.let { runCatching { onPersistFailure(it) } }
        outcome
    }


    /**
     * Adopt pending live schema changes at a compaction fold. The fold
     * already rewrites history, so rebuilding the attached list here
     * does not discard a warm prefix the way a mid-chat promotion does.
     * With an incomplete catalog nothing adopts: a still-connecting MCP
     * server must not look like a removed tool.
     */
    suspend fun adoptAtFold(
        sessionId: String,
        chat: Boolean,
        candidates: List<ToolSchema>,
        loaded: List<String>,
        searchLoaded: List<String>,
        deferEnabled: Boolean,
        catalogComplete: Boolean = true,
        coldPoint: Boolean = false,
    ): Result = withContext(Dispatchers.IO) {
        var persistFailure: String? = null
        val outcome = synchronized(lock) {
            val key = memoryKey(sessionId, chat)
            // An inline fold adoption satisfies a manual-fold mark;
            // leaving it set would re-adopt on the next resolve and
            // could pull a tool that appeared after the fold into
            // the attached list mid-chat.
            if (catalogComplete) foldAdoptionPending -= sessionId
            val fromDisk = if (key in memory) null else loadDisk(sessionId, chat)
            val existing = memory[key] ?: fromDisk?.also { putMemory(key, it) }
            if (fromDisk != null && fromDisk.persistable && key !in lastPersisted) {
                lastPersisted[key] = checksum(fromDisk)
            }
            val merged = if (!catalogComplete) {
                merge(existing, chat, candidates, loaded, searchLoaded, deferEnabled, maxTools, catalogComplete)
            } else {
                mergeFold(existing, chat, candidates, loaded, searchLoaded, deferEnabled, maxTools, coldPoint)
            }
            putMemory(key, merged)
            resolvedKeys += key
            val persist = persistMerged(sessionId, chat, key, merged)
            persistFailure = persist.failure
            result(merged, candidates, deferEnabled, searchLoaded, catalogComplete,
                freezeSource = (if (catalogComplete) "fold" else "foldIncompleteCatalog") + persist.suffix)
        }
        persistFailure?.let { runCatching { onPersistFailure(it) } }
        outcome
    }

    internal enum class PersistOutcome { PERSISTED, OVERSIZED, FAILED }

    private data class LoadOutcome(val state: State?, val source: String)

    /**
     * Persist [merged] if dirty; returns the diagnostics suffix naming
     * a snapshot that will not survive process death, or empty.
     * Caller holds [lock].
     */
    private data class PersistResult(val suffix: String, val failure: String? = null)

    private fun persistMerged(sessionId: String, chat: Boolean, key: String, merged: State): PersistResult {
        if (!merged.persistable) return PersistResult("MemoryOnly")
        if (dir == null) return PersistResult("MemoryOnly")
        val sum = checksum(merged)
        if (sum in oversizedKnown) return PersistResult("PersistOversized")
        if (sum == lastPersisted[key]) return PersistResult("")
        return when (persist(sessionId, merged)) {
            PersistOutcome.PERSISTED -> { lastPersisted[key] = sum; PersistResult("") }
            PersistOutcome.OVERSIZED -> {
                oversizedKnown += sum
                while (oversizedKnown.size > maxSessions * 2) {
                    oversizedKnown.remove(oversizedKnown.first())
                }
                PersistResult("PersistOversized")
            }
            PersistOutcome.FAILED -> PersistResult(
                "PersistFailed",
                "tool snapshot persist failed session=" +
                    FrozenSystemCache.sha256(sessionId).take(8) +
                    " chat=" + chat)
        }
    }

    /**
     * Exact attached schemas persisted for [sessionId], or null when no
     * snapshot survived. Reconstruction after process death (manual
     * compaction, keepalive) replays these bytes instead of rebuilding a
     * tool list that would discard the cached history behind it. Never
     * merges or mutates the snapshot.
     */
    suspend fun persistedAttached(sessionId: String, chat: Boolean): List<ToolSchema>? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val key = memoryKey(sessionId, chat)
                val fromDisk = if (key in memory) null else loadDisk(sessionId, chat)
                if (fromDisk != null && fromDisk.persistable && key !in lastPersisted) {
                    lastPersisted[key] = checksum(fromDisk)
                }
                val state = memory[key] ?: fromDisk?.also { putMemory(key, it) }
                // Unknown-format state is usable for reconstruction only
                // after a resolve populated exact attached schemas in
                // memory; before that nothing exact is known.
                state?.takeIf { it.persistable || key in resolvedKeys }?.attached
            }
        }

    /** Session deletion only. Drops both kinds, memory and disk. */
    fun invalidate(sessionId: String) {
        // File deletion under the same lock resolve holds, so a resolve
        // racing the deletion cannot reload and resurrect the snapshot.
        synchronized(lock) {
            foldAdoptionPending -= sessionId
            memory.remove(memoryKey(sessionId, chat = true))
            memory.remove(memoryKey(sessionId, chat = false))
            lastPersisted.remove(memoryKey(sessionId, chat = true))
            lastPersisted.remove(memoryKey(sessionId, chat = false))
            resolvedKeys.remove(memoryKey(sessionId, chat = true))
            resolvedKeys.remove(memoryKey(sessionId, chat = false))
            dir?.let { root ->
                for (chat in listOf(true, false)) {
                    val file = fileFor(root, sessionId, chat)
                    runCatching { file.delete() }
                    runCatching { File(root, file.name + ".corrupt").delete() }
                }
            }
        }
    }

    /** Clone both kinds to a fresh session id (fork/copy). Never overwrites. */
    suspend fun copySession(fromId: String, toId: String): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            var copied = false
            var allPersisted = true
            for (chat in listOf(true, false)) {
                val fromKey = memoryKey(fromId, chat)
                val toKey = memoryKey(toId, chat)
                if (toKey in memory) continue
                // Never overwrites means disk too: after a restart the
                // target may exist only as a file, and clobbering it
                // would rewrite that session's frozen prefix.
                if (dir != null && fileFor(dir, toId, chat).isFile) continue
                val state = memory[fromKey] ?: loadDisk(fromId, chat)?.also { putMemory(fromKey, it) }
                    ?: continue
                putMemory(toKey, state)
                if (fromKey in resolvedKeys) resolvedKeys += toKey
                if (state.persistable && dir != null) {
                    if (persist(toId, state) == PersistOutcome.PERSISTED) {
                        lastPersisted[toKey] = checksum(state)
                    } else {
                        // Memory copy still serves this process and a
                        // later resolve retries (lastPersisted unset),
                        // but the caller must not hear full success.
                        allPersisted = false
                    }
                }
                copied = true
            }
            copied && allPersisted
        }
    }

    internal fun diskFileCount(): Int = synchronized(lock) {
        dir?.listFiles()?.count { it.isFile && FILE_NAME.matches(it.name) } ?: 0
    }

    private fun memoryKey(sessionId: String, chat: Boolean): String =
        FrozenSystemCache.sha256(sessionId) + if (chat) "|chat" else "|code"

    private fun fileFor(root: File, sessionId: String, chat: Boolean): File =
        File(root, FrozenSystemCache.sha256(sessionId) + if (chat) "-chat.json" else "-code.json")

    private fun result(
        state: State,
        candidates: List<ToolSchema>,
        deferEnabled: Boolean,
        searchLoaded: List<String> = emptyList(),
        catalogComplete: Boolean = true,
        freezeSource: String = "memory",
    ): Result {
        val candidateNames = candidates.mapTo(HashSet()) { it.name }
        val attachedNames = state.attached.mapTo(HashSet()) { it.name }
        val deferring = deferEnabled && state.deferralActive
        val blocked = LinkedHashMap<String, String>()
        for (schema in state.attached) {
            val name = schema.name
            val executable = name in candidateNames ||
                (name == ToolSearchTool.NAME && deferring)
            if (!executable) blocked[name] = stubMessage(name)
        }
        for (schema in state.knownDeferred) {
            val name = schema.name
            if (name in attachedNames || name in blocked) continue
            when {
                name !in candidateNames -> blocked[name] = unavailableMessage(name)
                // A deferred tool runs only after tool_search loaded its
                // schema into history. Guessing a call without loading is
                // refused with the load instruction, so the schema the
                // model acts on is always the exact snapshot schema.
                // Conversation recall is the exception: it is core in
                // Chat and Code now, but sessions snapshotted before that
                // keep it in the deferred index with a frozen attached
                // list. The prompt instructs direct use and the tools are
                // read-only with simple arguments, so a direct call runs
                // instead of failing discovery in those sessions.
                // ask_user also runs direct: the deterministic card
                // parser and a model call both execute by name through
                // the question UI, with no attached schema required.
                deferring && name !in searchLoaded && name !in DIRECT_CALL_RECALL &&
                    name != "ask_user" ->
                    blocked[name] = loadFirstMessage(name)
            }
        }
        val snapshotError = state.unknownVersion?.let {
            "tool snapshot format v$it is newer than this build reads " +
                "(v$FORMAT_VERSION); tools are pending, not rebuilt, and the " +
                "snapshot file is preserved. Update the app or compact to " +
                "adopt the current tool list explicitly."
        }
        if (snapshotError != null) {
            for (candidate in candidates) blocked.putIfAbsent(candidate.name, snapshotError)
        }
        return Result(
            attached = state.attached,
            deferred = if (deferring) {
                state.knownDeferred.filter { it.name !in attachedNames }
            } else {
                emptyList()
            },
            index = if (deferring) DeferredTools.indexOrdered(state.knownDeferred) else "",
            blockedTools = blocked,
            deferralActive = state.deferralActive,
            pendingSchemaChanges = pendingSchemaChanges(state, candidates, catalogComplete),
            freezeSource = freezeSource,
            snapshotError = snapshotError,
        )
    }


    /**
     * Live changes held for the fold: a changed schema for a known tool,
     * a core tool that is not attached in this chat, or an attached tool
     * that is gone from a complete catalog. New non-core tools are not
     * pending; they already joined the deferred index and load at the
     * history tail through tool_search.
     */
    internal fun pendingSchemaChanges(
        state: State,
        candidatesRaw: List<ToolSchema>,
        catalogComplete: Boolean = true,
    ): List<String> {
        val candidates = candidatesRaw
            .filter { it.name != ToolSearchTool.NAME }
            .distinctBy { it.name }
        val candidateByName = candidates.associateBy { it.name }
        val attachedByName = state.attached.associateBy { it.name }
        val knownByName = state.knownDeferred.associateBy { it.name }
        val pending = LinkedHashSet<String>()
        for (candidate in candidates) {
            val frozen = attachedByName[candidate.name] ?: knownByName[candidate.name]
            when {
                frozen != null && frozen != candidate -> pending += candidate.name
                frozen == null && DeferredTools.isCore(candidate.name, state.chat) ->
                    pending += candidate.name
                candidate.name in knownByName && candidate.name !in attachedByName &&
                    DeferredTools.isCore(candidate.name, state.chat) ->
                    pending += candidate.name
            }
        }
        if (catalogComplete) {
            for (schema in state.attached) {
                if (schema.name != ToolSearchTool.NAME && schema.name !in candidateByName) {
                    pending += schema.name
                }
            }
        }
        return pending.toList()
    }

    // -- Persistence -------------------------------------------------------

    private fun loadDisk(sessionId: String, chat: Boolean): State? =
        loadDiskOutcome(sessionId, chat).state

    /**
     * Disk load with the exact failure named: a missing, corrupt, or
     * oversized snapshot rebuilds the attached list from live
     * candidates, which can differ from the last-sent list and bust
     * the cached prefix — diagnostics must say which, not guess.
     */
    private fun loadDiskOutcome(sessionId: String, chat: Boolean): LoadOutcome {
        val root = dir ?: return LoadOutcome(null, "noDir")
        val file = fileFor(root, sessionId, chat)
        if (!file.isFile) return LoadOutcome(null, "missing")
        if (file.length() > maxFileBytes) {
            moveAsideCorrupt(file)
            return LoadOutcome(null, "oversizedFile")
        }
        val decoded = runCatching { decode(file.readText(Charsets.UTF_8), chat) }.getOrNull()
        if (decoded == null) {
            // Corrupt or torn beyond the atomic rename. Never delete:
            // move aside (.corrupt) so the bytes survive for diagnosis
            // or a later build, then fall back to exact keepalive
            // tools or, failing that, rebuild naming the source.
            moveAsideCorrupt(file)
            return LoadOutcome(null, "corrupt")
        }
        file.setLastModified(System.currentTimeMillis())
        return LoadOutcome(decoded, "disk")
    }

    /**
     * Preserve an unusable snapshot beside the live file instead of
     * deleting it. One .corrupt per session/kind (a newer failure
     * replaces the older), so disk stays bounded; pruneDisk caps the
     * total count. Caller holds [lock].
     */
    private fun moveAsideCorrupt(file: File) {
        runCatching {
            val aside = File(file.parentFile, file.name + ".corrupt")
            aside.delete()
            if (!file.renameTo(aside)) {
                file.copyTo(aside, overwrite = true)
                file.delete()
            }
        }
    }

    private fun persist(sessionId: String, state: State): PersistOutcome {
        val root = dir ?: return PersistOutcome.FAILED
        val bytes = encode(state).toByteArray(Charsets.UTF_8)
        // Oversized snapshots stay memory-only rather than breaking the
        // disk bound; appends past the cap rebuild after process death.
        if (bytes.size.toLong() > maxFileBytes) return PersistOutcome.OVERSIZED
        var renamed = false
        runCatching {
            root.mkdirs()
            val target = fileFor(root, sessionId, state.chat)
            val tmp = File(root, target.name + ".tmp-" + System.nanoTime())
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                // Never delete the existing valid snapshot to make
                // room: if the replace fails, the old frozen list
                // must survive. Files.move with REPLACE_EXISTING is
                // an atomic rename on the same filesystem.
                if (!tmp.renameTo(target)) {
                    java.nio.file.Files.move(
                        tmp.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                renamed = true
                // Timestamp is LRU bookkeeping only; its failure must
                // not report a successful replace as FAILED.
                runCatching { target.setLastModified(System.currentTimeMillis()) }
                runCatching { pruneDisk(root, keep = target) }
            } finally {
                tmp.delete()
            }
        }
        return if (renamed) PersistOutcome.PERSISTED else PersistOutcome.FAILED
    }

    /** Bounded eviction. Caller holds [lock]. [keep] is never evicted. */
    private fun pruneDisk(root: File, keep: File) {
        // Only sweep stale temp files: a fresh .tmp- may be another
        // instance's in-flight write (the lock is per-instance), and
        // deleting it before its rename loses that snapshot.
        val staleBefore = System.currentTimeMillis() - TMP_STALE_MS
        root.listFiles()
            ?.filter { it.name.contains(".tmp-") && it.lastModified() < staleBefore }
            ?.forEach { it.delete() }
        // Preserved corrupt snapshots are bounded like live ones.
        // Chat+code are separate files, so the file bound is
        // maxSessions * 2, matching the memory bound.
        val corrupt = root.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json.corrupt") }
            ?.sortedWith(compareBy({ it.lastModified() }, { it.name })).orEmpty()
        corrupt.dropLast(maxSessions * 2).forEach { it.delete() }
        // A victim that cannot be deleted (read-only FS, locked file)
        // must not spin this loop forever under the store lock.
        val failed = HashSet<File>()
        while (true) {
            val files = root.listFiles()
                ?.filter { it.isFile && FILE_NAME.matches(it.name) }
                .orEmpty()
            if (files.size <= maxSessions * 2 && files.sumOf { it.length() } <= maxTotalBytes) return
            val victim = files.filter { it != keep && it !in failed }
                .minWithOrNull(compareBy({ it.lastModified() }, { it.name })) ?: return
            if (!victim.delete()) failed += victim
        }
    }

    private fun encode(state: State): String = buildJsonObject {
        put("version", FORMAT_VERSION)
        put("chat", state.chat)
        put("deferralActive", state.deferralActive)
        put("attached", encodeSchemas(state.attached))
        put("knownDeferred", encodeSchemas(state.knownDeferred))
        put("checksum", checksum(state))
    }.toString()

    private fun encodeSchemas(schemas: List<ToolSchema>): JsonArray = buildJsonArray {
        schemas.forEach { schema ->
            add(buildJsonObject {
                put("name", schema.name)
                put("description", schema.description)
                // Native object (format v2): v1 stored the parameters
                // as a quoted JSON string, escaping every quote and
                // inflating large snapshots toward the file cap.
                // Key order and number literals round-trip through
                // JsonObject exactly as they went on the wire.
                put("parameters", schema.parametersJson)
            })
        }
    }

    private fun decode(text: String, chat: Boolean): State? {
        val root = Json.parseToJsonElement(text).jsonObject
        val version = root["version"]?.jsonPrimitive?.intOrNull ?: return null
        if (version < 1) return null // corrupt, rebuild and persist current
        if (version > FORMAT_VERSION) {
            // A newer app wrote this. Never overwrite it from an older
            // build; serve a memory-only snapshot for this process.
            return State(chat, deferralActive = false, attached = emptyList(),
                knownDeferred = emptyList(), persistable = false, unknownVersion = version)
        }
        if (root["chat"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() != chat) return null
        val state = State(
            chat = chat,
            deferralActive = root["deferralActive"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: return null,
            attached = decodeSchemas(root["attached"] as? JsonArray ?: return null) ?: return null,
            knownDeferred = decodeSchemas(root["knownDeferred"] as? JsonArray ?: return null)
                ?: return null,
        )
        if (root["checksum"]?.jsonPrimitive?.contentOrNull != checksum(state, version)) return null
        val names = state.attached.map { it.name }
        if (names.size != names.toSet().size) return null
        val deferredNames = state.knownDeferred.map { it.name }
        if (deferredNames.size != deferredNames.toSet().size) return null
        return state
    }

    private fun decodeSchemas(array: JsonArray): List<ToolSchema>? {
        val schemas = ArrayList<ToolSchema>(array.size)
        for (element in array) {
            val obj = element as? JsonObject ?: return null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return null
            val description = obj["description"]?.jsonPrimitive?.contentOrNull ?: return null
            // v2 native object; v1 quoted JSON string still loads, so
            // snapshots written by older builds survive the update.
            val parametersJson = when (val element = obj["parameters"]) {
                is JsonObject -> element
                else -> {
                    val parameters = element?.jsonPrimitive?.contentOrNull ?: return null
                    Json.parseToJsonElement(parameters) as? JsonObject ?: return null
                }
            }
            schemas += ToolSchema(name, description, parametersJson)
        }
        return schemas
    }

    private fun checksum(state: State, version: Int = FORMAT_VERSION): String {
        val fields = ArrayList<String>()
        fields += version.toString()
        fields += state.chat.toString()
        fields += state.deferralActive.toString()
        fields += state.attached.size.toString()
        state.attached.forEach { fields += listOf(it.name, it.description, it.parametersJson.toString()) }
        fields += state.knownDeferred.size.toString()
        state.knownDeferred.forEach { fields += listOf(it.name, it.description, it.parametersJson.toString()) }
        return FrozenSystemCache.sha256(fields.joinToString("") { "${it.length}:${it};" })
    }

    companion object {
        // v2: native parameters object. v1 (quoted string) still
        // decodes; older builds read v2 as unknown-version pending
        // and preserve the file instead of rebuilding.
        const val FORMAT_VERSION = 2
        private const val TMP_STALE_MS = 60_000L

        /**
         * True when this request's prefix head is already cold for a
         * reason ahead of the tool list, so adopting pending schema
         * changes now costs no extra cache: a system-section change
         * (tools sit after the whole system prompt on the wire, so
         * everything behind it is cold anyway) or a provider/model
         * switch (different cache namespace). A restart with an
         * unchanged system, an append, or a history-only divergence
         * keeps a warm head and must NOT adopt: the frozen tools are
         * part of that warm prefix. [label] is the CachePrefixLogger
         * firstDiff label for the request about to be sent.
         */
        internal fun headAlreadyCold(label: String): Boolean =
            label.split('+').any { component ->
                // Bare "system" is CachePrefixLogger.systemDiff's
                // verdict when section hashes cannot localize the
                // change (legacy snapshot with no section list, or
                // sections agreeing while the raw hash moved). It is
                // still divergence ahead of the tools; missing it
                // skipped adoption on exactly the legacy-upgrade
                // cold request adoption exists for.
                component == "system" ||
                    component.startsWith("system[") ||
                    component.startsWith("systemCount(") ||
                    component == "firstRequestProviderSwitch"
            }

        /**
         * True when this request is a free adoption point for pending
         * fold items (tool schemas, volatile system diffs) even though
         * the system bytes are unchanged: the provider-side prefix is
         * already cold, so adopting now costs no extra cache and stops
         * pending items accumulating across updates waiting for a fold
         * a short chat may never produce (11 pending seen on device
         * after an upgrade, 339m idle, routing key changed, 0 cached).
         *
         * Signals, strongest first:
         * - [headAlreadyCold]: divergence ahead of the tools.
         * - Routing key changed (`key` label component /
         *   `routingKey=changed` identity): the request routes to a
         *   different backend grouping than the one holding the warm
         *   prefix — a key-formula migration across an app update
         *   does exactly this with system/tools/history all same.
         * - App version changed AND idle >= [COLD_IDLE_MINUTES] with
         *   no keepalive coverage: on-device evidence has retention
         *   dead by a 341m uncovered gap, so the prefix this request
         *   would bust is already gone.
         * - Idle >= [COLD_LONG_IDLE_MINUTES] uncovered, version or
         *   not: past the keepalive coverage cap nothing was pinging
         *   this prefix.
         *
         * Keepalive-covered returns never adopt on routing/idle/
         * version alone: coverage is proof the prefix was being
         * held warm — after an update the re-armed ping re-warms
         * the NEW routing backend, so a routingKey=changed return
         * with coverage is warm, and adopting there busts the
         * prefix the ping just paid to hold. Head/provider
         * divergence still adopts under coverage: the ping held
         * the old system/provider prefix, not this request's.
         * A recent keepalive ping likewise blocks routing/idle
         * adoption even when coverage has since stopped (cap
         * reached after the ping): idleMin counts from the last
         * MAIN request, so a ping 20m ago inside a 610m main gap
         * leaves a warm prefix the idle signal alone calls cold.
         * A warm restart/append with none of these signals keeps the
         * frozen tools inside the cached prefix and must NOT adopt.
         * [identityDetail] is the sanitized `k=v;...` identity string
         * for the request about to be sent; missing fields fail
         * closed (no adoption).
         */
        internal fun coldAdoptionPoint(label: String, identityDetail: String?): Boolean {
            if (headAlreadyCold(label)) return true
            val fields = identityDetail.orEmpty().split(';')
                .mapNotNull { part ->
                    val eq = part.indexOf('=')
                    if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
                }.toMap()
            // Provider namespace changed without a provider-switch
            // label (legacy snapshot with a blank identity hash but
            // persisted model/endpoint/wire hashes): a different
            // model, endpoint, or wire protocol holds none of this
            // prefix, coverage of the old namespace notwithstanding.
            if (fields["model"] == "changed" || fields["endpoint"] == "changed" ||
                fields["wire"] == "changed") return true
            if (fields["keepaliveCoveredNow"] == "1") return false
            val lastPingAgeMin = fields["keepaliveLastAgeMin"]?.toIntOrNull()
            if (lastPingAgeMin != null && lastPingAgeMin in 0 until COLD_IDLE_MINUTES &&
                (fields["keepalivePings"]?.toIntOrNull() ?: 0) > 0) return false
            if (label.split('+').any { it == "key" }) return true
            if (fields["routingKey"] == "changed") return true
            val idleMin = fields["idleMin"]?.toIntOrNull() ?: return false
            if (idleMin >= COLD_LONG_IDLE_MINUTES) return true
            return fields["appVersionChanged"] == "1" && idleMin >= COLD_IDLE_MINUTES
        }

        /** Uncovered idle after an update at which the prefix is treated cold. */
        internal const val COLD_IDLE_MINUTES: Int = 300

        /** Uncovered idle past keepalive coverage at which the prefix is cold. */
        internal const val COLD_LONG_IDLE_MINUTES: Int = 600

        /** Recall tools a direct call may run without a prior tool_search load. */
        private val DIRECT_CALL_RECALL = setOf("search_chats", "recent_chats", "read_chat_snippet")
        // 128 sessions: evicting a live chat's attached schemas forces a
        // rebuild from live candidates, rewriting the tool list before
        // the history. Total bytes stay capped below.
        const val MAX_SESSIONS = 128
        const val MAX_TOOLS = 1024
        const val MAX_FILE_BYTES = 4L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024

        private val FILE_NAME = Regex("[0-9a-f]{64}-(chat|code)\\.json")
        private val STUB_NAME = Regex("[A-Za-z0-9_.\\-]{1,128}")

        fun stubMessage(name: String): String =
            "$name is unavailable in this session right now and cannot run. Its schema " +
                "stays attached at its frozen index until the next compaction fold, so " +
                "the cached prefix is not rewritten. Use another tool, or tell the user " +
                "it is unavailable."

        fun loadFirstMessage(name: String): String =
            "$name is a deferred tool and has not been loaded in this conversation. " +
                "Load it first with tool_search query \"select:$name\", then call it " +
                "by its exact name using the schema in the result."

        fun unavailableMessage(name: String): String =
            "$name is unavailable in this session right now and cannot run. Use another " +
                "tool, or tell the user it is unavailable."

        /** Schema for a loaded tool whose real schema no longer exists anywhere. */
        fun stubSchema(name: String): ToolSchema = ToolSchema(
            name = name,
            description = "Unavailable tool stub. $name was loaded earlier in this " +
                "conversation but is not available now, so calls to it will be refused.",
            parametersJson = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {}
            },
        )

        /**
         * Pure append-only merge. [existing] null builds the first snapshot
         * from the current split, so an existing session upgrades with the
         * attached order it already had.
         */
        internal fun merge(
            existing: State?,
            chat: Boolean,
            candidatesRaw: List<ToolSchema>,
            loadedRaw: List<String>,
            searchLoadedRaw: List<String>,
            deferEnabled: Boolean,
            maxTools: Int = MAX_TOOLS,
            catalogComplete: Boolean = true,
        ): State {
            val candidates = candidatesRaw
                .filter { it.name != ToolSearchTool.NAME }
                .distinctBy { it.name }
            val candidateByName = candidates.associateBy { it.name }
            val loaded = loadedRaw.distinct()
            val searchLoaded = searchLoadedRaw.distinct()
                .filter { STUB_NAME.matches(it) && it != ToolSearchTool.NAME }

            // Unknown future format: never fall through to initial().
            // This build cannot read the frozen schemas, so rebuilding
            // from live candidates would silently rewrite tools[0]
            // and bust the prefix while pretending the freeze held.
            // Return the sentinel unchanged: attached stays empty,
            // candidates read as pending/blocked with an explicit
            // snapshotError, and the file is preserved. Adoption is
            // explicit only — a compaction fold (mergeFold) or a
            // build that reads the format.
            if (existing?.unknownVersion != null) return existing
            // A valid empty snapshot rebuilds the split: an empty
            // attached list was what was sent, so rebuilding cannot
            // bust a non-empty prefix, and core tools must not land
            // in the deferred index.
            if (existing == null || (existing.attached.isEmpty() && existing.knownDeferred.isEmpty() &&
                    !existing.deferralActive)) {
                return initial(existing, chat, candidates, candidateByName, loaded, searchLoaded, deferEnabled, maxTools, catalogComplete)
            }

            val attached = existing.attached.toMutableList()
            val attachedNames = attached.mapTo(HashSet()) { it.name }
            val knownDeferred = existing.knownDeferred.toMutableList()
            val knownNames = knownDeferred.mapTo(HashSet()) { it.name }
            var active = existing.deferralActive

            var distinctCount = (attachedNames + knownNames).size
            fun appendAttached(schema: ToolSchema) {
                if (schema.name in attachedNames) return
                if (schema.name !in knownNames && distinctCount >= maxTools) return
                if (schema.name !in knownNames) distinctCount++
                attached += schema
                attachedNames += schema.name
            }
            fun appendKnown(schema: ToolSchema) {
                if (schema.name in knownNames) return
                if (schema.name !in attachedNames && distinctCount >= maxTools) return
                if (schema.name !in attachedNames) distinctCount++
                knownDeferred += schema
                knownNames += schema.name
            }

            if (!deferEnabled) {
                // Explicit user setting change: everything available
                // attaches, appended in name order. A tool loaded before
                // deferral was switched off attaches its exact known
                // schema even if it is unavailable now, and loaded stubs
                // with no surviving schema still attach.
                searchLoaded.forEach { name ->
                    knownDeferred.firstOrNull { it.name == name }?.let { appendAttached(it) }
                }
                candidates.filter { it.name !in attachedNames }
                    .sortedBy { it.name }
                    .forEach { appendAttached(it) }
                searchLoaded.filter { it !in attachedNames && it !in candidateByName }
                    .forEach { name ->
                        val stub = stubSchema(name)
                        appendKnown(stub)
                        appendAttached(stub)
                    }
            } else {
                active = true
                // Maximum cache: an existing attached list never gains,
                // loses, reorders, or rewrites a schema here. That
                // includes tool_search and ask_user. A chat snapshotted
                // before either was core keeps its exact last-sent list;
                // the deterministic ask_user card needs no schema, a
                // direct ask_user call executes by name, and every other
                // new or changed schema is pending until a compaction
                // fold or a new chat. A chat an older build already
                // promoted keeps the promoted list; nothing changes back.
                // Loaded tools never append to the attached list. Their
                // exact schema is remembered in the deferred index set so
                // tool_search can return it again after compaction, and a
                // load record with no surviving schema becomes a gated
                // stub there instead of an attached one. A direct call of
                // an unknown name earns nothing.
                for (name in searchLoaded) {
                    if (name in attachedNames || name in knownNames) continue
                    val candidate = candidateByName[name]
                    if (candidate != null) appendKnown(candidate)
                    else appendKnown(stubSchema(name))
                }
                // Every newly appearing tool, core or not, joins the
                // deferred index in name order and loads through
                // tool_search. Known tools keep their exact snapshot
                // schema, so a live description or parameter change never
                // rewrites bytes already sent in this session.
                candidates.filter { it.name !in attachedNames && it.name !in knownNames }
                    .sortedBy { it.name }
                    .forEach { appendKnown(it) }
            }

            return existing.copy(
                deferralActive = active,
                attached = attached,
                knownDeferred = knownDeferred,
            )
        }


        /**
         * Fold-time adoption. A compaction fold rewrites history, but
         * the system+tools head ahead of it can still hit the cache,
         * so a fold is NOT a free adoption point for the tool SET:
         * adding, removing, or reordering attached schemas (a new
         * core tool, a gone tool, a preload-threshold flip) changes
         * bytes at tools[i] and re-bills everything behind it.
         * On device a fold rebuild changed tools[10] on a 586k-token
         * request. Set changes therefore defer to a true cold point
         * ([coldPoint]: system divergence, provider/routing change,
         * uncovered long idle — prefix already lost) exactly like
         * pending schemas defer to the fold. At a plain fold only
         * schema CONTENT adopts, in place at its frozen index; set
         * changes stay pending (new tools load through the deferred
         * index, gone tools stay execution-gated stubs) until the
         * cold point rebuilds the split. Explicit exceptions keep
         * the full rebuild: deferral switched off by the user, an
         * unknown-format snapshot the user folds to adopt, and a
         * first/empty snapshot with no frozen set to protect.
         */
        internal fun mergeFold(
            existing: State?,
            chat: Boolean,
            candidatesRaw: List<ToolSchema>,
            loadedRaw: List<String>,
            searchLoadedRaw: List<String>,
            deferEnabled: Boolean,
            maxTools: Int = MAX_TOOLS,
            coldPoint: Boolean = false,
        ): State {
            val candidates = candidatesRaw
                .filter { it.name != ToolSearchTool.NAME }
                .distinctBy { it.name }
            val candidateByName = candidates.associateBy { it.name }
            val rebuilt = initial(
                existing, chat, candidates, candidateByName,
                loadedRaw.distinct(),
                searchLoadedRaw.distinct().filter {
                    STUB_NAME.matches(it) && it != ToolSearchTool.NAME
                },
                deferEnabled, maxTools, catalogComplete = true,
            )
            if (existing == null) return rebuilt
            if (!coldPoint && deferEnabled && existing.unknownVersion == null &&
                existing.attached.isNotEmpty()) {
                return mergeFoldPreservingSet(
                    existing, rebuilt, candidateByName, maxTools)
            }
            val attachedNames = rebuilt.attached.mapTo(HashSet()) { it.name }
            val known = rebuilt.knownDeferred.toMutableList()
            val knownNames = known.mapTo(HashSet()) { it.name }
            // Preserve gated stubs for loaded tools that are gone now.
            // Attached first: when a name sits in both lists, the
            // attached schema is the one that was in the prefix head.
            val searchLoaded = searchLoadedRaw.toSet()
            val loaded = loadedRaw.toSet()
            var distinctCount = (attachedNames + knownNames).size
            for (schema in existing.attached + existing.knownDeferred) {
                if (schema.name in attachedNames) continue
                if (schema.name in candidateByName) continue
                if (schema.name !in searchLoaded && schema.name !in loaded) continue
                if (schema.name in knownNames) {
                    // initial() stubs a gone loaded tool before this loop
                    // runs; the surviving real schema (attached first)
                    // replaces that generic stub in place.
                    val idx = known.indexOfFirst { it.name == schema.name }
                    if (idx >= 0 && known[idx] == stubSchema(schema.name)) {
                        known[idx] = schema
                    }
                    continue
                }
                if (distinctCount >= maxTools) break
                known += schema
                knownNames += schema.name
                distinctCount++
            }
            // Explicit fold adoption clears the unknown-version pending
            // state (persistable stays false: the newer-format file is
            // still never overwritten by this build).
            return rebuilt.copy(knownDeferred = known, unknownVersion = null)
        }

        /**
         * Plain-fold adoption preserving the attached set and order:
         * live schema content replaces in place at the frozen index,
         * gone tools keep their attached schema as gated stubs, and
         * tools the rebuilt split would newly attach (new core,
         * preload flip) join/stay in the deferred set instead, so
         * they remain loadable through tool_search while the set
         * change stays pending for a cold point. Known-deferred
         * order is likewise preserved (first-seen) so the deferred
         * index bytes do not churn at the fold either.
         */
        private fun mergeFoldPreservingSet(
            existing: State,
            rebuilt: State,
            candidateByName: Map<String, ToolSchema>,
            maxTools: Int,
        ): State {
            val attached = existing.attached.map { schema ->
                candidateByName[schema.name] ?: schema
            }
            val attachedNames = attached.mapTo(HashSet()) { it.name }
            val attachedByName = attached.associateBy { it.name }
            val known = existing.knownDeferred.map { schema ->
                // Attached form wins for a name in both lists: it is
                // the schema that sat in the prefix head.
                attachedByName[schema.name] ?: candidateByName[schema.name] ?: schema
            }.toMutableList()
            val knownNames = known.mapTo(HashSet()) { it.name }
            var distinctCount = (attachedNames + knownNames).size
            // Newly appearing tools and would-be new attachments enter
            // the deferred set in rebuilt order; nothing is dropped
            // for crossing the preload threshold in either direction.
            for (schema in rebuilt.attached + rebuilt.knownDeferred) {
                if (schema.name in attachedNames || schema.name in knownNames) continue
                if (distinctCount >= maxTools) break
                known += schema
                knownNames += schema.name
                distinctCount++
            }
            return existing.copy(
                deferralActive = rebuilt.deferralActive || existing.deferralActive,
                attached = attached,
                knownDeferred = known,
            )
        }

        private fun initial(
            existing: State?,
            chat: Boolean,
            candidates: List<ToolSchema>,
            candidateByName: Map<String, ToolSchema>,
            loaded: List<String>,
            searchLoaded: List<String>,
            deferEnabled: Boolean,
            maxTools: Int,
            catalogComplete: Boolean = true,
        ): State {
            val persistable = existing?.persistable ?: true
            val attached = ArrayList<ToolSchema>()
            val knownDeferred = ArrayList<ToolSchema>()
            var active = false

            if (deferEnabled) {
                // Incomplete catalog (MCP still connecting): never preload.
                // Preload-vs-core would otherwise depend on connect
                // timing and rewrite the head on rebuild.
                val split = DeferredTools.splitLoaded(candidates, loaded, chat,
                    allowPreload = catalogComplete)
                attached += split.attached
                active = true
                // Only tools the split actually deferred join the index
                // set, in sorted order; a preloaded catalog indexes
                // nothing. Later discoveries append in first-seen order.
                knownDeferred += split.deferred.sortedBy { it.name }
            } else {
                attached += candidates.sortedBy { it.name }
            }

            // Tools loaded before this snapshot existed whose schema is
            // gone: gated stubs in the deferred set, never attached.
            // Their presence proves tool-search loading was active.
            val missingLoaded = searchLoaded.filter {
                it !in candidateByName && attached.none { schema -> schema.name == it } &&
                    knownDeferred.none { schema -> schema.name == it }
            }
            if (missingLoaded.isNotEmpty()) {
                if (deferEnabled && attached.none { it.name == ToolSearchTool.NAME }) {
                    attached += ToolSearchTool.SCHEMA
                }
                if (deferEnabled) active = true
                missingLoaded.forEach { name -> knownDeferred += stubSchema(name) }
            }

            // Cap must never drop tool_search while deferral claims
            // active, nor the missing-loaded stubs: they are reserved
            // first and displace the tail instead. Displaced tools
            // rejoin via the deferred index on the next merge, gated
            // and loadable. Output order stays the original order.
            val distinctAttached = attached.distinctBy { it.name }
            val distinctKnown = knownDeferred.distinctBy { it.name }
            val reserved = HashSet<String>()
            if (distinctAttached.any { it.name == ToolSearchTool.NAME }) {
                reserved += ToolSearchTool.NAME
            }
            reserved += missingLoaded
            val kept = HashSet<String>()
            for (schema in distinctAttached + distinctKnown) {
                if (schema.name in reserved && kept.size < maxTools) kept += schema.name
            }
            for (schema in distinctAttached + distinctKnown) {
                if (kept.size >= maxTools) break
                kept += schema.name
            }
            val attachedCapped = distinctAttached.filter { it.name in kept }
            val knownCapped = distinctKnown.filter { it.name in kept }
            return State(
                chat = chat,
                deferralActive = active,
                attached = attachedCapped,
                knownDeferred = knownCapped,
                persistable = persistable,
                unknownVersion = existing?.unknownVersion,
            )
        }
    }
}
