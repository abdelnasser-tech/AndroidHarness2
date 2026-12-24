package com.androidharness.app.data

import com.androidharness.app.core.ImageData
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Freezes the first load outcome (encoded bytes or failure) per
 * remote URL for chat-context grafts.
 *
 * Grafts replay from history every turn: the same user message is
 * re-grafted with whatever the loader returns that turn. Without
 * this memo a transient failure on turn N (failure note sent, no
 * image) followed by a success on turn N+1 rewrites that earlier
 * message — image bytes appear mid-history and every token behind
 * it re-bills uncached (ember cached $0.002/1M vs input $0.07/1M).
 * The reverse flip (disk cache trimmed, host down) breaks the
 * prefix the same way. Re-encoding also re-ran JPEG+base64 for
 * every replayed graft on every turn.
 *
 * First outcome wins for the life of the entry: successes return
 * the identical [ImageData], failures stay failures. The tradeoff
 * is deliberate — a URL that failed once keeps its failure note
 * instead of silently changing already-sent history; a fresh
 * process (or LRU eviction past the bounds below) is the only
 * retry, and that restart/eviction flip remains the documented
 * residual in ChatImageContext.
 */
internal class GraftRemoteMemo(
    private val maxEntries: Int = 64,
    private val maxChars: Int = 32 * 1024 * 1024,
) {
    // Access-ordered; null value = frozen failure. Guarded by lock.
    private val entries = LinkedHashMap<String, ImageData?>(16, 0.75f, true)
    private val lock = Any()
    private var chars = 0
    // Per-URL load locks so concurrent grafts of one URL share a
    // single load/outcome instead of racing success against failure.
    private val loadLocks = ConcurrentHashMap<String, Mutex>()

    suspend fun load(url: String, loader: suspend () -> ImageData?): ImageData? {
        synchronized(lock) { if (entries.containsKey(url)) return entries[url] }
        val mutex = loadLocks.computeIfAbsent(url) { Mutex() }
        try {
            return mutex.withLock {
            synchronized(lock) { if (entries.containsKey(url)) return@withLock entries[url] }
            val outcome = loader()
            synchronized(lock) {
                // A single oversized image is still frozen (it is
                // already in the sent prefix); eviction only drops
                // older entries to make room.
                entries[url] = outcome
                chars += outcome?.base64?.length ?: 0
                val iterator = entries.entries.iterator()
                while ((entries.size > maxEntries || chars > maxChars) && iterator.hasNext()) {
                    val eldest = iterator.next()
                    if (eldest.key == url) break
                    chars -= eldest.value?.base64?.length ?: 0
                    iterator.remove()
                }
            }
            outcome
            }
        } finally {
            // Entry is stored (or loader threw) before removal, and
            // waiters recheck entries under their lock, so dropping
            // the lock cannot split one URL into two loads.
            loadLocks.remove(url, mutex)
        }
    }
}
