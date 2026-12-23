package com.androidharness.app.llm

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Small persisted key/value state for cache routing decisions that must
 * survive process death: cache-field downgrade levels and the saved-key
 * id that last served a sticky scope. Values are routing metadata only.
 * Callers must never store an API key value, a raw session id, prompt
 * text, or message text here; sticky scopes are hashed before they
 * become store keys and only the saved-key id is kept as the value.
 *
 * Installed from the app startup path that already hands a Context to
 * this package (ModelsDev.load / refresh). Before install, and in unit
 * tests that never install a file, it is an in-memory map with
 * identical semantics, so provider code never branches on it.
 *
 * Persistence is debounced off the monitor lock: put/remove update the
 * in-memory map under the lock, capture a snapshot, and schedule one
 * coalesced write [PERSIST_DEBOUNCE_MS] later on a single daemon
 * thread. The old shape rewrote the whole file synchronously inside
 * @Synchronized on every mutation, so a slow filesystem stalled every
 * reader behind disk I/O, and runCatching swallowed write failures so
 * degraded durability was invisible. Writes are generation-ordered (a
 * stale scheduled write never overwrites a newer flush), failures are
 * logged, and [flushPersist] forces a synchronous write for critical
 * paths: install merge, explicit prefix resets, test teardown. A
 * process death inside the debounce window loses at most the last
 * routing hint, which re-learns on the next request; that is the
 * deliberate trade for never blocking a request on disk.
 */
internal object CacheStateStore {
    private const val TAG = "CacheStateStore"
    private const val FILE_NAME = "cache-state-v1.tsv"
    private const val MAX_ENTRIES = 512
    internal const val PERSIST_DEBOUNCE_MS = 250L

    private data class Entry(val value: String, val updatedAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    @Volatile private var file: File? = null

    // Generations only increase, including across clearForTest, so a
    // scheduled write from before a clear cannot resurrect cleared
    // state into a later install's file.
    private val persistLock = Any()
    private var persistGeneration = 0L
    private var lastWrittenGeneration = 0L
    private var scheduledPersist: ScheduledFuture<*>? = null
    private val persistExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cache-state-persist").apply { isDaemon = true }
    }

    /** Idempotent: the first install wins, later calls keep the same file. */
    @Synchronized
    fun install(context: Context) {
        if (file != null) return
        installFile(File(context.filesDir, FILE_NAME))
    }

    internal fun installFile(target: File) {
        synchronized(this) {
            if (file == target) return
            file = target
            val loaded = try {
                read(target)
            } catch (e: Exception) {
                Log.w(TAG, "cache state read failed, starting empty: ${e.message}", e)
                emptyMap()
            }
            // Anything recorded before install (a request that raced
            // startup) is newer than disk and wins; the merged map is
            // written back synchronously below.
            loaded.forEach { (key, entry) -> entries.putIfAbsent(key, entry) }
        }
        // Critical write: the merge is durable before startup proceeds.
        flushPersist()
    }

    fun get(key: String): String? = entries[key]?.value

    fun getFresh(key: String, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()): String? =
        entries[key]?.takeIf { nowMs - it.updatedAtMs in 0..maxAgeMs }?.value

    fun snapshot(): Map<String, String> = entries.mapValues { it.value.value }

    @Synchronized
    fun put(key: String, value: String, nowMs: Long = System.currentTimeMillis()) {
        entries[key] = Entry(value, nowMs)
        pruneLocked()
        schedulePersistLocked()
    }

    @Synchronized
    fun remove(key: String) {
        if (entries.remove(key) != null) schedulePersistLocked()
    }

    internal fun removePrefix(prefix: String) {
        val removed = synchronized(this) {
            val keys = entries.keys.filter { it.startsWith(prefix) }
            if (keys.isEmpty()) {
                false
            } else {
                keys.forEach { entries.remove(it) }
                schedulePersistLocked()
                true
            }
        }
        // Explicit resets are critical: a process death right after
        // must not resurrect cleared state.
        if (removed) flushPersist()
    }

    /**
     * Synchronously write the current snapshot, cancelling any pending
     * debounced write. Never throws; failures are logged and the
     * in-memory state stays authoritative for this process.
     */
    internal fun flushPersist() {
        val (target, snapshot, generation) = synchronized(this) {
            scheduledPersist?.cancel(false)
            scheduledPersist = null
            Triple(file, HashMap(entries), ++persistGeneration)
        }
        if (target != null) writeSnapshot(target, snapshot, generation)
    }

    /** Test-only: drop all state and detach the file. */
    internal fun clearForTest() {
        // Flush first so simulating process death by clearing and
        // reinstalling the same file sees every prior write.
        flushPersist()
        synchronized(this) {
            entries.clear()
            file = null
            persistGeneration++
        }
    }

    private fun pruneLocked() {
        if (entries.size <= MAX_ENTRIES) return
        entries.entries.sortedBy { it.value.updatedAtMs }
            .take(entries.size - MAX_ENTRIES)
            .forEach { entries.remove(it.key) }
    }

    /** Caller holds the monitor. Coalesces bursts into one write. */
    private fun schedulePersistLocked() {
        val target = file ?: return
        val snapshot = HashMap(entries)
        val generation = ++persistGeneration
        scheduledPersist?.cancel(false)
        scheduledPersist = persistExecutor.schedule(
            { writeSnapshot(target, snapshot, generation) },
            PERSIST_DEBOUNCE_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * Write-then-rename so a crash mid-write keeps the old file.
     * Serialized on [persistLock] (never the store monitor, so readers
     * never wait on disk) and generation-checked so a stale debounced
     * snapshot cannot overwrite a newer flush.
     */
    private fun writeSnapshot(target: File, snapshot: Map<String, Entry>, generation: Long) {
        synchronized(persistLock) {
            if (generation <= lastWrittenGeneration) return
            try {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, target.name + ".tmp")
                tmp.writeText(snapshot.entries.sortedBy { it.key }.joinToString("\n") { (key, entry) ->
                    "${encode(key)}\t${encode(entry.value)}\t${entry.updatedAtMs}"
                })
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
                lastWrittenGeneration = generation
            } catch (e: Exception) {
                Log.w(TAG, "cache state persist failed, routing hints may not survive restart: ${e.message}", e)
            }
        }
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

    private fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decode(value: String): String? = runCatching {
        String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }.getOrNull()
}
