package com.androidharness.app.repomap

data class FileEntry(
    val relPath: String,
    val symbols: List<SymbolInfo>,
)

object RepoMapGenerator {

    /**
     * Formats file entries into a compact indented repository outline.
     * Enforces [maxChars] budget progressively:
     * - Tier 1: Full signatures (all extracted symbols).
     * - Tier 2: Major types / classes / top-level functions only.
     * - Tier 3: Directory and file paths only.
     */
    fun generate(entries: List<FileEntry>, maxChars: Int = 10_000): String =
        generateTiered(entries, maxChars, previousTier = null).first

    /**
     * Tier selection with hysteresis: a repo hovering at a tier boundary
     * used to flip the whole outline format between snapshots when one
     * file changed, rewriting the frozen system prompt. The previous
     * tier is kept while it fits within a 10 percent overflow margin,
     * and a richer tier is only re-entered with 10 percent headroom.
     * Returns the outline and the tier used (1, 2 or 3).
     */
    fun generateTiered(
        entries: List<FileEntry>,
        maxChars: Int = 10_000,
        previousTier: Int? = null,
    ): Pair<String, Int> {
        if (entries.isEmpty()) return "" to 3
        val sorted = entries.sortedBy { it.relPath }
        val tiers = listOf(
            1 to buildOutline(sorted, includeAllSymbols = true),
            2 to buildOutline(sorted, includeAllSymbols = false),
            3 to buildPathListing(sorted),
        )
        val fits = tiers.firstOrNull { it.second.length <= maxChars } ?: tiers.last()
        val chosen = when {
            previousTier == null || previousTier == fits.first -> fits
            previousTier < fits.first -> {
                // Richer previous tier: keep it through a small overflow.
                val previous = tiers.first { it.first == previousTier }
                if (previous.second.length <= maxChars + maxChars / 10) previous else fits
            }
            else -> {
                // Poorer previous tier: only upgrade with real headroom.
                if (fits.second.length <= maxChars - maxChars / 10) fits
                else tiers.first { it.first == previousTier }
            }
        }
        // Within the hysteresis margin the full previous tier is kept;
        // beyond it, hard truncation as before.
        val text = if (chosen.second.length <= maxChars + maxChars / 10) {
            chosen.second
        } else {
            chosen.second.take((maxChars - 20).coerceAtLeast(0)) + "\n... (more files)"
        }
        return text to chosen.first
    }

    private fun buildOutline(entries: List<FileEntry>, includeAllSymbols: Boolean): String {
        val sb = StringBuilder()
        var lastDir = ""

        for (entry in entries) {
            val dir = entry.relPath.substringBeforeLast('/', "")
            val fileName = entry.relPath.substringAfterLast('/')

            if (dir != lastDir) {
                if (sb.isNotEmpty()) sb.append('\n')
                if (dir.isNotEmpty()) {
                    sb.append(dir).append("/\n")
                }
                lastDir = dir
            }

            val prefix = if (dir.isNotEmpty()) "  " else ""
            sb.append(prefix).append(fileName).append('\n')

            val symbols = if (includeAllSymbols) {
                entry.symbols
            } else {
                entry.symbols.filter {
                    it.kind.contains("class") || it.kind.contains("interface") ||
                        it.kind == "def" || it.kind == "function" || it.kind == "type"
                }.take(10)
            }

            for (sym in symbols) {
                val symPrefix = if (dir.isNotEmpty()) "    " else "  "
                sb.append(symPrefix).append("│ ").append(sym.signature).append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    private fun buildPathListing(entries: List<FileEntry>): String {
        val sb = StringBuilder()
        var lastDir = ""

        for (entry in entries) {
            val dir = entry.relPath.substringBeforeLast('/', "")
            val fileName = entry.relPath.substringAfterLast('/')

            if (dir != lastDir) {
                if (dir.isNotEmpty()) {
                    sb.append(dir).append("/\n")
                }
                lastDir = dir
            }
            val prefix = if (dir.isNotEmpty()) "  " else ""
            sb.append(prefix).append(fileName).append('\n')
        }
        return sb.toString().trimEnd()
    }
}
