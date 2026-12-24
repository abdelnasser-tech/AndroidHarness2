package com.androidharness.app.plugins

import android.content.Context
import android.net.Uri
import com.androidharness.app.config.ConfigDocumentFs
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.data.env.PackageInstallStatus
import com.androidharness.app.workspace.ChatWorkspaceFs
import com.androidharness.app.workspace.SafFs
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID

data class PluginProgress(val stage: String = "", val bytes: Long = 0, val total: Long? = null, val detail: String = "",
    val packages: PackageInstallStatus? = null)

/** A marketplace or repository holds several plugins; the user picks which one to install. */
class PluginUpToDate(message: String) : IllegalStateException(message)

class MarketplaceChoices(val listings: List<PluginListing>) : IllegalStateException("Choose which plugin to install.")

/** What a pasted request turned into before anything is downloaded. */
sealed interface PluginRequest {
    data class Install(val origin: PluginOrigin) : PluginRequest
    /** Running [command] is the only way to get the plugin's files, so the user approves it first. */
    data class RunInstaller(val command: String, val packageName: String, val reason: String) : PluginRequest
    data class MarketplaceAdded(val source: MarketplaceSource, val listings: List<PluginListing>) : PluginRequest
}

/**
 * A value a plugin reads: a declared setting (Claude Code userConfig) or an {env:NAME} its servers use.
 * Values are saved as configuration variables, and [sensitive] ones as encrypted secrets.
 */
data class PluginSetting(val key: String, val title: String, val description: String = "", val sensitive: Boolean = false,
    val required: Boolean = false, val default: String? = null)

/** One catalog section of Discover. A failed source reports [error] and leaves the others usable. */
data class CatalogSection(val title: String, val listings: List<PluginListing>, val error: String? = null, val repo: String = "")

class PluginManager(
    private val context: Context,
    val revision: MutableStateFlow<Long>,
    private val downloads: PluginDownloads = PluginDownloads(),
    private val runtime: () -> PluginRuntime? = { null },
) {
    val store = PluginStore(File(context.filesDir, "plugins")) { revision.value += 1 }
    val marketplaces = MarketplaceStore(File(context.filesDir, "plugins/marketplaces.json"))
    private val previews = File(context.cacheDir, "plugin-previews").apply { mkdirs() }
    private val catalogCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<PluginListing>>>()
    /** Plugins' command-line tools, one folder per plugin name, outside the checked plugin files. */
    val toolsRoot = File(context.filesDir, "plugins/tools")
    init {
        previews.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > 24 * 60 * 60 * 1000 }.forEach { it.deleteRecursively() }
        // A damaged registry lists nothing; its tools stay until it is repaired.
        runCatching { store.list() }.onSuccess { records -> PluginTools.prune(toolsRoot, records.map { it.name }.toSet()) }
    }

    fun workspaceScope(workspace: WorkspaceFs): String {
        val fs = (workspace as? ChatWorkspaceFs)?.primary?.fs ?: workspace
        val identity = when (fs) {
            is SafFs -> fs.treeUri.toString()
            is com.androidharness.app.workspace.SshFs -> "ssh:${fs.location.connectionId}:${fs.root}"
            else -> fs.shellRoot?.canonicalPath ?: fs.displayPath
        }
        return "project:${HarnessConfig.digest(identity)}"
    }
    fun configurationSources(workspace: WorkspaceFs) = store.configurationSources(workspaceScope(workspace))
    fun managed(workspace: WorkspaceFs) = store.managed(workspaceScope(workspace))

    /** The settings [record] declares, then any {env:NAME} its MCP or language servers read that is not one of them. */
    fun settings(record: InstalledPlugin): List<PluginSetting> {
        val manifest = runCatching { Json.parseToJsonElement(store.directory(record).resolve("plugin.json").readText()).jsonObject }.getOrNull() ?: return emptyList()
        fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
        fun JsonElement?.flag() = (this as? JsonPrimitive)?.booleanOrNull == true
        val declared = (manifest["settings"] as? JsonObject).orEmpty().map { (key, value) ->
            val setting = value as? JsonObject ?: JsonObject(emptyMap())
            PluginSetting(key, setting["title"].text() ?: key, setting["description"].text().orEmpty(), setting["sensitive"].flag(),
                setting["required"].flag(), setting["default"].text())
        }
        val referenced = Regex("\\{env:([A-Za-z_][A-Za-z0-9_]*)\\}").findAll(listOfNotNull(manifest["mcp"], manifest["lsp"]).joinToString()).map { it.groupValues[1] }
            .distinct().filter { name -> declared.none { it.key == name } }
            .map { PluginSetting(it, it, sensitive = Regex("(?i)key|token|secret|password|auth").containsMatchIn(it), required = true) }
        return declared + referenced.toList()
    }

    private val autoUpdateMutex = kotlinx.coroutines.sync.Mutex()

    companion object {
        /** How long a foreground pass waits for a background pass before giving up instead of freezing the UI. */
        const val AUTO_UPDATE_LOCK_WAIT_MS = 90_000L
        /** One plugin's whole resolve, download and install; past this it is a recorded failure, not a hang. */
        const val AUTO_UPDATE_PLUGIN_TIMEOUT_MS = 10 * 60_000L
    }

    /**
     * Updates every enabled, unpinned plugin whose own automatic-update
     * toggle is on, global and project alike, at most once per [every]
     * unless [force] (the UI's update-all). A plugin whose source has
     * not moved is not
     * downloaded again. Installing over the old record preserves its scope,
     * enabled state, project overrides and toggle. Failures are reported to
     * the caller instead of swallowed, and the installed version keeps
     * working; the check time is still stamped so a broken source is retried
     * on the next interval, not on every app start. Overlapping passes (app
     * start plus the periodic worker) collapse into one.
     */
    suspend fun autoUpdate(
        every: Long = 60 * 60 * 1000L,
        force: Boolean = false,
        onlyIds: Set<String>? = null,
        waitForLock: Boolean = false,
    ): PluginAutoUpdateResult {
        // Bounded wait: a background pass stuck on a slow source used to
        // hold this lock while the Plugins screen waited with every
        // control greyed out and no way to cancel. Giving up reports
        // skippedBusy, which the screen now says out loud.
        val locked = if (waitForLock) {
            withTimeoutOrNull(AUTO_UPDATE_LOCK_WAIT_MS) { autoUpdateMutex.lock(); true } ?: false
        } else autoUpdateMutex.tryLock()
        if (!locked) return PluginAutoUpdateResult(skippedBusy = true)
        try {
            val now = System.currentTimeMillis()
            val due = PluginAutoUpdatePolicy.due(
                withContext(Dispatchers.IO) { runCatching { store.list() }.getOrDefault(emptyList()) },
                now, every, force,
            ).filter { onlyIds == null || it.id in onlyIds }
            val updated = mutableListOf<String>()
            val unchanged = mutableListOf<String>()
            val failures = mutableListOf<Pair<String, String>>()
            for (record in due) {
                var completed = false
                val tracker = PluginUpdateTracker(
                    plugin = record.name,
                    installedVersion = PluginIdentity.versionLabel(record),
                    sourceKind = record.origin.kind,
                    sourceHost = pluginSourceHost(PluginAutoUpdatePolicy.updateOrigin(record.origin)),
                    timeoutMs = AUTO_UPDATE_PLUGIN_TIMEOUT_MS,
                )
                var remoteRevision = ""
                try {
                  withContext(PluginUpdateContext(tracker)) {
                  withTimeout(AUTO_UPDATE_PLUGIN_TIMEOUT_MS) {
                    // Pinned and disabled plugins never reach this loop
                    // (see PluginAutoUpdatePolicy.willAutoUpdate), and the
                    // origin is resolved as installed, never un-pinned.
                    val updateOrigin = PluginAutoUpdatePolicy.updateOrigin(record.origin)
                    tracker.phase("checking remote revision", "lightweight check ${updateOrigin.kind}")
                    val latest = downloads.resolveRevision(updateOrigin)
                    remoteRevision = latest.revision
                    tracker.phase("checking revision", "remote revision ${PluginAutoUpdatePolicy.shortRevision(latest.revision)}")
                    if (PluginAutoUpdatePolicy.sameRevision(record.revision, latest.revision)) {
                        withContext(Dispatchers.IO) {
                            store.markCurrent(record.id, latest.revision, result = "up to date")
                        }
                        unchanged += record.name
                    } else {
                        val prepared = prepare(updateOrigin, record, resolvedOverride = latest) { progress ->
                            val phase = when (progress.stage) {
                                "Resolving source" -> "resolving source"
                                "Downloading" -> "downloading"
                                "Checking bundle" -> "verifying and extracting bundle"
                                else -> progress.stage.lowercase()
                            }
                            tracker.progress(phase, progress.bytes, progress.total, phase)
                        }
                        if (prepared.digest == record.digest) {
                            // Repo HEAD moved but this plugin bundle did not:
                            // record the new repo revision, skip reinstall.
                            withContext(Dispatchers.IO) {
                                discard(prepared)
                                store.markCurrent(
                                    record.id, latest.revision,
                                    result = "plugin unchanged at new repo revision",
                                )
                            }
                            unchanged += record.name
                        } else {
                            // Installing a tool runs its build, which the user approves; an update in the background never does.
                            tracker.phase("installing plugin", "install prepared bundle")
                            val (_, runtimeProblem) = install(prepared, record.scope, record.scopeLabel, runTools = false) { progress ->
                                tracker.progress(progress.stage, progress.bytes, progress.total, progress.stage)
                            }
                            if (runtimeProblem != null) {
                                val diagnostic = tracker.runtimeProblem(runtimeProblem)
                                val message = diagnostic.summary()
                                failures += record.name to message
                                withContext(Dispatchers.IO) {
                                    runCatching { store.setUpdateFailure(record.id, message, diagnostics = diagnostic.copyText(),
                                        remoteRevision = remoteRevision, phase = diagnostic.phase) }
                                }
                            } else {
                                tracker.phase("update complete", "installed new version")
                                updated += record.name
                            }
                        }
                    }
                    completed = true
                  }
                  }
                } catch (e: TimeoutCancellationException) {
                    // A parent cancel also lands here; only a timeout of
                    // this plugin alone becomes a recorded failure.
                    if (!currentCoroutineContext().isActive) throw e
                    val diagnostic = tracker.fail(
                        e,
                        "Update timed out after ${AUTO_UPDATE_PLUGIN_TIMEOUT_MS / 60_000} minutes",
                        timedOut = true,
                    )
                    val message = diagnostic.summary()
                    failures += record.name to message
                    completed = true
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { store.setUpdateFailure(record.id, message, diagnostics = diagnostic.copyText(),
                            remoteRevision = remoteRevision, phase = diagnostic.phase) }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val diagnostic = tracker.fail(e, e.message ?: "Update failed.")
                    val message = diagnostic.summary()
                    failures += record.name to message
                    completed = true
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { store.setUpdateFailure(record.id, message, diagnostics = diagnostic.copyText(),
                            remoteRevision = remoteRevision, phase = diagnostic.phase) }
                    }
                } finally {
                    // A cancelled pass checked nothing, so it must not stamp
                    // checkedAt and push the next background retry out by
                    // the whole interval.
                    if (completed) withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { store.touchChecked(record.id) }
                    }
                }
            }
            return PluginAutoUpdateResult(updated, unchanged, failures, checkedIds = due.map { it.id }.toSet())
        } finally {
            autoUpdateMutex.unlock()
        }
    }

    /** Reads a pasted command, package, link or JSON. Only package metadata and marketplace files are fetched. */
    suspend fun request(input: String): PluginRequest = when (val parsed = InstallCommands.parse(input)) {
        is InstallRequest.Source -> PluginRequest.Install(parsed.origin)
        is InstallRequest.Marketplace -> {
            val listings = marketplaceListings(parsed.source, refresh = true)
            runCatching { marketplaces.add(parsed.source) }
            PluginRequest.MarketplaceAdded(parsed.source, listings)
        }
        is InstallRequest.MarketplacePlugin -> PluginRequest.Install(findInMarketplaces(parsed.plugin, parsed.marketplace).origin)
        is InstallRequest.Run -> runRequest(parsed)
    }
    private suspend fun runRequest(run: InstallRequest.Run): PluginRequest {
        val server = if (run.runner == "uvx") Regex("(^|[-_.])mcp([-_.]|$)").containsMatchIn(run.pkg) else {
            val pkg = downloads.npmVersion(run.pkg, run.version)
            val keywords = pkg["keywords"]?.let { it as? JsonArray }.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
            val deps = pkg["dependencies"]?.let { it as? JsonObject }?.keys.orEmpty()
            "@modelcontextprotocol/sdk" in deps || keywords.any { "mcp" in it || "modelcontextprotocol" in it } ||
                Regex("(^|[-/@])mcp([-/]|$)").containsMatchIn(run.pkg)
        }
        if (server) {
            val name = PluginAdapter.sanitizeName(run.pkg.substringAfterLast('/'), "server").take(32)
            val words = run.command.let(InstallCommands::tokenize)
            return PluginRequest.Install(PluginOrigin("mcp", buildJsonObject { put(name, buildJsonObject {
                put("command", words.first()); put("args", JsonArray(words.drop(1).map(::JsonPrimitive)))
            }) }.toString(), run.version, name = name))
        }
        return PluginRequest.RunInstaller(run.command, run.pkg, "${run.pkg} installs its files by running a command.")
    }
    private suspend fun findInMarketplaces(plugin: String, marketplace: String): PluginListing {
        val sources = marketplaces.list().filter { marketplace.isBlank() || it.repo.equals(marketplace, true) || it.name.equals(marketplace, true) ||
            it.repo.substringAfter('/').equals(marketplace, true) }
        for (source in sources) {
            val listing = runCatching { marketplaceListings(source) }.getOrDefault(emptyList()).firstOrNull { it.name.equals(plugin, true) }
            if (listing != null) return listing
        }
        // Marketplace names are not repository names; search every added marketplace before giving up.
        if (marketplace.isNotBlank()) marketplaces.list().forEach { source ->
            runCatching { marketplaceListings(source) }.getOrDefault(emptyList()).firstOrNull { it.name.equals(plugin, true) && it.source.equals(marketplace, true) }?.let { return it }
        }
        error(if (marketplace.isBlank()) "No added marketplace has a plugin named $plugin. Add its marketplace first."
            else "Marketplace $marketplace is not added, or it has no plugin named $plugin. Add it with /plugin marketplace add owner/repo.")
    }

    suspend fun marketplaceListings(source: MarketplaceSource, refresh: Boolean = false): List<PluginListing> {
        val key = "market:${source.repo.lowercase()}@${source.ref}"
        catalogCache[key]?.takeIf { !refresh && System.currentTimeMillis() - it.first < 30 * 60 * 1000 }?.let { return it.second }
        val document = downloads.marketplace(source)
        val label = source.name.ifBlank { (document["name"] as? JsonPrimitive)?.contentOrNull ?: source.repo }
        val base = when {
            !source.repo.startsWith("https://") -> PluginOrigin("github", source.repo, source.ref)
            source.repo.substringBefore('?').endsWith(".json") -> PluginOrigin("url", source.repo, source.ref)
            else -> PluginOrigin("git", source.repo, source.ref)
        }
        return PluginMarketplaces.entries(document, base, label).also {
            catalogCache[key] = System.currentTimeMillis() to it
        }
    }
    /** Searches every catalog at once. Each section fails on its own, so one slow or blocked source never empties Discover. */
    suspend fun search(query: String): List<CatalogSection> = coroutineScope {
        val text = query.trim()
        val markets = marketplaces.list().map { source ->
            async {
                runCatching { marketplaceListings(source) }.fold(
                    { all -> CatalogSection(source.name.ifBlank { source.repo }, if (text.isBlank()) all else all.filter { it.matches(text) }, repo = source.repo) },
                    { CatalogSection(source.name.ifBlank { source.repo }, emptyList(), it.message ?: "Could not load this marketplace.", source.repo) })
            }
        }
        val remote = listOf("MCP registry" to suspend { downloads.searchMcpRegistry(text) }, "GitHub" to suspend { downloads.searchGitHub(text) },
            "npm" to suspend { downloads.searchNpm(text) }).map { (title, load) ->
            async {
                val key = "$title:$text"
                catalogCache[key]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60 * 1000 }?.let { return@async CatalogSection(title, it.second) }
                runCatching { withTimeout(20_000) { load() } }.fold(
                    { catalogCache[key] = System.currentTimeMillis() to it; CatalogSection(title, it) },
                    { CatalogSection(title, emptyList(), it.message ?: "Search failed.") })
            }
        }
        val featured = PluginMarketplaces.featured.filter { text.isBlank() || it.matches(text) }
        listOf(CatalogSection("Featured", featured)) + markets.awaitAll() + remote.awaitAll()
    }
    /** Sections that can show more results. */
    val pagedSections = setOf("MCP registry", "GitHub", "npm")
    /** The next [page] of one searchable section, for Discover's "Load more". */
    suspend fun more(section: String, query: String, page: Int): List<PluginListing> = withTimeout(20_000) {
        when (section) {
            "MCP registry" -> downloads.searchMcpRegistry(query.trim(), page)
            "GitHub" -> downloads.searchGitHub(query.trim(), page)
            "npm" -> downloads.searchNpm(query.trim(), page)
            else -> emptyList()
        }
    }
    private val repoStats = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, PluginDownloads.RepoStats?>>()
    /**
     * Adds GitHub stars and dates to listings that link to a repository but did not come with them.
     * At most [limit] repositories are asked per call and answers are kept for six hours, so the
     * unauthenticated rate limit is never spent on one screen. A repository that fails stays unranked.
     */
    suspend fun withRepoStats(sections: List<CatalogSection>, limit: Int = 24): List<CatalogSection> = coroutineScope {
        // Signed out, GitHub allows 60 requests an hour per address, which star counts alone would use up before an install.
        if (!downloads.githubSignedIn()) return@coroutineScope sections
        val now = System.currentTimeMillis()
        val wanted = sections.flatMap { it.listings }.filter { it.stars == null }.mapNotNull(PluginCatalog::githubRepo)
            .map(String::lowercase).distinct().filter { repo ->
                // A failure is usually the rate limit, so it is asked again sooner than a real answer.
                repoStats[repo]?.takeIf { now - it.first < if (it.second == null) 15 * 60 * 1000 else 6 * 60 * 60 * 1000 } == null
            }.take(limit)
        wanted.map { repo -> async {
            repoStats[repo] = now to runCatching { withTimeout(10_000) { downloads.githubStats(repo) } }.getOrNull()
        } }.awaitAll()
        sections.map { section -> section.copy(listings = section.listings.map { listing ->
            if (listing.stars != null) return@map listing
            val stats = PluginCatalog.githubRepo(listing)?.lowercase()?.let { repoStats[it]?.second } ?: return@map listing
            listing.copy(stars = stats.stars, updatedAt = listing.updatedAt ?: stats.updatedAt, createdAt = listing.createdAt ?: stats.createdAt)
        }) }
    }
    private fun PluginListing.matches(text: String) = text.split(Regex("\\s+")).all { word ->
        name.contains(word, true) || description.contains(word, true) || category.contains(word, true) || publisher.contains(word, true)
    }
    fun addMarketplace(input: String): MarketplaceSource {
        val source = when (val parsed = InstallCommands.parse(input)) {
            is InstallRequest.Marketplace -> parsed.source
            is InstallRequest.Source -> if (parsed.origin.kind == "github") MarketplaceSource(parsed.origin.target, parsed.origin.ref) else null
            else -> null
        } ?: error("Enter the marketplace's GitHub repository, such as owner/repo.")
        marketplaces.add(source)
        return source
    }
    fun removeMarketplace(repo: String) { marketplaces.remove(repo); catalogCache.keys.removeAll { it.startsWith("market:${repo.lowercase()}@") } }

    suspend fun prepare(
        origin: PluginOrigin,
        update: InstalledPlugin? = null,
        resolvedOverride: ResolvedPluginDownload? = null,
        progress: (PluginProgress) -> Unit = {},
    ): PreparedPlugin {
        val existingTracker = currentCoroutineContext()[PluginUpdateContext]?.tracker
        if (update == null || existingTracker != null) {
            return prepareInternal(origin, update, resolvedOverride, progress)
        }
        val tracker = PluginUpdateTracker(
            plugin = update.name,
            installedVersion = PluginIdentity.versionLabel(update),
            sourceKind = origin.kind,
            sourceHost = pluginSourceHost(origin),
            timeoutMs = AUTO_UPDATE_PLUGIN_TIMEOUT_MS,
        )
        var remoteRevision = ""
        return try {
            withContext(PluginUpdateContext(tracker)) {
                val resolved = if (resolvedOverride != null) resolvedOverride
                    else if (origin.kind in PluginAutoUpdatePolicy.updatableKinds) {
                        progress(PluginProgress("Checking remote revision"))
                        downloads.resolveRevision(origin)
                    } else null
                remoteRevision = resolved?.revision.orEmpty()
                if (resolved != null && PluginAutoUpdatePolicy.sameRevision(update.revision, resolved.revision)) {
                    withContext(Dispatchers.IO) {
                        store.markCurrent(update.id, resolved.revision, result = "up to date")
                    }
                    throw PluginUpToDate(
                        "${update.name} is up to date at revision " +
                            "${PluginAutoUpdatePolicy.shortRevision(resolved.revision)}. No download was started."
                    )
                }
                prepareInternal(origin, update, resolved) { item ->
                    val phase = when (item.stage) {
                        "Resolving source" -> "resolving source"
                        "Downloading" -> "downloading"
                        "Checking bundle" -> "verifying and extracting bundle"
                        else -> item.stage.lowercase()
                    }
                    tracker.progress(phase, item.bytes, item.total, phase)
                    progress(item)
                }
            }
        } catch (e: PluginUpToDate) { throw e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val diagnostic = tracker.fail(e, e.message ?: "Update failed.")
            val message = diagnostic.summary()
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    store.setUpdateFailure(update.id, message, diagnostics = diagnostic.copyText(),
                        remoteRevision = remoteRevision, phase = diagnostic.phase)
                }
            }
            throw IllegalStateException(message, e)
        }
    }

    private suspend fun prepareInternal(
        origin: PluginOrigin,
        update: InstalledPlugin? = null,
        resolvedOverride: ResolvedPluginDownload? = null,
        progress: (PluginProgress) -> Unit = {},
    ): PreparedPlugin {
        val temporary = withContext(Dispatchers.IO) { File(previews, UUID.randomUUID().toString()).apply { mkdirs() } }
        try {
            val resolved = resolvedOverride ?: if (origin.kind in setOf("npm", "github", "url", "git")) {
                progress(PluginProgress("Resolving source")); downloads.resolve(origin)
            } else null
            val revision = resolved?.revision ?: if (origin.kind == "mcp") origin.ref.trim() else ""
            val files = File(temporary, "files")
            val skipped = when (origin.kind) {
                "npm", "github", "url", "git" -> {
                    val archive = File(temporary, "download")
                    progress(PluginProgress("Downloading"))
                    downloads.download(requireNotNull(resolved), archive) { n, total -> progress(PluginProgress("Downloading", n, total)) }
                    withContext(Dispatchers.IO) {
                        progress(PluginProgress("Checking bundle"))
                        PluginArchives.extract(archive, files).also { archive.delete() }
                    }
                }
                "archive" -> withContext(Dispatchers.IO) {
                    progress(PluginProgress("Reading archive"))
                    val archive = File(temporary, "download")
                    context.contentResolver.openInputStream(Uri.parse(origin.target))?.use { input -> archive.outputStream().use { out ->
                        PluginArchives.copyLimited(input, out, PluginArchives.MAX_DOWNLOAD)
                    } } ?: error("Cannot open plugin archive. Select it again.")
                    PluginArchives.extract(archive, files).also { archive.delete() }
                }
                "folder" -> withContext(Dispatchers.IO) {
                    progress(PluginProgress("Reading folder"))
                    PluginArchives.copyFolder(ConfigDocumentFs(context, Uri.parse(origin.target)).resolve("."), files)
                }
                "builtin" -> withContext(Dispatchers.IO) { files.mkdirs(); PluginStarters.materialize(origin.target, files); emptyList() }
                "mcp" -> withContext(Dispatchers.IO) { files.mkdirs(); materializeMcp(origin, files); emptyList() }
                "installer" -> {
                    val env = runtime() ?: error("Installer commands need the Linux environment, which is not available.")
                    val needed = env.available(PluginInstallers.runtimesFor(origin.target) + "bash")
                    progress(PluginProgress("Installing runtime", detail = needed.joinToString(", ")))
                    env.install(needed, "Plugin installer") { progress(PluginProgress("Installing runtime", detail = needed.joinToString(", "), packages = it)) }
                    progress(PluginProgress("Running installer", detail = origin.target))
                    val run = File(temporary, "run").apply { mkdirs() }
                    PluginInstallers.run(env, origin.target, run) { progress(PluginProgress("Running installer", detail = it)) }
                    withContext(Dispatchers.IO) { PluginArchives.copyLocal(run, files).also { run.deleteRecursively() } }
                }
                else -> error("Unsupported plugin source.")
            }
            return withContext(Dispatchers.IO) {
                ensureActive()
                progress(PluginProgress("Checking bundle"))
                val adapted = PluginAdapter.adapt(files, origin, fallbackName(origin))
                if (adapted.choices.isNotEmpty()) throw MarketplaceChoices(adapted.choices)
                val bundle = adapted.root
                if (skipped.isNotEmpty()) appendNotes(bundle, listOf("Left out ${skipped.size} file(s) that were unsafe or too large: " + skipped.take(5).joinToString("; ")))
                val contents = PluginManifest.inspect(bundle)
                if (update != null) require(contents.name == update.name) { "The source returned a different plugin; update was refused." }
                PreparedPlugin(temporary.name, bundle, resolved?.origin?.copy(entry = origin.entry, marketplace = origin.marketplace, name = origin.name,
                    subdirectory = origin.subdirectory) ?: origin, revision, contents, PluginManifest.digest(bundle), update?.id, update?.digest)
            }
        } catch (e: Exception) { withContext(NonCancellable + Dispatchers.IO) { temporary.deleteRecursively() }; throw e }
    }
    private fun fallbackName(origin: PluginOrigin): String = origin.name.ifBlank {
        when (origin.kind) {
            "npm" -> origin.target.substringAfterLast('/')
            "github" -> origin.subdirectory.substringAfterLast('/').ifBlank { origin.target.substringAfterLast('/') }
            "installer" -> InstallCommands.tokenize(origin.target).drop(1).firstOrNull { !it.startsWith("-") }?.substringAfterLast('/')?.substringBefore('@') ?: "installed"
            "url" -> origin.target.substringAfterLast('/').substringBefore('.')
            else -> Uri.parse(origin.target).lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.substringBefore('.') ?: "plugin"
        }
    }
    private fun appendNotes(bundle: File, notes: List<String>) {
        val manifest = bundle.resolve("plugin.json")
        val current = Json.parseToJsonElement(manifest.readText()).jsonObject
        val merged = (current["notes"] as? JsonArray).orEmpty() + notes.map(::JsonPrimitive)
        manifest.writeText(JsonObject(current + ("notes" to JsonArray(merged.distinct()))).toString())
    }
    private fun materializeMcp(origin: PluginOrigin, folder: File) {
        val servers = Json.parseToJsonElement(origin.target).jsonObject
        val notes = mutableListOf<String>()
        val converted = servers.mapNotNull { (key, value) ->
            val server = value as? JsonObject ?: return@mapNotNull null
            PluginMcp.convert(server) { notes += "$key: $it" }?.let { key.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').take(32).ifBlank { "server" } to it }
        }.toMap()
        require(converted.isNotEmpty()) { "The MCP configuration has no usable server." }
        val name = PluginAdapter.sanitizeName(origin.name.ifBlank { converted.keys.first() }, "mcp-server")
        val needsKeys = converted.values.flatMap { server -> listOf("env", "headers").flatMap { (server[it] as? JsonObject)?.values.orEmpty() } }
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.flatMap { Regex("\\{env:([^}]+)\\}").findAll(it).map { m -> m.groupValues[1] } }.distinct()
        if (needsKeys.isNotEmpty()) notes += "Set ${needsKeys.joinToString(", ")} in Configuration settings, under variables, before the server can sign in."
        folder.resolve("plugin.json").writeText(buildJsonObject {
            put("name", name); if (origin.ref.isNotBlank()) put("version", origin.ref.trim()); put("format", "MCP server")
            put("description", "MCP server${if (converted.size > 1) "s" else ""}: ${converted.keys.joinToString(", ")}")
            put("mcp", JsonObject(converted))
            if (notes.isNotEmpty()) put("notes", JsonArray(notes.map(::JsonPrimitive)))
        }.toString())
    }

    /**
     * Installs the runtimes the bundle needs, then the bundle, then its command-line tools when [runTools] is on.
     * A runtime failure keeps the plugin and is returned; each tool's state is saved on the returned record.
     */
    suspend fun install(prepared: PreparedPlugin, scope: String, label: String, runTools: Boolean = true,
        progress: (PluginProgress) -> Unit = {}): Pair<InstalledPlugin, String?> {
        val existingTracker = currentCoroutineContext()[PluginUpdateContext]?.tracker
        val replacing = prepared.replacing?.let { id ->
            withContext(Dispatchers.IO) { runCatching { store.list().firstOrNull { it.id == id } }.getOrNull() }
        }
        if (replacing == null || existingTracker != null) {
            return installInternal(prepared, scope, label, runTools, progress)
        }
        val tracker = PluginUpdateTracker(
            plugin = replacing.name,
            installedVersion = PluginIdentity.versionLabel(replacing),
            sourceKind = prepared.origin.kind,
            sourceHost = pluginSourceHost(prepared.origin),
            timeoutMs = AUTO_UPDATE_PLUGIN_TIMEOUT_MS,
        )
        tracker.phase("installing plugin", "install prepared bundle")
        return try {
            val result = withContext(PluginUpdateContext(tracker)) {
                installInternal(prepared, scope, label, runTools) { item ->
                    tracker.progress(item.stage.lowercase(), item.bytes, item.total, item.stage)
                    progress(item)
                }
            }
            val runtimeProblem = result.second
            if (runtimeProblem != null) {
                val diagnostic = tracker.runtimeProblem(runtimeProblem)
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching {
                        store.setUpdateFailure(result.first.id, diagnostic.summary(),
                            diagnostics = diagnostic.copyText(),
                            remoteRevision = prepared.revision, phase = diagnostic.phase)
                    }
                }
            } else {
                tracker.phase("update complete", "installed new version")
            }
            result
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val diagnostic = tracker.fail(e, e.message ?: "Update failed.")
            val message = diagnostic.summary()
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    store.setUpdateFailure(replacing.id, message, diagnostics = diagnostic.copyText(),
                        remoteRevision = prepared.revision, phase = diagnostic.phase)
                }
            }
            throw IllegalStateException(message, e)
        }
    }

    private suspend fun installInternal(prepared: PreparedPlugin, scope: String, label: String, runTools: Boolean = true,
        progress: (PluginProgress) -> Unit = {}): Pair<InstalledPlugin, String?> {
        try {
            var runtimeProblem: String? = null
            var missing = emptyList<String>()
            val env = runtime()
            val tools = prepared.contents.tools
            val runtimes = prepared.contents.runtimes
            if (runtimes.isNotEmpty()) {
                if (env == null) runtimeProblem = "Install ${runtimes.joinToString(", ")} in Settings, Terminal and environment."
                else try {
                    val needed = env.available(runtimes + "bash")
                    missing = runtimes.filter { it !in needed }
                    progress(PluginProgress("Installing runtime", detail = needed.joinToString(", ")))
                    env.install(needed, "Plugin ${prepared.contents.name}") { progress(PluginProgress("Installing runtime", detail = needed.joinToString(", "), packages = it)) }
                    if (missing.isNotEmpty()) runtimeProblem = "${missing.joinToString(", ")} is not offered by the Linux package repository."
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { runtimeProblem = e.message ?: "Runtime installation failed." }
            }
            progress(PluginProgress("Installing plugin"))
            var record = withContext(Dispatchers.IO) { store.install(prepared, scope, label) }
            if (tools.isEmpty()) {
                if (record.tools.isNotEmpty()) record = withContext(Dispatchers.IO) { store.setTools(record.id, emptyList()) } ?: record
                return record to runtimeProblem
            }
            val statuses = when {
                !runTools -> PluginTools.pending(tools, record.tools)
                env == null || (runtimeProblem != null && missing.isEmpty()) -> tools.map {
                    PluginToolStatus(it.name, PluginToolStatus.FAILED, runtimeProblem ?: "The Linux environment is not available.", System.currentTimeMillis())
                }
                else -> installTools(env, record, tools, missing, progress)
            }
            if (runTools) withContext(Dispatchers.IO) { removeUndeclaredTools(record.name, tools) }
            record = withContext(Dispatchers.IO) { store.setTools(record.id, statuses) } ?: record
            return record to runtimeProblem
        } finally { withContext(NonCancellable + Dispatchers.IO) { discard(prepared) } }
    }

    /** Installs or reinstalls the tools of [record], all of them or only [only]. Returns the updated record. */
    suspend fun installTools(record: InstalledPlugin, only: String? = null, progress: (PluginProgress) -> Unit = {}): InstalledPlugin {
        val contents = withContext(Dispatchers.IO) { store.contents(record) }
        val tools = contents.tools.filter { only == null || it.name == only }
        require(tools.isNotEmpty()) { "This plugin has no command-line tool to install." }
        val env = runtime() ?: error("Command-line tools need the Linux environment. Set it up in Settings, Terminal and environment.")
        val packages = tools.flatMap { it.packages }.distinct()
        val needed = env.available(packages + "bash")
        progress(PluginProgress("Installing runtime", detail = needed.joinToString(", ")))
        env.install(needed, "Plugin ${record.name}") { progress(PluginProgress("Installing runtime", detail = needed.joinToString(", "), packages = it)) }
        val statuses = installTools(env, record, tools, packages.filter { it !in needed }, progress)
        if (only == null) withContext(Dispatchers.IO) { removeUndeclaredTools(record.name, contents.tools) }
        val merged = contents.tools.map { tool ->
            statuses.firstOrNull { it.name == tool.name } ?: record.tools.firstOrNull { it.name == tool.name }
                ?: PluginToolStatus(tool.name, PluginToolStatus.MISSING, "Not installed yet.")
        }
        return withContext(Dispatchers.IO) { store.setTools(record.id, merged) } ?: error("Plugin was removed.")
    }
    private suspend fun installTools(env: PluginRuntime, record: InstalledPlugin, tools: List<PluginTool>, missing: List<String>,
        progress: (PluginProgress) -> Unit): List<PluginToolStatus> {
        val bundle = withContext(Dispatchers.IO) { store.directory(record) }
        return tools.map { tool ->
            val absent = tool.packages.filter { it in missing }
            if (absent.isNotEmpty()) PluginToolStatus(tool.name, PluginToolStatus.FAILED,
                "${absent.joinToString(", ")} is not offered by the Linux package repository for this phone.", System.currentTimeMillis())
            else {
                progress(PluginProgress("Installing ${tool.name}", detail = PluginTools.preview(tool)))
                PluginTools.install(env, toolsRoot, record.name, bundle, tool) { progress(PluginProgress("Installing ${tool.name}", detail = it)) }
            }
        }
    }
    private fun removeUndeclaredTools(plugin: String, tools: List<PluginTool>) {
        val declared = tools.map { it.name }.toSet()
        PluginTools.folder(toolsRoot, plugin).listFiles().orEmpty().filter { it.isDirectory && it.name !in declared }.forEach { it.deleteRecursively() }
    }

    /** Uninstalls [record] and, once no installed plugin has its name, deletes its tools. */
    fun uninstall(record: InstalledPlugin) {
        store.uninstall(record.id)
        if (store.list().none { it.name == record.name }) PluginTools.folder(toolsRoot, record.name).deleteRecursively()
    }
    fun discard(prepared: PreparedPlugin) {
        require(Regex("[a-f0-9-]{36}").matches(prepared.token))
        File(previews, prepared.token).deleteRecursively()
    }
}

/** Real, bundled starter packs; community search results are labelled separately. */
object PluginStarters {
    val listings = listOf(
        PluginListing("review-workflow", "A code-review skill and instructions for reporting verified findings.", "1.0.0", PluginOrigin("builtin", "review-workflow"), "AndroidHarness", true, kind = "skill", source = "Built in"),
        PluginListing("test-workflow", "A regression-testing skill and instructions for checking changes.", "1.0.0", PluginOrigin("builtin", "test-workflow"), "AndroidHarness", true, kind = "skill", source = "Built in"),
    )
    fun materialize(id: String, folder: File) {
        val entry = listings.firstOrNull { it.origin.target == id } ?: error("Unknown starter pack.")
        val body = when (id) {
            "review-workflow" -> "Review the current diff and relevant callers. Prioritize actionable defects and cite exact files. Distinguish verified behavior from assumptions. Do not edit files unless the user asks."
            "test-workflow" -> "Choose checks that exercise the changed behavior and likely regressions. Use the available project toolchain. Report commands and actual outcomes. Never claim a check passed without its successful result."
            else -> error("Unknown starter pack.")
        }
        folder.resolve("instructions.md").writeText("# ${entry.name}\n\n$body\n")
        val skillDir = folder.resolve("skills/${entry.name}").apply { mkdirs() }
        skillDir.resolve("SKILL.md").writeText("---\nname: ${entry.name}\ndescription: ${entry.description}\ncategory: development\n---\n\n$body\n")
        folder.resolve("plugin.json").writeText(buildJsonObject {
            put("name", entry.name); put("version", entry.version); put("description", entry.description)
            put("instructions", buildJsonArray { add("instructions.md") }); put("skills", buildJsonArray { add("skills") })
        }.toString())
    }
}
