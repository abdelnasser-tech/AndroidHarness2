package com.androidharness.app.repomap

import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class RepoMapCache {

    private data class CachedFile(
        val length: Long,
        val symbols: List<SymbolInfo>,
    )

    private data class FileKey(val workspace: String, val relPath: String)
    private val fileCache = ConcurrentHashMap<FileKey, CachedFile>()
    private val lastTier = ConcurrentHashMap<String, Int>()
    // Memoized rendered map per workspace+cap, cleared on invalidate.
    // Frozen-system body hashing reads it every round; without this the
    // 200-file walk would run per round instead of per change.
    private val memo = ConcurrentHashMap<String, String>()

    fun invalidate(relPath: String) {
        fileCache.keys.filter { it.relPath == relPath }.forEach { fileCache.remove(it) }
        memo.clear()
    }

    fun clear() {
        fileCache.clear()
        memo.clear()
    }

    suspend fun getMap(workspace: WorkspaceFs, maxChars: Int = 10_000): String {
        memo[workspace.displayPath + "|" + maxChars]?.let { return it }
        return withContext(Dispatchers.IO) {
            try {
                // Sort before the cap: walk order is filesystem order, so
                // taking the first 200 unsorted picked a different file
                // set (and different frozen system bytes) between runs.
                val nodes = workspace.walk(".")
                    .filter { it.isFile && isIndexable(it.name) }
                    .sortedBy { it.relPath }
                    .take(200)
                    .toList()

                val entries = mutableListOf<FileEntry>()
                for (node in nodes) {
                    val path = node.relPath
                    val key = FileKey(workspace.displayPath, path)
                    val len = node.length
                    val cached = fileCache[key]

                    val symbols = if (cached != null && cached.length == len) {
                        cached.symbols
                    } else {
                        val content = runCatching { node.readText() }.getOrDefault("")
                        val extracted = RepoSymbolExtractor.extract(path, content)
                        fileCache[key] = CachedFile(len, extracted)
                        extracted
                    }
                    entries += FileEntry(path, symbols)
                }

                val (map, tier) = RepoMapGenerator.generateTiered(
                    entries, maxChars, lastTier[workspace.displayPath],
                )
                lastTier[workspace.displayPath] = tier
                memo[workspace.displayPath + "|" + maxChars] = map
                map
            } catch (_: Exception) {
                ""
            }
        }
    }

    private fun isIndexable(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in INDEXABLE_EXTENSIONS
    }

    companion object {
        private val INDEXABLE_EXTENSIONS = setOf(
            "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx", "html", "htm",
            "xml", "svg", "css", "scss", "json", "sh", "bash", "zsh", "gradle",
            "yaml", "yml", "toml",
        )
    }
}
