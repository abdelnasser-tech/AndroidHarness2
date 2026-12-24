package com.androidharness.app.plugins

import com.androidharness.app.config.ConfigSource
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.data.MassImportMode
import com.androidharness.app.data.MassTransfer
import com.androidharness.app.workspace.FileFs
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Plugins that load for one workspace, and the name and reason of each one that could not be read. */
data class ManagedPlugins(val sources: List<ConfigSource>, val problems: Map<String, String> = emptyMap())

/** An app-owned registry. Shared harness.json files are never rewritten by package operations. */
class PluginStore(private val root: File, private val onChanged: () -> Unit = {}) {
    private val lock = Any()
    private val index = File(root, "installed.json")
    private val packages = File(root, "packages").apply { mkdirs() }
    private val verified = mutableMapOf<String, String>()
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = false }
    init {
        // Called before runs resume at process startup. Old snapshots keep immutable files until then.
        runCatching { pruneUnused() } // A damaged registry must not crash app startup; list/load report it for repair.
    }
    /**
     * Deletes package folders no installed plugin points at. Safe at startup, and later only while no run or
     * MCP process can hold an old revision (Storage cleanup waits for that). Returns the folders removed.
     */
    fun pruneUnused(): Int = synchronized(lock) {
        val active = read().map { it.directory }.toSet()
        val unused = packages.listFiles().orEmpty().filter { it.name !in active }
        unused.forEach { folder ->
            Files.walk(folder.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
        unused.size
    }
    private fun read(): List<InstalledPlugin> {
        if (!index.exists()) return emptyList()
        return json.decodeFromString(ListSerializer(InstalledPlugin.serializer()), index.readText()).also { records ->
            require(records.map { it.id }.distinct().size == records.size) { "Invalid plugin registry." }
            records.forEach { require(Regex("[a-f0-9-]{36}").matches(it.directory) && Regex("[a-f0-9-]{36}").matches(it.id)) { "Invalid plugin installation identity." } }
        }
    }
    private fun write(records: List<InstalledPlugin>) {
        root.mkdirs()
        val temporary = File(root, ".installed-${UUID.randomUUID()}.tmp")
        try {
            java.io.FileOutputStream(temporary).use { out -> out.write(json.encodeToString(ListSerializer(InstalledPlugin.serializer()), records).toByteArray()); out.fd.sync() }
            Files.move(temporary.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
        onChanged()
    }
    fun registryBroken(): Boolean = synchronized(lock) { runCatching { read() }.isFailure }
    fun resetBrokenRegistry() = synchronized(lock) {
        check(runCatching { read() }.isFailure) { "The plugin registry is readable; reset was not needed." }
        Files.copy(index.toPath(), File(root, "installed-damaged-${UUID.randomUUID()}.json").toPath())
        write(emptyList())
    }
    private fun checkedDirectory(record: InstalledPlugin): File {
        val folder = directory(record)
        require(folder.isDirectory) { "Plugin '${record.name}' is missing. Reinstall it in Plugins." }
        val files = folder.walkTopDown().onEnter {
            require(!Files.isSymbolicLink(it.toPath())) { "Plugin contains a symbolic link." }
            it == folder || it.name !in PluginArchives.SKIPPED
        }.take(PluginArchives.MAX_FILES + 2).toList()
        require(files.size <= PluginArchives.MAX_FILES + 1) { "Plugin contains too many files." }
        val signature = HarnessConfig.digest(files.sortedBy { it.path }.joinToString("\n") { "${it.relativeTo(folder).invariantSeparatorsPath}:${it.length()}:${it.lastModified()}" })
        if (verified[record.directory] != signature) {
            require(PluginManifest.digest(folder) == record.digest) { "Plugin '${record.name}' changed outside the manager. Disable or reinstall it in Plugins." }
            verified[record.directory] = signature
        }
        return folder
    }
    fun list(): List<InstalledPlugin> = synchronized(lock) { read().sortedWith(compareBy({ it.name }, { it.scopeLabel })) }
    fun directory(record: InstalledPlugin): File = synchronized(lock) {
        require(Regex("[a-f0-9-]{36}").matches(record.directory))
        packages.resolve(record.directory).canonicalFile.also { require(it.parentFile == packages.canonicalFile) }
    }
    fun contents(record: InstalledPlugin): PluginContents = synchronized(lock) {
        val current = read().firstOrNull { it.id == record.id } ?: error("Plugin was removed. Reload the list.")
        require(current.digest == record.digest) { "Plugin changed. Reload the list." }
        PluginManifest.inspect(checkedDirectory(current))
    }
    fun install(prepared: PreparedPlugin, scope: String, scopeLabel: String): InstalledPlugin = synchronized(lock) {
        val records = read()
        val old = prepared.replacing?.let { id -> records.firstOrNull { it.id == id } ?: error("Plugin was removed during update.") }
        if (old != null) {
            require(old.digest == prepared.previousDigest && old.scope == scope) { "Plugin changed while its update was being reviewed. Reload it." }
            require(old.name == prepared.contents.name) { "An update cannot change the plugin identity." }
        }
        require(records.none { it.scope == scope && it.name == prepared.contents.name && it.id != old?.id }) { "This plugin is already installed in this scope. Use Update." }
        require(PluginManifest.digest(prepared.root) == prepared.digest) { "Plugin files changed after the preview. Inspect the bundle again." }
        val checked = PluginManifest.inspect(prepared.root)
        require(checked == prepared.contents) { "Plugin metadata changed after the preview." }
        val dirName = UUID.randomUUID().toString()
        val destination = packages.resolve(dirName)
        require(prepared.root.renameTo(destination)) { "Cannot store plugin files. Nothing was changed." }
        val record = InstalledPlugin(old?.id ?: UUID.randomUUID().toString(), checked.name, checked.version, checked.description,
            prepared.origin, prepared.revision, scope, scopeLabel, dirName, prepared.digest, old?.enabled ?: true, format = checked.format,
            projectOverrides = old?.projectOverrides.orEmpty(), autoUpdate = old?.autoUpdate ?: false,
            // The opt-in stamp is consent for one update source. Replacing
            // the record from a different repository or moving ref (a
            // catalog update, a pin escape) re-quarantines it: the toggle
            // stays as the user left it, but automatic updates pause until
            // they confirm the new source in Plugins.
            autoUpdateOptInAt = if (old != null && PluginAutoUpdatePolicy.sameAutoUpdateSource(old.origin, prepared.origin))
                old.autoUpdateOptInAt else 0,
            checkedAt = if (old != null) System.currentTimeMillis() else 0, tools = old?.tools.orEmpty(),
            remoteRevision = prepared.revision,
            lastUpdateAttemptAt = if (old != null) System.currentTimeMillis() else 0,
            lastUpdateResult = if (old != null) "updated" else "",
            lastUpdatePhase = if (old != null) "update complete" else "")
        try { write(records.filterNot { it.id == old?.id } + record) }
        catch (e: Exception) { destination.deleteRecursively(); throw e }
        record
    }
    /**
     * Every file of [record]'s package as relative-path to file pairs, for a
     * full backup. Symlinks are never followed or included and
     * secret-looking paths (see [MassTransfer.isSecretPath]) are left out,
     * so a restored package may fail its digest check if it genuinely
     * contained such a file; that is deliberate, credentials do not travel.
     * A missing package folder exports as empty.
     */
    fun exportPackageFiles(record: InstalledPlugin): List<Pair<String, File>> = synchronized(lock) {
        val folder = runCatching { directory(record) }.getOrNull()?.takeIf { it.isDirectory }
            ?: return@synchronized emptyList()
        val out = mutableListOf<Pair<String, File>>()
        folder.walkTopDown()
            .onEnter { dir -> dir == folder || !Files.isSymbolicLink(dir.toPath()) }
            .forEach { file ->
                if (!file.isFile || Files.isSymbolicLink(file.toPath())) return@forEach
                val relative = file.relativeTo(folder).invariantSeparatorsPath
                if (!MassTransfer.isSecretPath(relative)) out += relative to file
            }
        out.sortedBy { it.first }
    }

    /**
     * Restores one backed-up package from [stagedDir] (the extracted files
     * of [record]). The staged tree must digest-match [record] exactly or
     * nothing is installed. An existing plugin with the same scope and name
     * is kept and this returns false unless [mode] is
     * [MassImportMode.REPLACE], which removes that record first. The
     * restored plugin always lands disabled with no per-project overrides
     * and automatic updates off: restoring a backup must never silently
     * start running or updating plugin code, the user re-enables it (and
     * its auto-update toggle) in Plugins. Returns true when a record was added.
     */
    fun restorePackage(record: InstalledPlugin, stagedDir: File, mode: MassImportMode): Boolean = synchronized(lock) {
        require(stagedDir.isDirectory) { "Plugin '${record.name}' files are missing from the backup." }
        require(PluginManifest.digest(stagedDir) == record.digest) {
            "Plugin '${record.name}' files do not match the backup record; not restored."
        }
        val records = read()
        val existing = records.filter { it.scope == record.scope && it.name == record.name }
        if (existing.isNotEmpty() && mode != MassImportMode.REPLACE) return@synchronized false
        val dirName = UUID.randomUUID().toString()
        val destination = packages.resolve(dirName)
        try {
            stagedDir.walkTopDown()
                .onEnter { dir -> dir == stagedDir || !Files.isSymbolicLink(dir.toPath()) }
                .forEach { file ->
                    if (!file.isFile || Files.isSymbolicLink(file.toPath())) return@forEach
                    val target = File(destination, file.relativeTo(stagedDir).invariantSeparatorsPath)
                    target.parentFile?.mkdirs()
                    file.copyTo(target, overwrite = false)
                }
            require(PluginManifest.digest(destination) == record.digest) {
                "Plugin '${record.name}' changed while restoring; not restored."
            }
            val restored = record.copy(
                id = UUID.randomUUID().toString(),
                directory = dirName,
                enabled = false,
                projectOverrides = emptyMap(),
                autoUpdate = false,
                // Restoring must not resurrect a confirmation.
                autoUpdateOptInAt = 0,
            )
            write(records.filterNot { it in existing } + restored)
            true
        } catch (e: Exception) {
            destination.deleteRecursively()
            throw e
        }
    }

    fun setEnabled(id: String, enabled: Boolean) = synchronized(lock) {
        val records = read(); require(records.any { it.id == id }) { "Plugin no longer exists." }
        write(records.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }
    fun uninstall(id: String) = synchronized(lock) {
        val records = read(); require(records.any { it.id == id }) { "Plugin no longer exists." }
        write(records.filterNot { it.id == id })
        // Do not delete files captured by an active run or its MCP process. Startup prunes unused revisions.
    }
    /** Turns a plugin on or off for one project only. A null [enabled] goes back to the plugin's own switch. */
    fun setEnabledFor(id: String, projectScope: String, enabled: Boolean?) = synchronized(lock) {
        val records = read(); require(records.any { it.id == id }) { "Plugin no longer exists." }
        write(records.map { record ->
            if (record.id != id) record
            else record.copy(projectOverrides = if (enabled == null) record.projectOverrides - projectScope else record.projectOverrides + (projectScope to enabled))
        })
    }
    fun configurationSources(scope: String): List<ConfigSource> = managed(scope).sources

    /**
     * The installed plugins that apply to [scope]. A plugin whose files are missing or were changed outside the
     * manager is left out and reported in [ManagedPlugins.problems]; the others still load.
     */
    fun managed(scope: String): ManagedPlugins = synchronized(lock) {
        val records = read().filter { it.scope in setOf("global", scope) && it.enabledIn(scope) }
        val winners = records.sortedBy { if (it.scope == "global") 0 else 1 }.associateBy { it.name }.values
        val problems = linkedMapOf<String, String>()
        val sources = winners.sortedWith(compareBy({ if (it.scope == "global") 0 else 1 }, { it.name })).mapNotNull { record ->
            val folder = runCatching { checkedDirectory(record) }.getOrElse { problems[record.name] = it.message ?: "The plugin could not be read."; return@mapNotNull null }
            val config = buildJsonObject { put("plugins", buildJsonObject { put("paths", buildJsonArray { add(".") }) }) }
            ConfigSource("Managed/${if (record.scope == "global") "Global" else "Project"}/${record.name}/${record.digest}", config.toString(), FileFs(folder),
                pluginOriginKind = record.origin.kind, pluginOriginTarget = record.origin.target)
        }
        ManagedPlugins(sources, problems)
    }
    /**
     * The single choke point for explicit auto-update choices (Plugins
     * switch, confirmation affordances, approved agent tool): turning it
     * on stamps the opt-in provenance that lifts the legacy quarantine.
     * Turning it off keeps the stamp as evidence the toggle was seen;
     * re-enabling re-stamps.
     */
    fun setAutoUpdate(id: String, enabled: Boolean, at: Long = System.currentTimeMillis()) = synchronized(lock) {
        val records = read(); require(records.any { it.id == id }) { "Plugin no longer exists." }
        write(records.map {
            if (it.id == id) it.copy(
                autoUpdate = enabled,
                autoUpdateOptInAt = if (enabled) at else it.autoUpdateOptInAt,
            ) else it
        })
    }
    /**
     * Bulk answer to the legacy quarantine ("Keep on for all" / "Turn off
     * for all"): touches only unconfirmed records, returns how many.
     */
    fun setAutoUpdateForUnconfirmed(enabled: Boolean, at: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val records = read()
        val quarantined = records.filter { it.autoUpdateUnconfirmed }
        if (quarantined.isEmpty()) return@synchronized 0
        write(records.map {
            if (it.autoUpdateUnconfirmed) it.copy(
                autoUpdate = enabled,
                autoUpdateOptInAt = if (enabled) at else it.autoUpdateOptInAt,
            ) else it
        })
        quarantined.size
    }
    /** Records the state of the plugin's tools. Returns the updated record, or null when the plugin is gone. */
    fun setTools(id: String, tools: List<PluginToolStatus>): InstalledPlugin? = synchronized(lock) {
        val records = read()
        val current = records.firstOrNull { it.id == id } ?: return@synchronized null
        val updated = current.copy(tools = tools)
        write(records.map { if (it.id == id) updated else it })
        updated
    }
    /** Marks a successful update check, so Discover only offers updates that are newer than this one. */
    fun touchChecked(id: String, at: Long = System.currentTimeMillis()) = synchronized(lock) {
        val records = read()
        if (records.none { it.id == id }) return@synchronized
        write(records.map { if (it.id == id) it.copy(checkedAt = at) else it })
    }

    fun recordUpdateCheck(
        id: String,
        remoteRevision: String,
        result: String,
        phase: String = "",
        at: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val records = read()
        if (records.none { it.id == id }) return@synchronized
        write(records.map {
            if (it.id == id) it.copy(
                checkedAt = at,
                remoteRevision = sanitizeUpdateText(remoteRevision).take(200),
                lastUpdateAttemptAt = at,
                lastUpdateResult = sanitizeUpdateText(result).take(80),
                lastUpdatePhase = sanitizeUpdateText(phase).take(120),
            ) else it
        })
    }

    /**
     * The source moved but the plugin files did not (a branch push outside
     * the plugin folder). Record the new revision and check time so the
     * update badge clears instead of offering the same update forever.
     */
    fun markCurrent(
        id: String,
        revision: String,
        at: Long = System.currentTimeMillis(),
        result: String = "up to date",
    ) = synchronized(lock) {
        val records = read()
        if (records.none { it.id == id }) return@synchronized
        write(records.map {
            if (it.id == id) it.copy(revision = revision, checkedAt = at,
                lastUpdateError = "", lastUpdateErrorAt = 0, lastUpdateDiagnostics = "",
                remoteRevision = revision, lastUpdateAttemptAt = at,
                lastUpdateResult = result, lastUpdatePhase = "checking remote revision") else it
        })
    }

    fun setUpdateFailure(
        id: String,
        message: String,
        at: Long = System.currentTimeMillis(),
        diagnostics: String = "",
        remoteRevision: String = "",
        phase: String = "",
    ) = synchronized(lock) {
        val records = read()
        if (records.none { it.id == id }) return@synchronized
        write(records.map {
            if (it.id == id) it.copy(
                checkedAt = at,
                lastUpdateError = sanitizeUpdateText(message).take(600),
                lastUpdateErrorAt = at,
                lastUpdateDiagnostics = diagnostics.take(8_000),
                remoteRevision = sanitizeUpdateText(remoteRevision).take(200)
                    .ifBlank { it.remoteRevision },
                lastUpdateAttemptAt = at,
                lastUpdateResult = "failed",
                lastUpdatePhase = sanitizeUpdateText(phase).take(120).ifBlank { it.lastUpdatePhase },
            ) else it
        })
    }

    fun clearUpdateFailure(id: String) = synchronized(lock) {
        val records = read()
        if (records.none { it.id == id && (it.lastUpdateError.isNotBlank() || it.lastUpdateDiagnostics.isNotBlank()) }) return@synchronized
        write(records.map {
            if (it.id == id) it.copy(lastUpdateError = "", lastUpdateErrorAt = 0, lastUpdateDiagnostics = "",
                lastUpdateResult = if (it.lastUpdateResult == "failed") "" else it.lastUpdateResult,
                lastUpdatePhase = "") else it
        })
    }
}
