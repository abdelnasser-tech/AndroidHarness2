package com.androidharness.app.agent

import android.util.Log
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.llm.ToolSchema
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
    )

    private val snapshots: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Snapshot>) = size > 32
        },
    )
    private val requestCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun enabled(): Boolean = Log.isLoggable(TAG, Log.DEBUG)

    fun record(
        sessionId: String,
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
    ) {
        if (!enabled()) return
        val req = requestCounts.merge(sessionId, 1, Int::plus) ?: 1
        val current = snapshot(systemPrompt, tools, messages)
        val prev = snapshots.put(sessionId, current)
        val base = "session=${sessionId.take(8)} req=$req sections=${current.sections.size} " +
            "tools=${tools.size} msgs=${messages.size}"
        Log.d(TAG, if (prev == null) "$base firstRequest"
            else "$base firstDiff=${firstDiff(prev, current, messages)}")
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
    }

    internal fun snapshot(
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
    ): Snapshot = Snapshot(
        sections = splitSections(systemPrompt).map { (h, body) -> h to hash(body) },
        toolsHash = hash(tools.sortedBy { it.name }
            .joinToString("|") { it.name + it.description + it.parametersJson.toString() }),
        messageHashes = messages.map { m ->
            hash(m.role.name + m.text + m.toolCalls.joinToString { it.name + it.argumentsJson } +
                m.images.joinToString { it.name })
        },
    )

    internal fun firstDiff(prev: Snapshot, current: Snapshot, messages: List<ChatMessage>): String {
        val prevSections = prev.sections.toMap()
        for ((heading, hash) in current.sections) {
            if (prevSections[heading] != hash) {
                return "system§${heading.trimStart('#').trim().take(40)}"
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
