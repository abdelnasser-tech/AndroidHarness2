package com.androidharness.app.agent

import android.util.Log
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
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
 * (firstDiff=system§…, tools, msg[N], or msgCount). Usage lines add
 * cached/input and hit%. No prompt text, user data, or credentials are
 * logged, only truncated SHA-256 hashes and counts.
 */
object CachePrefixLogger {

    const val TAG = "CachePrefix"

    internal data class Snapshot(
        val sections: List<Pair<String, String>>,
        val toolsHash: String,
        val messageHashes: List<String>,
        /** Hash of provider type, endpoint and model. Never the raw values. */
        val identityHash: String = "",
    )

    private val snapshots: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Snapshot>) = size > 32
        },
    )
    private val requestCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val lastDiffs = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Hash-only snapshots survive process restart and app update, so the
    // first request of a known chat is not mislabeled a brand-new session.
    // Section headings and message text never persist, only truncated hashes.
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
                if (parts.size != 5) return@forEach
                val sessionHash = parts[0].takeIf { it.matches(Regex("[0-9a-f]{16}")) } ?: return@forEach
                persisted[sessionHash] = Snapshot(
                    sections = parts[3].split(",").filter { it.isNotBlank() }.map { "" to it },
                    toolsHash = parts[2],
                    messageHashes = parts[4].split(",").filter { it.isNotBlank() }.take(2000),
                    identityHash = parts[1],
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
                        snap.messageHashes.take(2000).joinToString(",")).joinToString("\t")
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
     * switch, and a prefix that changed while the app was gone.
     */
    internal fun firstRequestLabel(
        persistedSnapshot: Snapshot?,
        current: Snapshot,
        messages: List<ChatMessage>,
    ): String {
        if (persistedSnapshot == null) {
            val hasPriorHistory = messages.any { it.role == Role.ASSISTANT || it.role == Role.TOOL }
            return if (hasPriorHistory) "firstRequestNoSnapshot" else "firstRequestNewChat"
        }
        if (persistedSnapshot.identityHash.isNotBlank() && current.identityHash.isNotBlank() &&
            persistedSnapshot.identityHash != current.identityHash) return "firstRequestProviderSwitch"
        val diff = firstDiff(persistedSnapshot, current, messages)
        return if (diff == "none" || diff.contains("(tail)")) "firstRequestRestart"
        else "firstRequestPrefixChanged"
    }

    /** Sanitized firstDiff label of the session's latest request, for usage-row persistence. */
    fun lastFirstDiff(sessionId: String): String? = lastDiffs[sessionId]

    private fun enabled(): Boolean = Log.isLoggable(TAG, Log.DEBUG)

    fun record(
        sessionId: String,
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
    ) {
        // Always computed so the label can persist on the usage row in
        // release builds; only the log line stays DEBUG-gated. Hashes and
        // counts only, and the stored label is sanitized (a raw system
        // firstDiff embeds a prompt heading, which must never persist).
        val req = requestCounts.merge(sessionId, 1, Int::plus) ?: 1
        val current = snapshot(systemPrompt, tools, messages, identity)
        val prev = snapshots.put(sessionId, current)
        val sessionHash = hash(sessionId)
        val diff = when {
            prev != null && prev.identityHash.isNotBlank() && current.identityHash.isNotBlank() &&
                prev.identityHash != current.identityHash -> "firstRequestProviderSwitch"
            prev != null -> firstDiff(prev, current, messages)
            else -> firstRequestLabel(persisted[sessionHash], current, messages)
        }
        persisted[sessionHash] = current
        persist()
        com.androidharness.app.llm.CacheDiagnostics.sanitizeFirstDiff(diff)
            ?.let { lastDiffs[sessionId] = it }
        if (!enabled()) return
        val base = "session=${sessionId.take(8)} req=$req sections=${current.sections.size} " +
            "tools=${tools.size} msgs=${messages.size}"
        Log.d(TAG, "$base firstDiff=$diff")
    }

    fun recordUsage(sessionId: String, cachedTokens: Int, inputTokens: Int) {
        if (!enabled()) return
        val req = requestCounts[sessionId] ?: return
        val pct = if (inputTokens > 0) cachedTokens * 100 / inputTokens else -1
        Log.d(TAG, "session=${sessionId.take(8)} req=$req usage cached=$cachedTokens input=$inputTokens hit=$pct%")
    }

    fun clearSession(sessionId: String) {
        snapshots.remove(sessionId)
        requestCounts.remove(sessionId)
        lastDiffs.remove(sessionId)
        persisted.remove(hash(sessionId))
        persist()
    }

    internal fun snapshot(
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
    ): Snapshot = Snapshot(
        sections = splitSections(systemPrompt).map { (h, body) -> h to hash(body) },
        toolsHash = hash(tools.sortedBy { it.name }
            .joinToString("|") { it.name + it.description + it.parametersJson.toString() }),
        messageHashes = messages.map { m ->
            hash(m.role.name + m.text + m.toolCalls.joinToString { it.name + it.argumentsJson } +
                m.images.joinToString { it.name })
        },
        identityHash = if (identity.isBlank()) "" else hash(identity),
    )

    internal fun firstDiff(prev: Snapshot, current: Snapshot, messages: List<ChatMessage>): String {
        if (prev.sections.any { it.first.isBlank() }) {
            // Persisted snapshot: headings were never stored, compare hashes.
            if (prev.sections.map { it.second } != current.sections.map { it.second }) return "system"
        } else {
            val prevSections = prev.sections.toMap()
            for ((heading, hash) in current.sections) {
                if (prevSections[heading] != hash) {
                    return "system§${heading.trimStart('#').trim().take(40)}"
                }
            }
        }
        if (prev.sections.size != current.sections.size) {
            return "system§(section-count ${prev.sections.size}->${current.sections.size})"
        }
        if (prev.toolsHash != current.toolsHash) return "tools"
        val idx = current.messageHashes.indices.firstOrNull { i ->
            i >= prev.messageHashes.size || prev.messageHashes[i] != current.messageHashes[i]
        }
        if (idx != null) {
            val role = messages.getOrNull(idx)?.let { it.role.name + if (it.ephemeral) "(tail)" else "" } ?: "?"
            return "msg[$idx]($role)"
        }
        if (current.messageHashes.size != prev.messageHashes.size) {
            return "msgCount(${prev.messageHashes.size}->${current.messageHashes.size})"
        }
        return "none"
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
