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
    private val maxEntriesPerSession: Int = MAX_ENTRIES_PER_SESSION,
    private val maxEntryBytes: Long = MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
) {
    init {
        require(maxSessions > 0 && maxEntriesPerSession > 0)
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
    private data class Pinned(val inputs: SystemKeyInputs, val text: String, val key: String)
    private val pinned = object : LinkedHashMap<String, Pinned>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pinned>) =
            size > maxSessions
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
            // alone; compaction fold adopts pending tool schemas but
            // deliberately does not rebuild the frozen system.
            templateVersion = "",
        )
        // Inputs that never enter this kind's system text must not
        // rebuild it. Chat text ignores caveman, pinned instructions,
        // skills, project config, repo map, and workspace path. Code
        // text ignores search depth and image frequency.
        return if (inputs.isChat) base.copy(
            cavemanIntensity = "",
            cavemanWenyan = false,
            pinnedInstructions = "",
            repoMapEnabled = false,
            workspaceDisplayPath = "",
        ) else base.copy(
            searchDepth = "",
            imageFrequency = "",
        )
    }

    private fun volatileOnlyChange(a: SystemKeyInputs, b: SystemKeyInputs): Boolean =
        blankVolatile(a) == blankVolatile(b)

    /** Key with volatile inputs blanked: equality means deferral applies. */
    private fun nonVolatileKey(inputs: SystemKeyInputs): String =
        buildKey(blankVolatile(inputs))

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
        val pinnedHit = synchronized(lock) {
            pinned[sessionId]?.takeIf { volatileOnlyChange(it.inputs, inputs) }
        }
        if (pinnedHit != null) {
            if (dir != null) withContext(Dispatchers.IO) {
                // Refresh last-used on every serve path so a deferral
                // hit migrates the record and prune protection follows
                // the bytes actually served.
                writeLastUsed(sessionId, pinnedHit.key, inputs)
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
        val key = nonVolatileKey(inputs)
        val legacyKey = buildKey(inputs)
        val expectedGeneration = generation(sessionId)
        var legacyMemoryHit = false
        val memoryHit = synchronized(lock) {
            val byKey = entries[sessionId]
            (byKey?.get(key) ?: byKey?.get(legacyKey)?.also {
                legacyMemoryHit = true
                byKey.remove(legacyKey)
                byKey[key] = it
            })?.also {
                pinned[sessionId] = Pinned(inputs, it, key)
            }
        }
        if (memoryHit != null) {
            if (dir != null) withContext(Dispatchers.IO) {
                if (legacyMemoryHit) {
                    writeDisk(sessionId, key, memoryHit, expectedGeneration)
                }
                writeLastUsed(sessionId, key, inputs)
            }
            return memoryHit
        }

        val root = dir
        if (root != null) {
            val fromDisk = withContext(Dispatchers.IO) {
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
                    readLastUsed(sessionDir(root, sessionId), inputs.isChat)
                        ?.takeIf { it.kind == inputs.isChat &&
                            (it.nonVolatileKey == null ||
                                it.nonVolatileKey == key ||
                                it.nonVolatileKey == legacyNonVolatileKey(inputs)) }
                        ?.let { lastUsed ->
                            readDisk(sessionId, lastUsed.key)?.also { text ->
                                // Migrate the deferral hit to the canonical
                                // key so a later toggle-back finds it even
                                // after last-used moves to another setting.
                                if (lastUsed.key != key) {
                                    writeDisk(sessionId, key, text, expectedGeneration)
                                    if (entryFile(root, sessionId, key).isFile) {
                                        entryFile(root, sessionId, lastUsed.key).delete()
                                    }
                                }
                                writeLastUsed(sessionId, key, inputs)
                            }
                        }
                }
            }
            if (fromDisk != null && generationCurrent(sessionId, expectedGeneration)) {
                synchronized(lock) {
                    val byKey = entries.getOrPut(sessionId) { LinkedHashMap() }
                    byKey[key]?.let { return it }
                    byKey[key] = fromDisk
                    trimToSessionCap(byKey)
                    pinned[sessionId] = Pinned(inputs, fromDisk, key)
                }
                return fromDisk
            }
        }

        val text = build()
        // A concurrent build for the same inputs may have landed while
        // this one ran. First text wins, so every caller in the session
        // sends byte-identical system bytes instead of flip-flopping
        // between two snapshots of the same inputs.
        val winner = synchronized(lock) {
            if (!generationCurrentLocked(sessionId, expectedGeneration)) return@synchronized null
            val byKey = entries.getOrPut(sessionId) { LinkedHashMap() }
            byKey[key]?.let { return@synchronized it }
            byKey[key] = text
            trimToSessionCap(byKey)
            text
        } ?: return text.also { synchronized(lock) { pinned[sessionId] = Pinned(inputs, it, key) } }
        if (winner === text && dir != null) {
            withContext(Dispatchers.IO) {
                writeDisk(sessionId, key, text, expectedGeneration)
                if (generationCurrent(sessionId, expectedGeneration)) {
                    writeLastUsed(sessionId, key, inputs)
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
                    trimToSessionCap(byKey)
                }
                return fromDisk
            }
        }
        val winner = synchronized(lock) {
            val byKey = pins.getOrPut(sessionId) { LinkedHashMap() }
            byKey[key]?.let { return@synchronized it }
            byKey[key] = text
            trimToSessionCap(byKey)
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
                }
            }
        }
        return winner
    }

    private fun trimToSessionCap(byKey: LinkedHashMap<String, String>) {
        while (byKey.size > maxEntriesPerSession) {
            byKey.remove(byKey.keys.first())
        }
    }

    /** Session deletion only. Drops memory and disk entries for [sessionId]. */
    fun invalidate(sessionId: String) {
        synchronized(lock) {
            entries.remove(sessionId)
            pinned.remove(sessionId)
            pins.remove(sessionId)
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
            pins.clear()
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

    private data class LastUsed(val key: String, val kind: Boolean, val nonVolatileKey: String?)

    private fun lastUsedName(isChat: Boolean): String =
        if (isChat) "last-used-chat.txt" else "last-used-code.txt"

    /** Last-used entry key, kind, and non-volatile key (v2 records). */
    private fun readLastUsed(session: File, isChat: Boolean? = null): LastUsed? = runCatching {
        val file = listOfNotNull(
            isChat?.let { File(session, lastUsedName(it)) },
            File(session, LAST_USED_NAME),
        ).firstOrNull { it.isFile } ?: return null
        val parts = file.readText(Charsets.US_ASCII).trim().split(' ')
        if (parts.size !in 2..3 || !parts[0].matches(Regex("[0-9a-f]{64}"))) return null
        val kind = when (parts[1]) {
            "chat" -> true
            "code" -> false
            else -> return null
        }
        val nonVolatile = parts.getOrNull(2)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        if (parts.size == 3 && nonVolatile == null) return null
        LastUsed(parts[0], kind, nonVolatile)
    }.getOrNull()

    private fun writeLastUsed(sessionId: String, key: String, inputs: SystemKeyInputs) {
        val root = dir ?: return
        runCatching {
            val session = sessionDir(root, sessionId)
            // Oversized entries stay memory-only; never point last-used
            // at a file that does not exist.
            if (!entryFile(root, sessionId, key).isFile) return
            session.mkdirs()
            val target = File(session, lastUsedName(inputs.isChat))
            val tmp = File(session, "${target.name}.tmp-${System.nanoTime()}")
            try {
                tmp.writeText("$key ${if (inputs.isChat) "chat" else "code"} ${nonVolatileKey(inputs)}\n",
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
        fun lastUsedFiles(session: File): List<File> =
            listOf(true, false).mapNotNull { kind ->
                readLastUsed(session, kind)?.let { File(session, "${it.key}.frozen") }
            }
        val allLastUsed = sessionDirs(root).flatMap { lastUsedFiles(it) }
            .map { it.absolutePath }.toSet()
        val activeLastUsed = sessionDirs(root)
            .filter { it.absolutePath in activeSessionDirs }
            .flatMap { lastUsedFiles(it) }
            .map { it.absolutePath }.toSet()
        fun protectionRank(file: File): Int = when {
            file.absolutePath == keep.absolutePath -> 3
            file.absolutePath in activeLastUsed -> 2
            file.absolutePath in allLastUsed -> 1
            else -> 0
        }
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
                    .minWithOrNull(compareBy({ protectionRank(it) }, { it.lastModified() }))
                    ?: break
                victim.delete()
                files.remove(victim)
            }
        }
        // Sessions, inactive before active, then by most recent entry.
        var sessions = sessionDirs(root)
        while (sessions.size > maxSessions) {
            val victim = sessions
                .filter { keep.parentFile != it }
                .minWithOrNull(compareBy(
                    { if (it.absolutePath in activeSessionDirs) 1 else 0 },
                    { session ->
                        entryFiles(session).maxOfOrNull { it.lastModified() }
                            ?: session.lastModified()
                    },
                )) ?: break
            victim.deleteRecursively()
            sessions = sessionDirs(root)
        }
        // Total bytes across all sessions.
        while (true) {
            val files = sessionDirs(root).flatMap { entryFiles(it) }
            if (files.sumOf { it.length() } <= maxTotalBytes) break
            val victim = files
                .filter { it.absolutePath != keep.absolutePath }
                .minWithOrNull(compareBy({ protectionRank(it) }, { it.lastModified() }))
                ?: break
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
        const val MAX_ENTRIES_PER_SESSION = 8
        const val MAX_ENTRY_BYTES = 2L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024

        /**
         * Frozen prompt template version, passed in SystemKeyInputs.
         * Bump on any change to the frozen system text or its section
         * structure. Existing sessions defer the bump and keep exact
         * bytes across update (intentional template drift; see
         * blankVolatile); new sessions and intentional non-volatile
         * rebuilds adopt it. A critical prompt fix must pair the
         * bump with a non-volatile key change or explicit
         * invalidation to reach warm chats.
         */
        // 4: project prompt gains the enabled-plugin inventory section.
        const val TEMPLATE_VERSION = "4"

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

        fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

        internal fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
