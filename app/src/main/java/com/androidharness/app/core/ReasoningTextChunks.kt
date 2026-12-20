package com.androidharness.app.core

/** Stable, bounded text layouts for the live transcript. Joining chunks preserves every character. */
internal object ReasoningTextChunks {
    private const val CHUNK_SIZE = 512

    /** Reuse all completed text layouts; only the growing tail needs new strings. */
    class Stream {
        private var previous = ""
        private var chunks: List<String> = emptyList()
        fun update(text: String): List<String> {
            if (text == previous) return chunks
            val append = text.startsWith(previous)
            val stable = if (append) chunks.dropLast(1) else emptyList()
            val offset = stable.sumOf { it.length }
            chunks = stable + split(text.substring(offset))
            previous = text
            return chunks
        }
    }

    /**
     * Display normalization for provider reasoning summaries. Detailed
     * summaries arrive as multiple parts that can repeat the same sentences
     * and concatenate without a separator ("...loader.Checked...").
     * Insert missing sentence spaces and drop exact or near-duplicate
     * sentences, preserving first-seen order and paragraph breaks.
     */
    fun normalizeSummary(text: String): String {
        if (text.isBlank()) return text
        val spaced = text.replace(Regex("([.!?])([A-Z0-9])"), "$1 $2")
        val seen = mutableListOf<String>()
        fun key(sentence: String): String =
            sentence.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        val paragraphs = spaced.split(Regex("\\n\\s*\\n")).mapNotNull { paragraph ->
            val sentences = Regex("[^.!?]+[.!?]+|[^.!?]+$").findAll(paragraph.replace(Regex("\\s+"), " ").trim())
                .map { it.value.trim() }.filter { it.isNotEmpty() }
            val kept = sentences.filter { sentence ->
                val k = key(sentence)
                if (k.isEmpty()) return@filter false
                val duplicate = seen.any { prior ->
                    prior == k || (k.length >= 24 && prior.contains(k)) ||
                        (prior.length >= 24 && k.contains(prior) && prior.length * 100 >= k.length * 85)
                }
                if (!duplicate) seen += k
                !duplicate
            }.toList()
            kept.joinToString(" ").ifEmpty { null }
        }
        return paragraphs.joinToString("\n\n")
    }

    fun split(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        return buildList {
            var start = 0
            while (start < text.length) {
                val limit = (start + CHUNK_SIZE * 2).coerceAtMost(text.length)
                val newline = text.indexOf('\n', start + CHUNK_SIZE).takeIf { it in start until limit }
                val space = text.indexOf(' ', start + CHUNK_SIZE).takeIf { it in start until limit }
                var end = listOfNotNull(newline, space).minOrNull()?.plus(1) ?: limit
                if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
                add(text.substring(start, end))
                start = end
            }
        }
    }
}
