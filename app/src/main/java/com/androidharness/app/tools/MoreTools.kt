package com.androidharness.app.tools

import com.androidharness.app.agent.TodoItem
import com.androidharness.app.agent.TodoPrompt
import com.androidharness.app.agent.TodoStore
import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class CreateDirTool : Tool {
    override val name = "create_dir"
    override val description =
        "Create a directory (including parents) in the workspace. Fails if the path exists and is a file."
    override val parametersSchema = Schema.obj(
        mapOf("path" to Schema.string("Directory path relative to the workspace root.")),
        required = listOf("path"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val path = args["path"]?.jsonPrimitive?.content
                ?: throw ToolFailure("Missing required argument: path")
            if (path.isBlank()) throw ToolFailure("path must not be empty. Give the directory to create, relative to the workspace root.")
            val node = ctx.workspace.resolve(path)
            if (node.exists && node.isFile) {
                throw ToolFailure("Cannot create directory: $path already exists and is a file")
            }
            if (node.exists && node.isDirectory) {
                return@withContext ToolResult(true, "Directory already exists at $path")
            }
            node.mkdirs()
            if (!node.exists || !node.isDirectory) {
                throw ToolFailure("Failed to create directory $path")
            }
            val warn = caseCollisionWarning(ctx.workspace, node)
            ToolResult(
                true,
                buildString {
                    append("Created directory $path")
                    if (warn != null) append('\n').append(warn)
                },
            )
        }
}

class DeleteFileTool : Tool {
    override val name = "delete_file"
    override val description =
        "Delete a file or directory in the workspace. Deleting a directory that contains anything " +
            "requires recursive=true. This cannot be undone. The workspace root can never be deleted."
    override val parametersSchema = Schema.obj(
        mapOf(
            "path" to Schema.string("Path relative to the workspace root. Must not be the workspace root."),
            "recursive" to Schema.boolean(
                "Required (true) to delete a directory that has files or subdirectories inside it.",
            ),
        ),
        required = listOf("path"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val path = args["path"]?.jsonPrimitive?.content
                ?: throw ToolFailure("Missing required argument: path")
            val recursive = args["recursive"]?.jsonPrimitive?.booleanOrNull ?: false
            if (path.isBlank() || path.trim() == ".") {
                throw ToolFailure(
                    "Refusing to delete the workspace root. Delete the contents individually if that is intended.",
                )
            }
            val node = ctx.workspace.resolve(path)
            if (node.relPath == "." || node.relPath.isBlank()) {
                throw ToolFailure(
                    "Refusing to delete the workspace root. Delete the contents individually if that is intended.",
                )
            }
            if (!node.exists) throw MissingPath.failure(ctx.workspace, path, "Path", recoverable = false)
            (node as? com.androidharness.app.workspace.FileFsNode)?.let { local ->
                protectedDeleteReason(local.file, ctx.workspace.shellRoot)?.let { throw ToolFailure("Refusing to delete $path: $it") }
            }
            if (node.isDirectory) {
                val childCount = node.list().size
                if (childCount > 0 && !recursive) {
                    throw ToolFailure(
                        "$path is a directory containing $childCount entr${if (childCount == 1) "y" else "ies"}. " +
                            "Pass recursive=true to delete it with everything inside, or delete the contents individually.",
                    )
                }
            }
            val wasDirectory = node.isDirectory
            if (node.delete()) {
                val what = if (wasDirectory) "directory" else "file"
                ToolResult(true, "Deleted $what $path")
            } else {
                ToolResult(false, "Failed to delete $path")
            }
        }
}

/**
 * Full access mode lets `..` and absolute paths through, so the workspace-root
 * check alone would still allow wiping the folder that holds the workspace, all
 * of shared storage, or a system directory. Those are never a sensible target.
 */
internal fun protectedDeleteReason(target: java.io.File, workspaceRoot: java.io.File?): String? {
    val path = runCatching { target.canonicalFile }.getOrDefault(target.absoluteFile)
    val root = workspaceRoot?.let { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }
    if (root != null && root.toPath().startsWith(path.toPath())) {
        return if (root == path) "it is the workspace root." else "it contains the workspace (${root.path})."
    }
    val text = path.path.trimEnd('/').ifEmpty { "/" }
    val storage = setOf("/storage", "/storage/emulated", "/storage/emulated/0", "/storage/self", "/storage/self/primary", "/sdcard", "/mnt", "/mnt/sdcard")
    if (text == "/" || path.parentFile?.path in setOf("/", "/storage") || text in storage) {
        return "$text is a system or storage root. Delete the specific files or folders inside it instead."
    }
    return null
}

class MoveFileTool : Tool {
    override val name = "move_file"
    override val description =
        "Move or rename a file within the workspace. Refuses to overwrite an existing destination " +
            "file unless overwrite=true."
    override val parametersSchema = Schema.obj(
        mapOf(
            "source" to Schema.string("Current path relative to the workspace root."),
            "destination" to Schema.string("New path relative to the workspace root."),
            "overwrite" to Schema.boolean(
                "Replace an existing destination file. Default false: the move fails instead of " +
                    "silently destroying the file that is already there.",
            ),
        ),
        required = listOf("source", "destination"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val source = args["source"]?.jsonPrimitive?.content
                ?: throw ToolFailure("Missing required argument: source")
            val destination = args["destination"]?.jsonPrimitive?.content
                ?: throw ToolFailure("Missing required argument: destination")
            val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
            SecretPathGuard.failure(destination, ctx.workspace.shellRoot?.absolutePath)?.let { throw it }

            try {
                val from = ctx.workspace.resolve(source)
                if (!from.exists) {
                    if (com.androidharness.app.workspace.isNameTooLong(null, source)) {
                        throw ToolFailure(com.androidharness.app.workspace.longFilenameGuidance(source))
                    }
                    throw MissingPath.failure(ctx.workspace, source, "Source")
                }
                if (com.androidharness.app.workspace.isNameTooLong(null, destination)) {
                    throw ToolFailure(com.androidharness.app.workspace.longFilenameGuidance(destination))
                }
                val to = ctx.workspace.resolve(destination)

                val srcParts = source.trim('/').replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
                val dstParts = destination.trim('/').replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
                if (srcParts.isEmpty()) throw ToolFailure("Cannot move workspace root.")
                if (dstParts.isEmpty()) throw ToolFailure("Destination cannot be workspace root.")
                if (srcParts == dstParts) throw ToolFailure("Source and destination are the same: $source")

                if (dstParts.size > srcParts.size && dstParts.subList(0, srcParts.size) == srcParts) {
                    throw ToolFailure("Cannot move '$source' into itself or a subdirectory: '$destination'")
                }

                if (from.isDirectory && srcParts.size > dstParts.size && srcParts.subList(0, dstParts.size) == dstParts) {
                    throw ToolFailure("Cannot move directory '$source' into its ancestor '$destination'")
                }

                if (to.exists && to.isDirectory) {
                    throw ToolFailure("Destination already exists and is a directory: $destination")
                }

                if (from.isDirectory && to.exists) {
                    throw ToolFailure("Destination already exists: $destination")
                }

                // A file destination is never replaced silently: the caller has
                // to say so, or a typo in the destination path destroys a file
                // it never mentioned (QA, 2026-09-21).
                if (to.exists && !overwrite) {
                    throw ToolFailure(
                        "Destination already exists: $destination. Pass overwrite=true to replace it.",
                    )
                }

                val srcParent = if (srcParts.size > 1) srcParts.dropLast(1).joinToString("/") else ""
                val dstParent = if (dstParts.size > 1) dstParts.dropLast(1).joinToString("/") else ""
                val sameDir = srcParent == dstParent
                val warn = caseCollisionWarning(ctx.workspace, to)
                if (sameDir && from.renameTo(to.name)) {
                    return@withContext ToolResult(
                        true,
                        buildString {
                            append("Moved $source → $destination")
                            if (warn != null) append('\n').append(warn)
                        },
                    )
                }
                // Slow path: copy content + delete (files only)
                if (!from.isFile) {
                    throw ToolFailure("Moving directories across folders is not supported; move the files individually.")
                }
                (from.openInputStream() ?: throw ToolFailure("Cannot read source file: $source")).use { to.writeFrom(it) }
                if (!from.delete()) return@withContext ToolResult(false,
                    "Copied $source to $destination, but could not delete the source. Both files remain; check permissions before retrying.")
                ToolResult(
                    true,
                    buildString {
                        append("Moved $source → $destination")
                        if (warn != null) append('\n').append(warn)
                    },
                )
            } catch (e: Exception) {
                if (e is ToolFailure) throw e
                if (com.androidharness.app.workspace.isNameTooLong(e, source)) {
                    throw ToolFailure(com.androidharness.app.workspace.longFilenameGuidance(source))
                }
                if (com.androidharness.app.workspace.isNameTooLong(e, destination)) {
                    throw ToolFailure(com.androidharness.app.workspace.longFilenameGuidance(destination))
                }
                throw e
            }
        }
}

/** Source tag for pages read through Tavily extraction without a saved key. */
private const val KEYLESS_EXTRACT_VIA = "Tavily Extract (keyless)"

class WebFetchTool(
    private val client: OkHttpClient,
    /** Turn-scoped page-read allowance; null in Code and Auto. */
    private val readBudget: SearchSourceBudget? = null,
    private val searchApi: () -> SearchApiConfig? = { null },
    private val refreshApi: suspend () -> SearchApiConfig? = { searchApi() },
    private val renderedReader: ((SearchSourceBudget?) -> Tool)? = null,
    /**
     * Resolver for the public-address validation/pinning below. Null uses
     * the client's resolver (the system resolver in production); tests
     * inject a fake so fake hosts never hit real DNS. Validation and
     * pinning run the same either way.
     */
    dnsResolver: okhttp3.Dns? = null,
    /**
     * Whether the keyless Tavily extract fallback may run when the direct
     * page fails and no Tavily key is saved. Wired to the keyless search
     * toggle, so turning keyless providers off also stops the URL being
     * sent to Tavily without a key.
     */
    private val keylessExtractEnabled: () -> Boolean = { true },
    /** Search seam for 404 recovery; null uses the configured/keyless backend. Tests inject. */
    internal val notFoundSearch: (suspend (String) -> List<WebSearchResult>)? = null,
) : Tool {
    private val dnsResolver: okhttp3.Dns = dnsResolver ?: client.dns
    override val name = "web_fetch"
    override val description =
        "Fetch a URL and return readable text. HTML is reduced to the main content, with scripts, " +
            "navigation, and footers removed; PDFs are text-extracted. Long pages can be paged with " +
            "offset and max_chars, or searched with find. Set images=true to also return direct image URLs from the page."
    override val parametersSchema = Schema.obj(
        mapOf(
            "url" to Schema.string("The http(s) URL to fetch."),
            "offset" to Schema.integer("Start character offset for long pages. Defaults to 0."),
            "max_chars" to Schema.integer("Maximum characters to return (default 20000, max 60000)."),
            "find" to Schema.string("Optional terms; return the passages that match them instead of the page start."),
            "images" to Schema.boolean("Also return direct image URLs found on the page (default false)."),
        ),
        required = listOf("url"),
    )
    override val isReadOnly = true
    override fun isReadOnlyCall(args: JsonObject): Boolean = NetCallPolicy.urlReadIsReadOnly(args)
    override fun grantKeyFor(args: JsonObject): String = NetCallPolicy.exactCallGrantKey(name, args)

    internal fun forBudget(budget: SearchSourceBudget?): WebFetchTool =
        WebFetchTool(client, budget, searchApi, refreshApi, renderedReader, dnsResolver, keylessExtractEnabled, notFoundSearch)

    /**
     * A page's full readable text for web_search's parallel reads, or null when
     * it is blocked, JavaScript-only, or not text. Never opens the browser: a
     * search must not wait on rendering, and the model can still ask for it.
     * Keyless extraction is likewise left to an explicit web_fetch: these
     * speculative parallel reads must not spend the shared keyless budget
     * (or queue behind its cooldown spacing) on pages nobody asked for.
     */
    internal suspend fun readText(url: String): String? = withContext(Dispatchers.IO) {
        if (url.toHttpUrlOrNull() == null) return@withContext null
        val args = kotlinx.serialization.json.buildJsonObject {
            put("url", kotlinx.serialization.json.JsonPrimitive(url))
            put("max_chars", kotlinx.serialization.json.JsonPrimitive(1000))
        }
        val result = try { ResearchHttp.page(url) { readPage(url, args, allowKeylessExtract = false) } }
            catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
            catch (_: Exception) { return@withContext null }
        if (!result.ok || result.research?.pageRead != true) return@withContext null
        WebResultCache.getPage(url)?.takeIf { ReadableWebPage.problem(it) == null }
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val started = System.nanoTime()
        val result = fetch(args, ctx)
        researchTiming("web_fetch ${args["url"]?.jsonPrimitive?.contentOrNull?.toHttpUrlOrNull()?.host}: " +
            "${(System.nanoTime() - started) / 1_000_000}ms ok=${result.ok} chars=${result.output.length}")
        return result
    }

    private suspend fun fetch(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val url = args["url"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: url")
        val parsed = url.toHttpUrlOrNull() ?: throw ToolFailure("Only http(s) URLs are supported.")
        // web_fetch never reaches localhost/LAN services (a local model
        // router included): prompt-injected content must not turn a page
        // read into a request against the user's own network. Use shell
        // with approval for local endpoints.
        if (NetCallPolicy.isLocalOrPrivateHost(parsed.host)) {
            throw ToolFailure("web_fetch blocks localhost, private and local-network addresses: ${parsed.host}")
        }
        try {
            ResearchHttp.page(url) { readPage(url, args) }
        } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
        catch (e: Exception) {
            // A gone page is a completed lookup, not a tool failure:
            // try canonical variants, the sitemap, and search, then
            // return structured not-found. No failed call, no owed
            // verifier recheck, no unchanged retry.
            if (e is ResearchHttpFailure && e.status in setOf(404, 410)) {
                return@withContext recoverNotFound(url, args, e.status)
            }
            if (e is RenderedPageRequired && renderedReader != null) {
                // The direct-page lock has been released before the browser acquires its own lock.
                val rendered = renderedReader.invoke(readBudget).execute(args, ctx)
                val cached = WebResultCache.getPage(url)
                if (rendered.ok && rendered.research?.pageRead == true && cached != null) {
                    return@withContext success(url, cached, WebResultCache.getPageImages(url).orEmpty(), "browser_read",
                        (args["offset"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0).coerceAtLeast(0),
                        (args["max_chars"]?.jsonPrimitive?.content?.toIntOrNull() ?: 20000).coerceIn(1000, 60000),
                        args["find"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank),
                        args["images"]?.jsonPrimitive?.booleanOrNull == true)
                }
                return@withContext rendered.copy(output = SecretRedactor.redact(rendered.output +
                    if (rendered.ok) "\n[rendered-page fallback]" else "\n[Direct extraction and browser reading failed. Use another accessible source; do not retry this page unchanged.]"))
            }
            ToolResult(false, SecretRedactor.redact("Could not read $url: ${e.message}"))
        }
    }

    private suspend fun readPage(url: String, args: JsonObject, allowKeylessExtract: Boolean = true, allowExtraction: Boolean = true): ToolResult {
        val offset = (args["offset"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val maxChars = (args["max_chars"]?.jsonPrimitive?.content?.toIntOrNull() ?: 20000).coerceIn(1000, 60000)
        val find = args["find"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val includeImages = args["images"]?.jsonPrimitive?.booleanOrNull == true
        if (readBudget != null && !readBudget.canRead(url)) return ToolResult(true, readBudget.readLimitText(), research = readBudget.receipt())
        val host = url.toHttpUrlOrNull()?.host ?: throw ToolFailure("Only http(s) URLs are supported.")
        if (NetCallPolicy.isLocalOrPrivateHost(host)) {
            throw ToolFailure("web_fetch blocks localhost, private and local-network addresses: $host")
        }
        val cached = WebResultCache.getPage(url)
        if (cached != null && ReadableWebPage.problem(cached) == null &&
            (!includeImages || WebResultCache.getPageImages(url) != null)) {
            return success(url, cached, WebResultCache.getPageImages(url).orEmpty(),
                WebResultCache.getPageVia(url)?.let { "cached $it" } ?: "cached page", offset, maxChars, find, includeImages)
        }
        // Resolve and validate before any network fetch or extraction
        // service: a public name that resolves to a private address (DNS
        // rebinding) is blocked exactly like a private literal, and the
        // validated addresses are pinned for the fetch below.
        val pinned = PublicHttpAddresses.resolvePublic(dnsResolver, host)
        val fetchClient = client.newBuilder().readTimeout(30, TimeUnit.SECONDS)
            .proxy(java.net.Proxy.NO_PROXY)
            .dns(PublicHttpAddresses.pinnedDns(dnsResolver, host, pinned))
            .build()
        var extractionNote = ""
        val api = if (allowExtraction) refreshApi()?.takeIf { it.provider == "tavily" && it.keys.isNotEmpty() } else null
        if (api != null && TavilyPageReader.publicUrl(url)) {
            try {
                val page = TavilyPageReader.extract(fetchClient, api, url,
                    advanced = (readBudget?.maxReads ?: 0) >= 25 || url.toHttpUrlOrNull()?.host?.endsWith("reddit.com") == true,
                    images = includeImages)
                WebResultCache.putPage(url, page.text, "Tavily Extract")
                if (includeImages) WebResultCache.putPageImages(url, page.images)
                return success(url, page.text, page.images, "Tavily Extract", offset, maxChars, find, includeImages)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                extractionNote = "\n[note: ${SecretRedactor.redact(e.message ?: "Configured extraction service unavailable")}; trying the original page directly]"
            }
        }
        val page = try {
            ResearchHttp.read(fetchClient, Request.Builder().url(url)
                .header("User-Agent", BROWSER_USER_AGENT + " AndroidHarness/research")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.7")
                .header("Accept-Language", languageHeader(java.util.Locale.getDefault().language)).build()) { response ->
                val body = response.body
                val media = body?.contentType()
                val bytes = body?.byteStream()?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        val maxBytes = if (media?.subtype?.equals("pdf", true) == true) 16 * 1024 * 1024 else 4 * 1024 * 1024
                        if (out.size() + count > maxBytes) throw ToolFailure("Page exceeds the supported read size; use a smaller source.")
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                } ?: ByteArray(0)
                val mime = media?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream"
                if (media?.subtype?.equals("pdf", true) == true || bytes.startsWithAscii("%PDF-")) {
                    val text = com.androidharness.app.ui.chat.PdfTextExtractor.extract(bytes)?.text
                        ?: throw ToolFailure("PDF has no extractable text; it was not counted as a page read.")
                    if (text.isBlank()) throw ToolFailure("PDF contains no readable text.")
                    ExtractedPage(text, emptyList())
                } else {
                    if (HttpBinaryDetector.isBinaryMediaType(media) || media == null && bytes.isNotEmpty() &&
                        com.androidharness.app.workspace.isBinaryStream(java.io.ByteArrayInputStream(bytes)))
                        throw ToolFailure("Unsupported binary content: $mime; it was not counted as a page read.")
                    val raw = bytes.toString(media?.charset() ?: Charsets.UTF_8)
                    val visible = htmlToText(raw, media?.subtype)
                    val scan = scanPageImages(raw, response.request.url.toString())
                    ReadableWebPage.cooldownStatus(visible, scan.title.orEmpty())?.let { code ->
                        ResearchHttp.policy.cooldown(response.request.url, code)
                        throw ToolFailure(ReadableWebPage.problem(visible, scan.title.orEmpty()) ?: "Page access is blocked.")
                    }
                    val structured = StructuredPageText.reddit(raw, response.request.url.toString())
                        ?: StructuredPageText.extract(raw)
                    val text = structured ?: visible
                    ReadableWebPage.problem(text, scan.title.orEmpty())?.let { problem -> throw RenderedPageRequired(problem) }
                    if (structured == null && looksJavascriptOnly(raw, text)) throw RenderedPageRequired("This page requires JavaScript and was not counted as read. Use browser_read with this URL, or an accessible alternative.")
                    ExtractedPage(text, scan.images.map { image -> PageImage(image.alt ?: scan.title ?: response.request.url.host,
                        image.url, response.request.url.toString(), response.request.url.host) })
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
        catch (e: Exception) {
            // No saved Tavily key: keyless extraction is the fallback for a
            // direct page that failed, was blocked, or came back as a
            // JavaScript shell — tried before the heavier browser render,
            // which still runs if extraction also fails. A saved key is
            // preferred and exclusive: keyed extraction already ran above,
            // and its failure must not silently switch to the anonymous
            // budget (the same rule as exhausted search credits).
            if (api != null || !allowExtraction || !allowKeylessExtract || !keylessExtractEnabled() ||
                !TavilyPageReader.publicUrl(url) || !keylessExtractEligible(e)) throw e
            try {
                val extracted = TavilyPageReader.extractKeyless(fetchClient, url, includeImages)
                WebResultCache.putPage(url, extracted.text, KEYLESS_EXTRACT_VIA)
                if (includeImages) WebResultCache.putPageImages(url, extracted.images)
                return success(url, extracted.text, extracted.images, KEYLESS_EXTRACT_VIA,
                    offset, maxChars, find, includeImages)
            } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
            catch (extractFailure: Exception) {
                val note = "Tavily keyless extract also failed: " +
                    SecretRedactor.redact(extractFailure.message ?: "extraction unavailable")
                // Keep the original failure first and verbatim: its status,
                // cooldown and guidance are what the model must act on. A
                // JavaScript shell keeps its type so the browser fallback
                // in fetch() still runs, with the note attached.
                if (e is RenderedPageRequired) throw RenderedPageRequired(e.message + " [" + note + "]")
                throw ToolFailure((e.message ?: "Direct fetch failed.") + " [" + note + "]")
            }
        }
        WebResultCache.putPage(url, page.text)
        WebResultCache.putPageImages(url, page.images)
        return success(url, page.text, page.images, "direct page", offset, maxChars, find, includeImages)
            .let { it.copy(output = it.output + extractionNote) }
    }


    /**
     * 404/410 recovery: canonical variants first, then sitemap
     * candidates, then search. Any readable candidate returns as the
     * page read with a note naming the substitution; otherwise a
     * structured not-found success. Recovery reads never spend
     * extraction budget and never recurse into recovery themselves.
     */
    private suspend fun recoverNotFound(url: String, args: JsonObject, status: Int): ToolResult {
        val tried = mutableListOf<String>()
        suspend fun tryCandidate(candidate: String, via: String): ToolResult? {
            if (candidate == url || candidate in tried) return null
            tried += candidate
            val host = candidate.toHttpUrlOrNull()?.host ?: return null
            if (NetCallPolicy.isLocalOrPrivateHost(host)) return null
            val result = try {
                ResearchHttp.page(candidate) {
                    readPage(candidate, args, allowKeylessExtract = false, allowExtraction = false)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
            catch (_: Exception) { return null }
            if (!result.ok || result.research?.pageRead != true) return null
            return result.copy(output = "[web_fetch recovered: $url returned HTTP $status; " +
                "read $via $candidate instead]\n" + result.output)
        }
        for (variant in NotFoundRecovery.variants(url)) {
            tryCandidate(variant, "canonical variant")?.let { return it }
        }
        val sitemapCandidates = sitemapCandidates(url)
        for (candidate in sitemapCandidates) {
            tryCandidate(candidate, "sitemap candidate")?.let { return it }
        }
        val searchCandidates = try {
            kotlinx.coroutines.withTimeoutOrNull(15_000) {
                val query = NotFoundRecovery.searchQuery(url)
                notFoundSearch?.invoke(query) ?: run {
                    val backend = searchBackendFor(refreshApi()) ?: KeylessSearchBackend()
                    backend.fetch(client, query, 5, SearchOptions()).results
                }
            }.orEmpty()
        } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
        catch (_: Exception) { emptyList() }
        val host = url.toHttpUrlOrNull()?.host
        for (candidate in searchCandidates.filter {
            val candidateHost = it.url.toHttpUrlOrNull()?.host
            candidateHost == host || candidateHost == "www." + host || "www." + candidateHost == host
        }.take(2)) {
            tryCandidate(candidate.url, "search candidate")?.let { return it }
        }
        return ToolResult(
            true,
            SecretRedactor.redact(NotFoundRecovery.structuredNotFound(
                url, status, tried, sitemapCandidates, searchCandidates)),
            research = com.androidharness.app.core.ResearchReceipt(
                pageUrl = url, pageRead = false, backend = "not-found recovery"),
        )
    }

    /** Closest sitemap entries for the missing path; empty on any failure. */
    private suspend fun sitemapCandidates(url: String): List<String> {
        val parsed = url.toHttpUrlOrNull() ?: return emptyList()
        suspend fun fetchXml(target: String): String? {
            val host = target.toHttpUrlOrNull()?.host ?: return null
            if (NetCallPolicy.isLocalOrPrivateHost(host)) return null
            return try {
                val pinned = PublicHttpAddresses.resolvePublic(dnsResolver, host)
                val sitemapClient = client.newBuilder().readTimeout(15, TimeUnit.SECONDS)
                    .proxy(java.net.Proxy.NO_PROXY)
                    .dns(PublicHttpAddresses.pinnedDns(dnsResolver, host, pinned))
                    .build()
                ResearchHttp.read(sitemapClient, Request.Builder().url(target)
                    .header("User-Agent", BROWSER_USER_AGENT + " AndroidHarness/research")
                    .header("Accept", "application/xml,text/xml,*/*;q=0.8").build()) { response ->
                    val bytes = response.body?.byteStream()?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (out.size() + count > 2 * 1024 * 1024) break
                            out.write(buffer, 0, count)
                        }
                        out.toByteArray()
                    } ?: ByteArray(0)
                    bytes.toString(Charsets.UTF_8)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
            catch (_: Exception) { null }
        }
        val origin = parsed.newBuilder().encodedPath("/sitemap.xml").query(null).fragment(null).build().toString()
        val xml = fetchXml(origin) ?: return emptyList()
        val direct = NotFoundRecovery.sitemapCandidates(xml, url)
        if (direct.isNotEmpty()) return direct
        for (child in NotFoundRecovery.childSitemaps(xml, url)) {
            val childXml = fetchXml(child) ?: continue
            val candidates = NotFoundRecovery.sitemapCandidates(childXml, url)
            if (candidates.isNotEmpty()) return candidates
        }
        return emptyList()
    }

    /**
     * Direct failures keyless extraction can plausibly rescue: blocked or
     * rate-limited sites (extraction reads from elsewhere), JavaScript
     * shells, access-check pages, oversized or unextractable PDFs, and
     * network errors. A gone page (404/410) and binary content cannot be
     * rescued and must not spend the shared keyless budget.
     */
    private fun keylessExtractEligible(e: Exception): Boolean = when {
        e is RenderedPageRequired -> true
        e is ResearchHttpFailure -> e.status !in setOf(404, 410)
        e is ToolFailure -> !e.message.orEmpty().startsWith("Unsupported binary content")
        e is java.io.IOException -> true
        else -> false
    }

    private fun success(url: String, text: String, images: List<PageImage>, via: String,
        offset: Int, maxChars: Int, find: String?, includeImages: Boolean): ToolResult {
        if (offset >= text.length && offset > 0) return ToolResult(false, "Offset is beyond the ${text.length}-character page. Use offset=0.")
        if (readBudget != null && !readBudget.claimRead(url)) return ToolResult(true, readBudget.readLimitText(), research = readBudget.receipt())
        val imageNote = if (includeImages) renderImageNote(images) else ""
        val receipt = readBudget?.receipt(url, via) ?: com.androidharness.app.core.ResearchReceipt(pageUrl = url, pageRead = true, backend = via)
        return ToolResult(true, renderPage(text, offset, maxChars, find) + imageNote + "\n[via $via]" + readNote(), research = receipt)
    }

    private fun renderImageNote(images: List<PageImage>): String =
        if (images.isEmpty()) "\n[no image urls found]"
        else "\n" + PageImageText.render(images, images.size)


    private fun readNote(): String {
        val budget = readBudget ?: return ""
        val limit = budget.maxReads ?: return ""
        return "\n[pages read this turn: ${budget.pagesRead}/$limit]"
    }

    private fun renderPage(text: String, offset: Int, maxChars: Int, find: String?): String {
        if (find != null) return excerpt(text, find, maxChars)
        if (text.isEmpty()) return "[no readable text]"
        val start = offset.coerceIn(0, text.length)
        val end = (start + maxChars).coerceAtMost(text.length)
        val body = text.substring(start, end)
        if (start == 0 && end == text.length) return body
        return buildString {
            append("[chars ").append(start + 1).append('-').append(end).append(" of ").append(text.length).append("]\n")
            append(body)
            if (end < text.length) append("\n[more text: use offset=").append(end).append(']')
        }
    }

    private fun excerpt(text: String, terms: String, maxChars: Int): String {
        val needles = terms.lowercase().split(Regex("\\s+")).filter { it.length > 1 }
        if (needles.isEmpty()) return renderPage(text, 0, maxChars, null)
        val paragraphs = text.split(Regex("\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        val scored = paragraphs.mapNotNull { paragraph ->
            val score = needles.count { paragraph.contains(it, ignoreCase = true) }
            if (score == 0) null else score to paragraph
        }.sortedByDescending { it.first }
        if (scored.isEmpty()) {
            return "No passages matched \"$terms\".\n" + renderPage(text, 0, maxChars, null)
        }
        val out = StringBuilder("[passages matching \"").append(terms).append("\"]\n")
        // Silent slicing here was the phantom-missing trap: a passage
        // cut at maxChars (or matching passages never shown) must say
        // so loudly, like the standard paging path and shell output.
        val totalMatching = scored.sumOf { it.second.length }
        var shownMatching = 0
        for ((_, paragraph) in scored) {
            val room = maxChars - out.length
            if (room <= 0) break
            val shown = paragraph.take(room)
            shownMatching += shown.length
            out.append(shown).append("\n\n")
            if (paragraph.length > room) break
        }
        if (shownMatching < totalMatching) {
            out.append("[TRUNCATED: showing ").append(shownMatching).append(" of ")
                .append(totalMatching).append(" matching chars — do not claim anything is absent ")
                .append("from this output; use a larger max_chars or narrower find terms.]")
        }
        return out.toString().trimEnd()
    }
}

private fun ByteArray.startsWithAscii(prefix: String): Boolean {
    if (size < prefix.length) return false
    return prefix.indices.all { this[it].toInt() == prefix[it].code }
}

/** A page that is mostly a JS shell, or that says JS is required, gets a warning. */
private fun looksJavascriptOnly(raw: String, text: String): Boolean =
    (text.length < 1200 && Regex("(?i)(?:please |you (?:must|need to) )?enable javascript|javascript is (?:disabled|required)").containsMatchIn(text)) ||
        (raw.length > 4000 && text.length < 120 && raw.contains("<script", true) &&
            Regex("(?i)id=[\"'](?:root|app|__next)[\"']").containsMatchIn(raw))

/**
 * Page title and image references from one HTML scan. Open Graph comes first,
 * then visible img tags; icon-sized images and SVG are skipped.
 */
internal fun scanPageImages(html: String, baseUrl: String): PageImageScan {
    val base = baseUrl.toHttpUrlOrNull() ?: return PageImageScan(null, emptyList())
    val metas = LinkedHashMap<String, MutableList<String>>()
    Regex("<meta\\s+[^>]*>", RegexOption.IGNORE_CASE).findAll(html).forEach { match ->
        val tag = match.value
        val key = Regex("(?:property|name)\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.lowercase() ?: return@forEach
        val content = Regex("content\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1) ?: return@forEach
        metas.getOrPut(key) { mutableListOf() }.add(content)
    }
    val title = cleanPageImageText(metas["og:title"]?.firstOrNull()) ?: cleanPageImageText(
        Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1),
    )
    val out = LinkedHashMap<String, PageImageRef>()
    fun add(raw: String?, alt: String?) {
        val value = raw?.let(::decodePageEntities)?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() } ?: return
        if (value.startsWith("data:")) return
        val resolved = if (value.startsWith("http://") || value.startsWith("https://")) value
        else base.resolve(value)?.toString() ?: return
        val normalized = httpImageUrl(resolved) ?: return
        out.putIfAbsent(normalized, PageImageRef(normalized, cleanPageImageText(alt)?.take(200)))
    }
    val ogAlts = metas["og:image:alt"].orEmpty()
    (metas["og:image"].orEmpty() + metas["og:image:url"].orEmpty()).forEachIndexed { index, url ->
        add(url, ogAlts.getOrNull(index) ?: ogAlts.firstOrNull())
    }
    val twitterAlts = metas["twitter:image:alt"].orEmpty()
    metas["twitter:image"].orEmpty().forEachIndexed { index, url ->
        add(url, twitterAlts.getOrNull(index) ?: twitterAlts.firstOrNull())
    }
    val scope = html
        .replace(Regex("(?s)<nav\\b.*?</nav>"), " ")
        .replace(Regex("(?s)<aside\\b.*?</aside>"), " ")
        .replace(Regex("(?s)<footer\\b.*?</footer>"), " ")
    for (match in Regex("<img\\s+[^>]*>", RegexOption.IGNORE_CASE).findAll(scope)) {
        if (out.size >= 8) break
        val tag = match.value
        val classes = Regex("class\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.lowercase().orEmpty()
        if (Regex("(?:^|[\\s_-])(?:icon|logo|sprite|emoji)(?:$|[\\s_-])").containsMatchIn(classes)) continue
        if (Regex("aria-hidden\\s*=\\s*[\"']true[\"']", RegexOption.IGNORE_CASE).containsMatchIn(tag)) continue
        val width = Regex("width\\s*=\\s*[\"']?(\\d+)", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.toIntOrNull()
        val height = Regex("height\\s*=\\s*[\"']?(\\d+)", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.toIntOrNull()
        if ((width != null && width < 120) || (height != null && height < 120)) continue
        val src = Regex("(?:data-src|data-original|src)\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)
        val srcset = Regex("srcset\\s*=\\s*[\"']([^\"']+)", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)?.substringBefore(',')
        val raw = src ?: srcset
        if (raw != null && Regex("(?i)(?:/ico/|/icons?/|/sprite|favicon|app_icon|footerlogo)").containsMatchIn(raw)) continue
        val alt = Regex("alt\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)
        add(raw, alt)
    }
    return PageImageScan(title, out.values.take(8).toList())
}

/**
 * Strips HTML into readable text.
 *
 * The trigger used to be "does the body contain <html or <body", which every
 * fragment-only document slips past: the served fixture
 * `<!doctype html><title>Next 731</title><a href="/">Home</a><p>NEXT_731</p>`
 * came back as raw markup even though the response was text/html (on-device
 * QA, 2026-09-17). Detection now also accepts the response's own content type,
 * an HTML doctype, and — when the response carries no content type at all — a
 * body that opens with an opening tag. Text that merely mentions HTML stays
 * untouched, and so do JSON, plain text and XML documents such as SVG.
 */
internal fun htmlToText(raw: String, contentTypeSubtype: String? = null): String {
    if (!looksLikeHtml(raw, contentTypeSubtype)) return raw
    return mainContent(raw)
        .replace(Regex("(?is)<script.*?</script>"), " ")
        .replace(Regex("(?is)<style.*?</style>"), " ")
        .replace(Regex("(?is)<noscript.*?</noscript>"), " ")
        .replace(Regex("(?is)<svg.*?</svg>"), " ")
        .replace(Regex("(?is)<canvas.*?</canvas>"), " ")
        .replace(Regex("(?is)<iframe.*?</iframe>"), " ")
        .replace(Regex("(?is)<nav\\b.*?</nav>"), " ")
        .replace(Regex("(?is)<aside\\b.*?</aside>"), " ")
        .replace(Regex("(?is)<footer\\b.*?</footer>"), " ")
        .replace(Regex("(?is)<form\\b.*?</form>"), " ")
        .replace(Regex("(?is)<!--.*?-->"), " ")
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        // Block-level boundaries become line breaks, on BOTH sides of the tag.
        // Dropping tags with no separator ran the whole page together, so a
        // doctype-less fixture came back as "Next 731HomeNEXT_731" (retest,
        // 2026-09-17). Inline elements (a, span, b, code, img…) still vanish
        // without breaking the run of text, which is what a browser does.
        .replace(BLOCK_BOUNDARY, "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace(Regex("&nbsp;"), " ")
        .replace(Regex("&amp;"), "&")
        .replace(Regex("&lt;"), "<")
        .replace(Regex("&gt;"), ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) { decodeEntity(it.groupValues[1].toIntOrNull()) }
        .replace(Regex("&#[xX]([0-9a-fA-F]+);")) { decodeEntity(it.groupValues[1].toIntOrNull(16)) }
        .replace(Regex("[ \\t\\u00a0]+"), " ")
        .replace(Regex(" ?\\n ?"), "\n")
        // Adjacent boundaries (</div><div>) and any blank line the source had
        // collapse to ONE newline: the point is that terms stop running
        // together, not to reproduce the page's vertical spacing, and blank
        // lines between every element would just cost tokens.
        .replace(Regex("\\n+"), "\n")
        .trim()
}

/** Prefer the article/main container when it holds a real share of the page. */
private fun mainContent(raw: String): String {
    val candidates = listOfNotNull(
        Regex("(?is)<article\\b[^>]*>(.*?)</article>").find(raw)?.groupValues?.get(1),
        Regex("(?is)<main\\b[^>]*>(.*?)</main>").find(raw)?.groupValues?.get(1),
    )
    val best = candidates.maxByOrNull { it.length } ?: return raw
    // A container with a real body of text is the article; a short teaser is
    // not trusted over the page itself.
    return if (best.length >= 200) best else raw
}

private fun decodeEntity(codePoint: Int?): String {
    if (codePoint == null || codePoint <= 0 || codePoint > 0x10FFFF) return ""
    return runCatching { String(Character.toChars(codePoint)) }.getOrDefault("")
}

/**
 * Elements that render as their own block, so a line break belongs on each
 * side of them. This is what `innerText` would show; the list covers the
 * structural, list, table, heading and text-block elements.
 */
private const val BLOCK_TAGS =
    "address|article|aside|blockquote|dd|div|dl|dt|fieldset|figcaption|figure|footer|form|" +
        "h[1-6]|header|hr|li|main|nav|ol|p|pre|section|table|tbody|td|tfoot|th|thead|title|tr|ul"

/** Opening or closing tag of any [BLOCK_TAGS] element, with its attributes. */
private val BLOCK_BOUNDARY = Regex("(?i)</?(?:$BLOCK_TAGS)\\b[^>]*>")

/** Whether [raw] is HTML, by response media subtype first and body shape second. */
internal fun looksLikeHtml(raw: String, contentTypeSubtype: String? = null): Boolean {
    if (raw.contains("<html", ignoreCase = true) || raw.contains("<body", ignoreCase = true)) {
        return true
    }
    // An HTML doctype is unambiguous whatever the server labelled the response:
    // a mislabelled text/plain or application/xml page still is HTML.
    if (raw.trimStart().startsWith("<!doctype html", ignoreCase = true)) return true
    // Otherwise trust a content type that says HTML, even for a fragment with
    // no <html>/<body> wrapper. `xml`, `svg+xml` and friends are deliberately
    // NOT included: those are documents, not pages, and stripping their tags
    // would destroy them.
    val sub = contentTypeSubtype?.lowercase().orEmpty()
    if (sub.isNotEmpty()) return sub == "html" || sub.endsWith("+html") || sub == "xhtml"
    // No content type at all: fall back to body shape. A body that opens with
    // an opening tag is a fragment; `<` followed by a space (`1 < 2`) is not.
    return Regex("^<[A-Za-z][A-Za-z0-9]*[\\s/>]").containsMatchIn(raw.trimStart())
}

class TodoWriteTool(
    private val store: TodoStore,
) : Tool {
    override val name = "todo_write"
    override val description =
        "Maintain a task list for this session. Use it to plan multi-step work: mark tasks " +
        "in_progress before starting work or delegating it, then completed as each milestone is verified. " +
        "Mark work blocked when it waits on the user or an external blocker, and deferred when it is " +
        "postponed on purpose; blocked and deferred items persist into later runs without holding the " +
        "turn open. Each new user request starts a fresh list: completed and open history is archived " +
        "at the turn boundary, only blocked or deferred items carry over, and you keep one only by " +
        "restating it. Never re-add completed history. At most 12 active items; overflow archives the " +
        "oldest completed items first. Update before moving to the next task; do not wait until the final answer. " +
        "Reconcile silently: the final answer leads with the task outcome, and task list status is " +
        "at most one short trailing line, never the answer itself unless the user asked for status. " +
        "Replaces the whole list. The todos parameter must be a JSON array like " +
        "[{\"content\": \"Do X\", \"status\": \"pending\"}], with statuses: pending, in_progress, completed, blocked, deferred."
    override val parametersSchema = Schema.obj(
        mapOf(
            "todos" to Schema.string(
                "JSON array of {\"content\": string, \"status\": \"pending\"|\"in_progress\"|\"completed\"|\"blocked\"|\"deferred\"}.",
            ),
        ),
        required = listOf("todos"),
    )
    override val isReadOnly = false

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val element = args["todos"] ?: throw ToolFailure("Missing required argument: todos")
        val raw = when (element) {
            is kotlinx.serialization.json.JsonArray -> element.toString()
            else -> element.jsonPrimitive.content
        }
        val items = parseTodos(raw)
            ?: throw ToolFailure("Invalid todos JSON: expected an array of {content, status} objects.")
        val nonCompleted = items.count { it.status != TodoItem.Status.COMPLETED }
        if (nonCompleted > TodoStore.MAX_ACTIVE_ITEMS) throw ToolFailure(
            "Task list has $nonCompleted active items; the cap is ${TodoStore.MAX_ACTIVE_ITEMS}. " +
                "Consolidate milestones for the current request instead of stacking history.")
        val stored = store.setAll(items, ctx.sessionId)
        val archived = items.size - stored.size
        return ToolResult(true, "Task list updated (${TodoPrompt.summary(stored)})." +
            if (archived > 0) " Archived $archived oldest completed item(s) past the ${TodoStore.MAX_ACTIVE_ITEMS} item cap." else "")
    }

    /**
     * Tolerant parser: models frequently emit lowercase/alias statuses or
     * slightly malformed JSON (missing commas). Try strict parse first, then
     * a regex extraction that pairs up content/status values in order.
     */
    private fun parseTodos(raw: String): List<TodoItem>? {
        // 1) strict JSON array
        runCatching {
            val elements = json.parseToJsonElement(raw)
            if (elements is kotlinx.serialization.json.JsonArray) {
                return elements.map { el ->
                    val obj = el.jsonObject
                    val content = obj["content"]?.jsonPrimitive?.content
                        ?: throw ToolFailure("Each todo must include content.")
                    val status = obj["status"]
                    if (status != null && (status !is JsonPrimitive || !status.isString)) {
                        throw ToolFailure("Invalid todo status. Use pending, in_progress, completed, blocked, or deferred.")
                    }
                    TodoItem(
                        content,
                        parseStatus(status?.jsonPrimitive?.content),
                        reason = obj["reason"]?.jsonPrimitive?.content.orEmpty(),
                        owner = obj["owner"]?.jsonPrimitive?.content.orEmpty(),
                        nextAction = (obj["next_action"] ?: obj["nextAction"])
                            ?.jsonPrimitive?.content.orEmpty(),
                    )
                }
            }
        }.onFailure { if (it is ToolFailure) throw it }

        // 2) regex fallback for malformed JSON: pair content/status in order
        val contentRegex = Regex("\"content\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val statusRegex = Regex("\"status\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val contents = contentRegex.findAll(raw).map { m ->
            m.groupValues[1]
                .replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\")
        }.toList()
        if (contents.isEmpty()) return null
        val statuses = statusRegex.findAll(raw).map { parseStatus(it.groupValues[1]) }.toList()
        if (statuses.size != Regex("\"status\"\\s*:").findAll(raw).count()) {
            throw ToolFailure("Invalid todo status. Use pending, in_progress, completed, blocked, or deferred.")
        }
        return contents.mapIndexed { idx, content ->
            TodoItem(content, statuses.getOrElse(idx) { TodoItem.Status.PENDING })
        }
    }

    private fun parseStatus(raw: String?): TodoItem.Status {
        // Models write "in-progress", "In Progress", "on hold" and the
        // like; fold separators before matching so aliases stay one word.
        val normalized = raw?.trim()?.lowercase()
            ?.replace(Regex("[\\s-]+"), "_")?.trim('_')
        return when (normalized) {
            "completed", "complete", "done", "finished", "finish", "closed", "resolved" ->
                TodoItem.Status.COMPLETED
            "in_progress", "inprogress", "active", "started", "working", "doing", "ongoing", "current" ->
                TodoItem.Status.IN_PROGRESS
            "blocked", "waiting", "waiting_on_user", "needs_input", "stuck", "impeded" ->
                TodoItem.Status.BLOCKED
            "deferred", "paused", "pause", "on_hold", "hold", "postponed", "later", "skipped",
            "cancelled", "canceled", "dropped", "wont_do" ->
                TodoItem.Status.DEFERRED
            null, "", "pending", "todo", "not_started", "queued", "open", "upcoming" ->
                TodoItem.Status.PENDING
            else -> throw ToolFailure(
                "Invalid todo status '$raw'. Use pending, in_progress, completed, blocked, or deferred.")
        }
    }
}
