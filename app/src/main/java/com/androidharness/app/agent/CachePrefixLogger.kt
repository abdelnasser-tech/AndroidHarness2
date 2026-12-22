package com.androidharness.app.agent

import android.util.Log
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ToolSchema
import java.io.File
import java.util.Collections

/**
 * Prompt-cache diagnostics, DEBUG-gated: does nothing unless
 * `adb shell setprop log.tag.CachePrefix DEBUG` (or a debug build enables
 * the tag). Adapted from PR #78 Step 0.
 *
 * Logs per request: system section hashes, tool-list hash, message hashes,
 * and the first element that changed vs the previous request in the session
 * (firstDiff=system§…, tools, toolsAppend, msg[N], append, msgCount,
 * compaction, shrink, imageEvicted, or a firstRequest label). Usage lines
 * add cached/input and hit%. No prompt text, user data, or credentials are
 * logged, only truncated SHA-256 hashes and counts.
 *
 * Snapshot rules:
 * - Only the stable history is snapshotted. Ephemeral volatile-tail
 *   messages are stripped before hashing and diffing, so a changed tail
 *   can never masquerade as a history rewrite, and a strict-prefix
 *   extension diffs as "append", not as a mutation at the tail index.
 * - Kinds are separate slots. A keepalive ping diffs against the main
 *   snapshot but never overwrites it, in memory or on disk, so the next
 *   main request still diffs against the last main request actually sent.
 * - [record] with supersede=true re-describes the same request after the
 *   list actually sent changed (auto-compaction folded the history after
 *   the first record). The diff is then computed against the last request
 *   before the superseded record, not against a list that never went out.
 * - A caller that knows why early history was rewritten passes
 *   changeLabel (compaction, shrink, imageEvicted); it replaces the
 *   generic msg[N] or tools label, but never a truthful none or append.
 *
 * Hash reconciliation (K5 vs K10): this diagnostic snapshot hashes tools
 * in wire order, names included, because it must detect any byte change
 * on the wire. The Meta routing prefixHash in [CacheDiagnostics] is the
 * opposite: full frozen system only, tool names excluded, so deferred
 * loading or filtering cannot re-route the key. Do not merge the two.
 */
object CachePrefixLogger {

    const val TAG = "CachePrefix"

    internal data class Snapshot(
        val sections: List<Pair<String, String>>,
        val toolsHash: String,
        /** Hashes of the stable (non-ephemeral) messages only, in order. */
        val messageHashes: List<String>,
        /** Hash of provider type, endpoint and model. Never the raw values. */
        val identityHash: String = "",
        /** Hash of the full raw system prompt, in order, duplicates included. */
        val systemHash: String = "",
        /** Per-tool hashes in wire order; empty for legacy snapshots. */
        val toolHashes: List<String> = emptyList(),
    )

    /**
     * One kind's slot for a session. [previous] is the snapshot before
     * [current], kept so a superseding re-record can diff against the last
     * request that actually went out. [firstBaseline] is the persisted
     * snapshot that predated the first record of this process, for the
     * same reason when [previous] does not exist yet.
     */
    private data class Slot(
        val current: Snapshot,
        val previous: Snapshot?,
        val firstBaseline: Snapshot?,
    )

    private val slots: MutableMap<String, Slot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Slot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Slot>) = size > 64
        },
    )
    private val requestCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val lastDiffs = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Hash-only main snapshots survive process restart and app update, so
    // the first request of a known chat is not mislabeled a brand-new
    // session. Section headings and message text never persist, only
    // truncated hashes. Keepalive snapshots never persist.
    private val persisted: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Snapshot>) = size > 32
        },
    )
    @Volatile private var storeFile: File? = null

    fun init(context: android.content.Context) {
        val file = File(context.filesDir, "cache-prefix-snapshots.tsv")
        storeFile = file
        runCatching {
            if (!file.exists()) return
            file.readLines().take(64).forEach { line ->
                val parts = line.split("\t")
                // Only the current 7-column format. Legacy rows hashed the
                // ephemeral tail into the message list, so diffing against
                // one would invent a history mutation; dropping the row
                // yields an honest firstRequestNoSnapshot instead.
                if (parts.size != 7) return@forEach
                val sessionHash = parts[0].takeIf { it.matches(Regex("[0-9a-f]{16}")) } ?: return@forEach
                persisted[sessionHash] = Snapshot(
                    sections = parts[3].split(",").filter { it.isNotBlank() }.map { "" to it },
                    toolsHash = parts[2],
                    messageHashes = parts[4].split(",").filter { it.isNotBlank() }.take(2000),
                    identityHash = parts[1],
                    systemHash = parts[5],
                    toolHashes = parts[6].split(",").filter { it.isNotBlank() }.take(2000),
                )
            }
        }
    }

    private fun persist() {
        val file = storeFile ?: return
        runCatching {
            val text = synchronized(persisted) {
                persisted.entries.joinToString("\n") { (sessionHash, snap) ->
                    listOf(sessionHash, snap.identityHash, snap.toolsHash,
                        snap.sections.joinToString(",") { it.second },
                        snap.messageHashes.take(2000).joinToString(","),
                        snap.systemHash,
                        snap.toolHashes.take(2000).joinToString(",")).joinToString("\t")
                }
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(file)
        }
    }

    /**
     * Label for a request with no in-memory predecessor. Distinguishes a
     * genuinely new chat from an app restart, a provider or protocol
     * switch, and a prefix that changed while the app was gone. A pure
     * append since the persisted snapshot is a restart, not a change.
     */
    internal fun firstRequestLabel(
        persistedSnapshot: Snapshot?,
        current: Snapshot,
        messages: List<ChatMessage>,
    ): String {
        if (persistedSnapshot == null) {
            val hasPriorHistory = messages.any {
                !it.ephemeral && (it.role == Role.ASSISTANT || it.role == Role.TOOL)
            }
            return if (hasPriorHistory) "firstRequestNoSnapshot" else "firstRequestNewChat"
        }
        if (persistedSnapshot.identityHash.isNotBlank() && current.identityHash.isNotBlank() &&
            persistedSnapshot.identityHash != current.identityHash) return "firstRequestProviderSwitch"
        val diff = firstDiff(persistedSnapshot, current, messages)
        return if (diff == "none" || diff == "append") "firstRequestRestart"
        else "firstRequestPrefixChanged"
    }

    /** Sanitized firstDiff label of the session's latest request of [kind]. */
    fun lastFirstDiff(sessionId: String, kind: String = "main"): String? =
        lastDiffs[slotKey(sessionId, kind)]

    private fun slotKey(sessionId: String, kind: String): String {
        // main, code, and chat are one session prefix in three modes;
        // every other class gets its own slot so it cannot overwrite it.
        val cls = kind.lowercase().takeIf { it in CacheDiagnostics.CACHE_CLASSES }
        val slot = if (cls == null || cls in setOf("main", "code", "chat")) "main" else cls
        return sessionId + "\u0000" + slot
    }

    private fun enabled(): Boolean = Log.isLoggable(TAG, Log.DEBUG)

    /**
     * Records the request about to be sent and returns the sanitized
     * firstDiff label for its usage row. [kind] is the cache class slot:
     * "main" (also code/chat turns, which share the session prefix) or
     * "keepalive", which diffs against main without overwriting it.
     * [changeLabel] is one of CacheDiagnostics.CHANGE_LABELS when the
     * caller knows early history was rewritten on purpose. [supersede]
     * re-describes the previous record of the same request instead of
     * counting a new one, diffing against the request before it.
     */
    fun record(
        sessionId: String,
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
        kind: String = "main",
        changeLabel: String? = null,
        supersede: Boolean = false,
    ): String {
        // Always computed so the label can persist on the usage row in
        // release builds; only the log line stays DEBUG-gated. Hashes and
        // counts only, and the stored label is sanitized (a raw system
        // firstDiff embeds a prompt heading, which must never persist).
        val label = changeLabel?.takeIf { it in CacheDiagnostics.CHANGE_LABELS }
        val key = slotKey(sessionId, kind)
        val isKeepalive = key.endsWith("\u0000keepalive")
        val current = snapshot(systemPrompt, tools, messages, identity)
        val sessionHash = hash(sessionId)
        val (req, diff) = synchronized(slots) {
            var requestNumber = 1
            val slot = slots[key]
            val baseline: Snapshot?
            val firstBaseline: Snapshot?
            when {
                isKeepalive -> {
                    // Diff against the main prefix the ping is meant to
                    // keep warm; the main slot and persisted row stay put.
                    baseline = slots[slotKey(sessionId, "main")]?.current ?: persisted[sessionHash]
                    firstBaseline = persisted[sessionHash]
                    slots[key] = Slot(current, slot?.current, firstBaseline)
                    requestNumber = requestCounts.merge(key, 1, Int::plus) ?: 1
                }
                supersede && slot != null -> {
                    baseline = slot.previous
                    firstBaseline = slot.firstBaseline
                    slots[key] = Slot(current, slot.previous, slot.firstBaseline)
                    requestNumber = requestCounts[key] ?: 1
                }
                else -> {
                    baseline = slot?.current
                    firstBaseline = if (slot == null) persisted[sessionHash] else slot.firstBaseline
                    slots[key] = Slot(current, baseline, firstBaseline)
                    requestNumber = requestCounts.merge(key, 1, Int::plus) ?: 1
                }
            }
            val rawDiff = when {
                baseline != null && baseline.identityHash.isNotBlank() &&
                    current.identityHash.isNotBlank() &&
                    baseline.identityHash != current.identityHash -> "firstRequestProviderSwitch"
                baseline != null -> firstDiff(baseline, current, messages).let { raw ->
                    // A known rewrite explains the generic label; a stable
                    // or append-only prefix stays truthful even if the
                    // caller expected a rewrite that did not happen.
                    if (label != null && raw != "none" && raw != "append") label else raw
                }
                // A known rewrite (compaction fold, hygiene batch) is
                // still the truth when no snapshot survived the restart.
                // Reporting firstRequestNoSnapshot for the first main
                // request after compaction hid the fold behind a generic
                // restart label.
                label != null -> label
                else -> firstRequestLabel(firstBaseline, current, messages)
            }
            requestNumber to rawDiff
        }
        // Only the main slot persists; keepalive, subagent, compaction,
        // and every other class must not overwrite the main snapshot a
        // restarted process will diff its first main request against.
        if (key == slotKey(sessionId, "main")) {
            persisted[sessionHash] = current
            persist()
        }
        val sanitized = CacheDiagnostics.sanitizeFirstDiff(diff) ?: diff
        lastDiffs[key] = sanitized
        if (enabled()) {
            val stable = messages.count { !it.ephemeral }
            // Ephemeral tail and reasoning-state diagnostics: sizes and
            // hashes only. The tail is excluded from the snapshot, so
            // without this a growing volatile tail is invisible when a
            // hit rate drops; reasoning presence/digest shows whether
            // replayed thinking state changed between requests.
            val tail = messages.filter { it.ephemeral }
            val tailChars = tail.sumOf { it.text.length }
            val tailHash = if (tail.isEmpty()) "-" else hash(tail.joinToString("\u0000") { it.text })
            val reasoning = messages.filter {
                it.thinking.isNotEmpty() || it.generation.state?.items?.isNotEmpty() == true
            }
            val reasoningHash = if (reasoning.isEmpty()) "-" else hash(
                reasoning.joinToString("\u0000") { message ->
                    message.thinking.length.toString() + ":" +
                        (message.generation.state?.items?.joinToString(",") { it.toString() } ?: "")
                },
            )
            Log.d(TAG, "session=${sessionId.take(8)} kind=${key.substringAfter('\u0000')} req=$req " +
                "sections=${current.sections.size} tools=${tools.size} msgs=$stable firstDiff=$diff " +
                "tailMsgs=${tail.size} tailChars=$tailChars tailHash=$tailHash " +
                "reasoningMsgs=${reasoning.size} reasoningHash=$reasoningHash")
        }
        return sanitized
    }

    fun recordUsage(sessionId: String, cachedTokens: Int, inputTokens: Int, kind: String = "main") {
        if (!enabled()) return
        val req = requestCounts[slotKey(sessionId, kind)] ?: return
        val pct = if (inputTokens > 0) cachedTokens * 100 / inputTokens else -1
        Log.d(TAG, "session=${sessionId.take(8)} req=$req usage cached=$cachedTokens input=$inputTokens hit=$pct%")
    }

    fun clearSession(sessionId: String) {
        synchronized(slots) { slots.keys.removeIf { it.startsWith(sessionId + "\u0000") } }
        requestCounts.keys.removeIf { it.startsWith(sessionId + "\u0000") }
        lastDiffs.keys.removeIf { it.startsWith(sessionId + "\u0000") }
        persisted.remove(hash(sessionId))
        persist()
    }

    /**
     * Change label for a ContextHygiene stepped batch, from the working
     * list before and after shrinkToolResults. Null when the batch did
     * not rewrite early history, so the caller passes no label and the
     * diff stays append or none. Tool truncation wins over image
     * eviction when one batch does both; either explains the rewrite.
     * Batch sizes are ContextHygiene's business, not this label's.
     */
    fun hygieneChangeLabel(before: List<ChatMessage>, after: List<ChatMessage>): String? {
        if (before.size != after.size) return null
        var imageEvicted = false
        for (i in before.indices) {
            val old = before[i]
            val new = after[i]
            if (old.ephemeral || new.ephemeral) continue
            if (old.role == Role.TOOL && new.text.length < old.text.length) return "shrink"
            if (new.imageData.size < old.imageData.size) imageEvicted = true
        }
        return if (imageEvicted) "imageEvicted" else null
    }

    internal fun snapshot(
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
    ): Snapshot {
        // Wire order, names included: diagnostic hash, see class doc.
        val toolHashes = tools.map { tool ->
            hash(buildString {
                field(tool.name); field(tool.description); field(tool.parametersJson.toString())
            })
        }
        return Snapshot(
            sections = splitSections(systemPrompt).map { (h, body) -> h to hash(body) },
            toolsHash = hash(toolHashes.joinToString(",")),
            messageHashes = messages.filterNot { it.ephemeral }.map { messageHash(it) },
            identityHash = if (identity.isBlank()) "" else hash(canonicalIdentity(identity)),
            systemHash = hash(systemPrompt),
            toolHashes = toolHashes,
        )
    }

    /**
     * Every wire-relevant message field, length-prefixed so field
     * boundaries cannot collide. Thinking contributes presence only: its
     * text is not replayed on every wire, but a message gaining or
     * losing a thinking block is a different prefix element. Image bytes
     * contribute mime, base64 length, and a hash of the data, so an
     * evicted or swapped image diffs even when the text is unchanged.
     */
    private fun messageHash(m: ChatMessage): String = hash(buildString {
        field(m.role.name)
        field(m.ephemeral.toString())
        field(m.text)
        field(m.toolCallId)
        field(m.toolName)
        field(m.isError.toString())
        field(m.thinking.isNotEmpty().toString())
        field(m.toolCalls.size.toString())
        for (call in m.toolCalls) {
            field(call.id); field(call.name); field(call.argumentsJson)
        }
        field(m.images.size.toString())
        for (image in m.images) {
            field(image.name); field(image.mime); field(image.imageId)
            field(image.caption); field(image.width?.toString())
            field(image.height?.toString()); field(image.bytes?.toString())
            field(image.sourceUrl)
        }
        field(m.imageData.size.toString())
        for (data in m.imageData) {
            field(data.mime)
            field(data.base64.length.toString())
            field(hash(data.base64))
        }
    })

    private fun StringBuilder.field(value: String?) {
        append(value?.length ?: -1).append(':')
        if (value != null) append(value)
        append(';')
    }

    internal fun firstDiff(prev: Snapshot, current: Snapshot, messages: List<ChatMessage>): String {
        systemDiff(prev, current)?.let { return it }
        if (prev.toolsHash != current.toolsHash) {
            // Deferred tools append at the end: the shared head is intact,
            // only the tool list grew. Anything else is a tool rewrite.
            val appended = prev.toolHashes.isNotEmpty() &&
                current.toolHashes.size > prev.toolHashes.size &&
                current.toolHashes.subList(0, prev.toolHashes.size) == prev.toolHashes
            return if (appended) "toolsAppend" else "tools"
        }
        // Ephemeral tail messages never enter the snapshot, so indices
        // here are stable-history indices and the role lookup filters too.
        val stable = messages.filterNot { it.ephemeral }
        val overlap = minOf(prev.messageHashes.size, current.messageHashes.size)
        for (i in 0 until overlap) {
            if (prev.messageHashes[i] != current.messageHashes[i]) {
                val role = stable.getOrNull(i)?.role?.name ?: "?"
                return "msg[$i]($role)"
            }
        }
        // No mutation inside the overlapping prefix: growth is a pure
        // append (no history-change alarm), shrinkage is a count change
        // the caller can label compaction or shrink when it knows why.
        return when {
            current.messageHashes.size > prev.messageHashes.size -> "append"
            current.messageHashes.size < prev.messageHashes.size ->
                "msgCount(${prev.messageHashes.size}->${current.messageHashes.size})"
            else -> "none"
        }
    }

    /**
     * Ordered section comparison: duplicate headings and reordered
     * sections are visible, where a heading-keyed map hid both. The full
     * raw systemHash short-circuits the common unchanged case and catches
     * any change the section split might normalize away.
     */
    private fun systemDiff(prev: Snapshot, current: Snapshot): String? {
        if (prev.systemHash.isNotBlank() && prev.systemHash == current.systemHash) return null
        if (prev.sections.any { it.first.isBlank() }) {
            // Persisted snapshot: headings were never stored, compare the
            // ordered section hashes.
            return if (prev.sections.map { it.second } != current.sections.map { it.second }) {
                "system"
            } else if (prev.systemHash.isNotBlank() && current.systemHash.isNotBlank()) {
                "system"
            } else null
        }
        val overlap = minOf(prev.sections.size, current.sections.size)
        for (i in 0 until overlap) {
            if (prev.sections[i] != current.sections[i]) {
                return "system§${current.sections[i].first.trimStart('#').trim().take(40)}"
            }
        }
        if (prev.sections.size != current.sections.size) {
            return "system§(section-count ${prev.sections.size}->${current.sections.size})"
        }
        // Sections agree but the raw hash does not (or is missing on a
        // legacy snapshot): trust the raw hash when both sides have one.
        return if (prev.systemHash.isNotBlank() && current.systemHash.isNotBlank()) "system" else null
    }

    /**
     * Identity is "type|baseUrl|model" from callers. Canonicalize the
     * endpoint segment so equivalent spellings (case, default port,
     * trailing slash) do not read as a provider switch.
     */
    internal fun canonicalIdentity(identity: String): String {
        val parts = identity.split("|", limit = 3)
        if (parts.size != 3) return identity
        return parts[0] + "|" +
            com.androidharness.app.llm.canonicalEndpoint(parts[1]) + "|" + parts[2]
    }

    private fun hash(text: String): String = FrozenSystemCache.sha256(text).take(16)

    private fun splitSections(system: String): List<Pair<String, String>> {
        val matches = Regex("^# .+", RegexOption.MULTILINE).findAll(system).toList()
        if (matches.isEmpty()) return listOf("(preamble)" to system)
        val result = mutableListOf<Pair<String, String>>()
        if (matches.first().range.first > 0) {
            result += "(preamble)" to system.substring(0, matches.first().range.first)
        }
        matches.forEachIndexed { i, match ->
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else system.length
            result += match.value.trim() to system.substring(match.range.first, end)
        }
        return result
    }
}
