package com.androidharness.app.llm

import android.content.Context
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Small persisted key/value state for cache routing decisions that must
 * survive process death: cache-field downgrade levels and the saved-key
 * id that last served a sticky scope. Values are routing metadata only.
 * Callers must never store an API key value, a raw session id, prompt
 * text, or message text here; sticky scopes are hashed before they
 * become store keys and only the saved-key id is kept as the value.
 *
 * The store is installed from the app startup path that already hands a
 * Context to this package (ModelsDev.load / refresh). Before install,
 * and in unit tests that never install a file, it is an in-memory map
 * with identical semantics, so provider code never branches on it.
 */
internal object CacheStateStore {
    private const val FILE_NAME = "cache-state-v1.tsv"
    private const val MAX_ENTRIES = 512

    private data class Entry(val value: String, val updatedAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    @Volatile private var file: File? = null

    /** Idempotent: the first install wins, later calls keep the same file. */
    @Synchronized
    fun install(context: Context) {
        if (file != null) return
        installFile(File(context.filesDir, FILE_NAME))
    }

    @Synchronized
    internal fun installFile(target: File) {
        if (file == target) return
        file = target
        val loaded = runCatching { read(target) }.getOrDefault(emptyMap())
        // Anything recorded before install (a request that raced startup)
        // is newer than disk and wins; the merged map is written back.
        loaded.forEach { (key, entry) -> entries.putIfAbsent(key, entry) }
        persistLocked()
    }

    fun get(key: String): String? = entries[key]?.value

    fun getFresh(key: String, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()): String? =
        entries[key]?.takeIf { nowMs - it.updatedAtMs in 0..maxAgeMs }?.value

    fun snapshot(): Map<String, String> = entries.mapValues { it.value.value }

    @Synchronized
    fun put(key: String, value: String, nowMs: Long = System.currentTimeMillis()) {
        entries[key] = Entry(value, nowMs)
        pruneLocked()
        persistLocked()
    }

    @Synchronized
    fun remove(key: String) {
        if (entries.remove(key) != null) persistLocked()
    }

    @Synchronized
    internal fun removePrefix(prefix: String) {
        val keys = entries.keys.filter { it.startsWith(prefix) }
        if (keys.isEmpty()) return
        keys.forEach { entries.remove(it) }
        persistLocked()
    }

    /** Test-only: drop all state and detach the file. */
    @Synchronized
    internal fun clearForTest() {
        entries.clear()
        file = null
    }

    private fun pruneLocked() {
        if (entries.size <= MAX_ENTRIES) return
        entries.entries.sortedBy { it.value.updatedAtMs }
            .take(entries.size - MAX_ENTRIES)
            .forEach { entries.remove(it.key) }
    }

    private fun read(target: File): Map<String, Entry> {
        if (!target.exists()) return emptyMap()
        val out = mutableMapOf<String, Entry>()
        target.readLines().forEach { line ->
            val parts = line.split('\t')
            if (parts.size != 3) return@forEach
            val key = decode(parts[0]) ?: return@forEach
            val value = decode(parts[1]) ?: return@forEach
            val atMs = parts[2].toLongOrNull() ?: return@forEach
            out[key] = Entry(value, atMs)
        }
        return out
    }

    /** Caller holds the monitor. Write-then-rename so a crash mid-write keeps the old file. */
    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(entries.entries.sortedBy { it.key }.joinToString("\n") { (key, entry) ->
                "${encode(key)}\t${encode(entry.value)}\t${entry.updatedAtMs}"
            })
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decode(value: String): String? = runCatching {
        String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }.getOrNull()
}
