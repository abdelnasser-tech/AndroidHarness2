package com.androidharness.app.data

import com.androidharness.app.core.ImagePayloadValidator
import com.androidharness.app.core.ProviderImageEviction
import java.io.File

/**
 * Per-chat record of image slots a provider rejected with an
 * invalid-image HTTP 400, kept beside the stored images. Future
 * turns replay the eviction by payload hash instead of resending
 * the same bytes and failing again; the original image file and
 * its DB ref are never deleted, only the provider-bound working
 * copy omits the slot and carries the stored placeholder.
 *
 * One file per chat, named by the session id hash so no raw id
 * lands on disk. Lines are `payloadHash<TAB>occurrence<TAB>placeholder`;
 * the first record for a slot wins, so the placeholder a retry
 * first sent is the placeholder every later turn replays.
 */
class ProviderImageEvictionStore(private val imagesDir: File) {

    private fun file(sessionId: String): File =
        File(File(imagesDir, DIR),
            ImagePayloadValidator.sha256(sessionId.toByteArray()) + ".txt")

    fun load(sessionId: String): List<ProviderImageEviction> {
        val file = file(sessionId)
        if (!file.isFile) return emptyList()
        val raw = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        val seen = mutableSetOf<Pair<String, Int>>()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 3) return@mapNotNull null
            val hash = parts[0].trim().lowercase()
            val occurrence = parts[1].trim().toIntOrNull() ?: return@mapNotNull null
            val placeholder = parts[2].trim()
            if (!HASH.matches(hash) || occurrence < 0 ||
                placeholder.isEmpty() || placeholder.length > MAX_PLACEHOLDER ||
                !seen.add(hash to occurrence)) null
            else ProviderImageEviction(hash, occurrence, placeholder)
        }.toList()
    }

    /**
     * Persist [eviction] for [sessionId]. Returns true when the
     * slot is recorded after the call (newly written or already
     * present with its first placeholder kept).
     */
    fun record(sessionId: String, eviction: ProviderImageEviction): Boolean {
        require(HASH.matches(eviction.payloadHash.lowercase())) { "bad payload hash" }
        require(eviction.occurrence >= 0) { "bad occurrence" }
        require(eviction.placeholder.isNotBlank() &&
            eviction.placeholder.length <= MAX_PLACEHOLDER &&
            eviction.placeholder.none { it == '\t' || it == '\n' || it == '\r' }) {
            "bad placeholder"
        }
        synchronized(LOCK) {
            val existing = load(sessionId)
            if (existing.any {
                    it.payloadHash == eviction.payloadHash.lowercase() &&
                        it.occurrence == eviction.occurrence
                }) return true
            val next = existing + eviction.copy(
                payloadHash = eviction.payloadHash.lowercase())
            AtomicFileWrite.writeBytes(file(sessionId),
                next.joinToString("\n", postfix = "\n") {
                    "${it.payloadHash}\t${it.occurrence}\t${it.placeholder}"
                }.toByteArray())
            return true
        }
    }

    /** Session deletion only: drop the chat's eviction record. */
    fun delete(sessionId: String) {
        synchronized(LOCK) { runCatching { file(sessionId).delete() } }
    }

    /** Fork/copy inheritance: the copy replays the same evicted slots. */
    fun copySession(fromId: String, toId: String) {
        if (fromId == toId) return
        synchronized(LOCK) {
            val source = load(fromId)
            if (source.isEmpty()) return
            val existing = load(toId)
            val known = existing.map { it.payloadHash to it.occurrence }.toSet()
            val merged = existing + source.filter {
                (it.payloadHash to it.occurrence) !in known
            }
            if (merged.size == existing.size) return
            AtomicFileWrite.writeBytes(file(toId),
                merged.joinToString("\n", postfix = "\n") {
                    "${it.payloadHash}\t${it.occurrence}\t${it.placeholder}"
                }.toByteArray())
        }
    }

    companion object {
        const val DIR = "provider-evictions"
        private const val MAX_PLACEHOLDER = 512
        private val HASH = Regex("[0-9a-f]{64}")
        // Instances are created per call site; serialize file
        // read-modify-write across all of them in this process.
        private val LOCK = Any()
    }
}
