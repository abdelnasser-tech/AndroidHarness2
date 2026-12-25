package com.androidharness.app.tools

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Recovery planning for a web_fetch 404/410. A gone page used to be a
 * bare tool failure: the model retried or gave up, and the failed
 * call owed a verifier recheck for a lookup that had actually
 * completed. Now the fetch tries canonical variants, the site
 * sitemap, and search automatically, and an unrecoverable page
 * returns a structured not-found result instead of an error.
 */
internal object NotFoundRecovery {

    /** Canonical variants worth one direct try each, bounded and deduped. */
    fun variants(url: String): List<String> {
        val parsed = url.toHttpUrlOrNull() ?: return emptyList()
        val out = linkedSetOf<String>()
        fun add(candidate: HttpUrl?) {
            val text = candidate?.toString() ?: return
            if (text != url) out += text
        }
        // www toggle
        val host = parsed.host
        add(parsed.newBuilder().host(
            if (host.startsWith("www.")) host.removePrefix("www.") else "www.$host").build())
        // scheme flip
        add(parsed.newBuilder().scheme(if (parsed.scheme == "https") "http" else "https").build())
        val path = parsed.encodedPath
        // trailing slash toggle
        if (path.length > 1) {
            add(parsed.newBuilder().encodedPath(
                if (path.endsWith("/")) path.dropLast(1) else "$path/").build())
        }
        // index document strip/add
        for (index in listOf("/index.html", "/index.htm", "/index.php")) {
            if (path.endsWith(index)) {
                add(parsed.newBuilder().encodedPath(path.removeSuffix(index.removePrefix("/"))).build())
            }
        }
        if (path.endsWith("/")) add(parsed.newBuilder().encodedPath(path + "index.html").build())
        // .html add/strip, .htm to .html
        when {
            path.endsWith(".html") -> add(parsed.newBuilder().encodedPath(path.removeSuffix(".html")).build())
            path.endsWith(".htm") -> add(parsed.newBuilder().encodedPath(path.removeSuffix(".htm") + ".html").build())
            !path.endsWith("/") && '.' !in path.substringAfterLast('/') ->
                add(parsed.newBuilder().encodedPath("$path.html").build())
        }
        // amp suffix/params strip
        if (path.endsWith("/amp") || path.endsWith("/amp/")) {
            add(parsed.newBuilder().encodedPath(path.removeSuffix("amp/").removeSuffix("amp")).build())
        }
        if (parsed.queryParameterNames.any { it in setOf("output", "amp", "outputType") }) {
            val builder = parsed.newBuilder()
            for (name in listOf("output", "amp", "outputType")) builder.removeAllQueryParameters(name)
            add(builder.build())
        }
        return out.take(8)
    }

    private fun pathTokens(path: String): Set<String> =
        path.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 2 }
            .distinct().toCollection(LinkedHashSet())

    /** Sitemap <loc> entries closest to the missing path, best first. */
    fun sitemapCandidates(sitemapXml: String, url: String, limit: Int = 3): List<String> {
        val parsed = url.toHttpUrlOrNull() ?: return emptyList()
        val wanted = pathTokens(parsed.encodedPath)
        if (wanted.isEmpty()) return emptyList()
        val lastSegment = parsed.encodedPath.trim('/').substringAfterLast('/').lowercase()
        val locs = Regex("<loc>\\s*([^<\\s]+)\\s*</loc>", RegexOption.IGNORE_CASE)
            .findAll(sitemapXml).map { it.groupValues[1].replace("&amp;", "&") }.toList()
        return locs.mapNotNull { loc ->
            val candidate = loc.toHttpUrlOrNull() ?: return@mapNotNull null
            if (candidate.host != parsed.host && candidate.host != "www." + parsed.host &&
                "www." + candidate.host != parsed.host) return@mapNotNull null
            if (loc == url) return@mapNotNull null
            val tokens = pathTokens(candidate.encodedPath)
            var score = wanted.intersect(tokens).size * 2
            if (lastSegment.isNotEmpty() &&
                candidate.encodedPath.trim('/').substringAfterLast('/').lowercase() == lastSegment) score += 5
            // Weak one-token matches are noise; require two shared
            // tokens or the exact last segment.
            if (score < 4) null else score to loc
        }.sortedByDescending { it.first }.map { it.second }.distinct().take(limit)
    }

    /** Child sitemaps named by a sitemap index, same host only. */
    fun childSitemaps(sitemapXml: String, url: String, limit: Int = 2): List<String> {
        val host = url.toHttpUrlOrNull()?.host ?: return emptyList()
        return Regex("<loc>\\s*([^<\\s]+)\\s*</loc>", RegexOption.IGNORE_CASE)
            .findAll(sitemapXml).map { it.groupValues[1].replace("&amp;", "&") }
            .filter { loc ->
                val parsed = loc.toHttpUrlOrNull()
                parsed != null && parsed.host == host &&
                    (parsed.encodedPath.endsWith(".xml") || parsed.encodedPath.contains("sitemap"))
            }.distinct().take(limit).toList()
    }

    /** Search query that finds the moved page: site plus slug words. */
    fun searchQuery(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val words = pathTokens(parsed.encodedPath).joinToString(" ")
        return if (words.isBlank()) "site:${parsed.host}" else "site:${parsed.host} $words"
    }

    /** Structured not-found output: a completed lookup, not a failure. */
    fun structuredNotFound(
        url: String,
        status: Int,
        triedVariants: List<String>,
        sitemapCandidates: List<String>,
        searchCandidates: List<WebSearchResult>,
    ): String = buildString {
        append("[web_fetch not_found]\n")
        append("status: ").append(status).append('\n')
        append("url: ").append(url).append('\n')
        append("tried_variants: ")
            .append(if (triedVariants.isEmpty()) "none" else triedVariants.joinToString(", ")).append('\n')
        append("sitemap_candidates: ")
            .append(if (sitemapCandidates.isEmpty()) "none" else sitemapCandidates.joinToString(", ")).append('\n')
        append("search_candidates:")
        if (searchCandidates.isEmpty()) append(" none")
        else searchCandidates.take(5).forEach { result ->
            append("\n- ").append(result.title.take(120)).append(" | ").append(result.url)
        }
        append("\nnext: fetch a candidate above or run web_search; do not retry the original URL unchanged. ")
        append("This lookup completed, the page is gone or moved, it is not a tool failure.")
    }
}
