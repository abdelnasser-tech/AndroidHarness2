package com.androidharness.app.data

import com.androidharness.app.data.db.MemoryEntity
import java.text.Normalizer
import java.util.Locale

/** Legacy section tag. Memories are global now; SHARED is the only stored value. */
enum class MemorySection {
    CHAT, CODE, SHARED;
    companion object {
        fun fromStored(value: String?): MemorySection = entries.firstOrNull { it.name == value } ?: SHARED
    }
}

internal object MemoryAccess {
    fun enabled(settings: AppSettings, section: MemorySection): Boolean = settings.memoryEnabled && when (section) {
        MemorySection.CHAT -> settings.chatMemoryEnabled
        MemorySection.CODE -> settings.codeMemoryEnabled
        MemorySection.SHARED -> true
    }

    /** Memories are global: any section recalls the same store. Only the per-mode enable switch gates it. */
    fun canRecall(settings: AppSettings, from: MemorySection, target: MemorySection): Boolean =
        enabled(settings, from)

    /**
     * [owner] is the agent whose private memory is in use, [agent] the chat
     * agent in the conversation whatever its memory mode. A folder limited to
     * some agents ([folderAgents]) shows its shared memories only to them,
     * even to an agent that otherwise keeps a private memory.
     */
    fun belongsTo(
        memory: MemoryEntity, section: MemorySection, owner: String? = null,
        agent: String? = owner, folderAgents: Map<String, Set<String>> = emptyMap(),
    ): Boolean {
        // Global store: Chat/Code/workspace no longer partition memories.
        // Private-agent ownership and folder agent limits still apply.
        if (memory.agentId != null) return memory.agentId == owner
        val allowed = MemoryFolderAgents.allowed(memory.folder, folderAgents) ?: return owner == null
        return agent != null && agent in allowed
    }
}

internal object MemoryMatch {
    private val words = Regex("[\\p{L}\\p{N}]+")
    private val filler = setOf("a", "an", "the", "i", "my", "me", "user", "users", "is", "are", "am", "to", "of", "and", "for", "in", "on", "it", "this", "that", "please", "remember")
    fun key(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ").trim().trimEnd('.', '!', '?')
    fun tokens(text: String): Set<String> = words.findAll(key(text)).map { it.value }.filter { it !in filler }.toSet()
    fun relevance(text: String, query: String): Double {
        val terms = tokens(query)
        if (terms.isEmpty()) return 0.0
        val content = tokens(text)
        val matches = terms.intersect(content).size
        return matches.toDouble() / terms.size + if (key(query).isNotBlank() && key(text).contains(key(query))) 1.0 else 0.0
    }
    /** Token overlap of the smaller text, 0..1; 0 when either side has no content words. */
    fun overlap(a: String, b: String): Double {
        val left = tokens(a); val right = tokens(b)
        if (left.isEmpty() || right.isEmpty()) return 0.0
        return left.intersect(right).size.toDouble() / minOf(left.size, right.size)
    }

    fun similar(a: String, b: String): Boolean {
        val left = tokens(a); val right = tokens(b)
        if (left.isEmpty() || right.isEmpty()) return false
        return overlap(a, b) >= .8 && left.intersect(right).size >= 3 &&
            minOf(left.size, right.size).toDouble() / maxOf(left.size, right.size) >= .65
    }

    /**
     * The existing memory a re-save should update in place instead of
     * duplicating or blocking on the similar-memory guard: an exact match
     * first, else the most similar near-duplicate. Null means genuinely new.
     * Summaries are never targets; editing a digest stays an explicit
     * memory_id update so its other facts cannot be clobbered by a re-save.
     */
    fun dedupeTarget(candidates: List<MemoryEntity>, clean: String): MemoryEntity? {
        val pool = candidates.filter { !it.isSummary && it.consolidatedInto == null }
        pool.firstOrNull { key(it.text) == key(clean) }?.let { return it }
        return pool.filter { similar(it.text, clean) }
            .maxWithOrNull(compareBy<MemoryEntity> { overlap(it.text, clean) }.thenBy { it.updatedAt })
    }
}

/** A reviewed digest groups facts without asking a model to discard details. Originals stay in the DB. */
data class MemoryConsolidation(
    val originals: List<MemoryEntity>,
    val text: String,
) {
    val section get() = MemorySection.SHARED
    val scope get() = MemoryScope.GLOBAL
    val projectId: String? get() = null
    val agentId get() = originals.first().agentId

    companion object {
        const val MAX_CHARS = 20_000
        fun plans(memories: List<MemoryEntity>): List<MemoryConsolidation> = memories
            .filter { it.enabled && it.consolidatedInto == null && !it.isSummary }
            .groupBy { it.agentId }.values.mapNotNull { group ->
                val batch = mutableListOf<MemoryEntity>()
                for (entry in group.sortedBy { it.createdAt }) {
                    if (digest(batch + entry).length > MAX_CHARS) break
                    batch += entry
                }
                if (batch.size < 2) null else MemoryConsolidation(batch, digest(batch))
            }

        private fun digest(memories: List<MemoryEntity>): String = MemoryCategory.entries.mapNotNull { category ->
            val facts = memories.filter { it.category == category.name }.distinctBy { MemoryMatch.key(it.text) }
            if (facts.isEmpty()) null else when (category) {
                MemoryCategory.PROFILE -> "Profile"; MemoryCategory.PREFERENCE -> "Preferences"
                MemoryCategory.FACT -> "Facts"; MemoryCategory.DECISION -> "Decisions"; MemoryCategory.PROJECT -> "Project"
            } + ":\n" +
                facts.joinToString("\n") { "• ${it.text}" }
        }.joinToString("\n\n")
    }
}
