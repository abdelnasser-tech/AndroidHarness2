package com.androidharness.app.data

import com.androidharness.app.AppContainer
import com.androidharness.app.automation.AutomationStatus
import com.androidharness.app.automation.AutomationTask
import com.androidharness.app.data.audio.VoiceProviderConfig
import com.androidharness.app.plugins.InstalledPlugin
import com.androidharness.app.plugins.MarketplaceSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files

/**
 * Which App-workspace files a full backup carries. Pure file policy, kept
 * separate from [FullBackup] so it is unit-testable without Android.
 */
object FullBackupPolicy {
    /** Per-file workspace cap: repo blobs and other large binaries stay out. */
    const val MAX_FILE_BYTES = 16L * 1024 * 1024
    /** Raw workspace budget; the final archive is separately capped by [BackupArchiveCap]. */
    const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
    const val MAX_SKIPPED_NAMES = 50

    /** Directory names never carried, at any depth. */
    val SKIPPED_DIRS = setOf(
        ".git", "node_modules", ".gradle", "build", "caches", "__pycache__",
        // Nested repo clones (for example ~/workspace/ah2clone) are
        // re-cloneable and must never crowd chats out of the cap.
        "ah2clone", "morph-evidence", "yandex-kb", "samsung-kb", "ah2-decompile",
        "vector-logs", "screenshots", "gallery_frames", "operit-import", "attachments", "backups",
        // Credential stores; MassTransfer.isSecretPath does not know these.
        ".ssh", ".aws", ".gnupg",
    )

    data class Selection(
        /** Relative path (forward slashes) to file, sorted by path. */
        val files: List<Pair<String, File>>,
        /** Skipped relative paths, capped at [MAX_SKIPPED_NAMES]. */
        val skipped: List<String>,
        val totalSkipped: Int,
        /** Total size of everything skipped; skipped folders count their contents. */
        val skippedBytes: Long = 0,
        val skippedGroups: String? = null,
    ) {
        /** User-facing skip summary with count and total size, or null when nothing was skipped. */
        fun skippedSummary(): String? = if (totalSkipped <= 0) null else
            "Skipped $totalSkipped workspace item(s) totaling " +
                "${BackupArchiveCap.formatBytes(skippedBytes)} ($skippedBytes bytes)" +
                (skippedGroups?.let { ". By class: $it" } ?: "")
    }

    /** Secret-looking workspace path: [MassTransfer.isSecretPath] plus SSH private keys. */
    fun isSecretWorkspacePath(relative: String): Boolean {
        if (MassTransfer.isSecretPath(relative)) return true
        val name = relative.substringAfterLast('/')
        return name in setOf("id_ed25519", "id_ecdsa", "id_dsa", "id_ecdsa_sk", "id_ed25519_sk")
    }

    fun isSkippedDirName(name: String): Boolean = name in SKIPPED_DIRS

    /**
     * Selects the files under [root] a full backup carries: no symlinks, no
     * secret paths, no [SKIPPED_DIRS], nothing over [maxFileBytes], and a
     * deterministic sorted fill up to [maxTotalBytes] in total. Empty
     * folders are not represented; only files travel.
     */
    fun selectWorkspaceFiles(
        root: File,
        maxFileBytes: Long = MAX_FILE_BYTES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES,
    ): Selection {
        if (!root.isDirectory) return Selection(emptyList(), emptyList(), 0)
        // Name to skipped size, so the summary can total what was left out.
        val skipped = mutableListOf<Pair<String, Long>>()
        val candidates = mutableListOf<Pair<String, File>>()
        root.walkTopDown()
            .onEnter { dir ->
                when {
                    dir == root -> true
                    Files.isSymbolicLink(dir.toPath()) -> {
                        skipped += dir.relativeTo(root).invariantSeparatorsPath + "/ (symlink)" to 0L
                        false
                    }
                    !dir.canRead() -> {
                        skipped += dir.relativeTo(root).invariantSeparatorsPath +
                            "/ (not readable by the app)" to directoryBytes(dir)
                        false
                    }
                    isSkippedDirName(dir.name) -> {
                        // ah2clone and friends are skipped whole, at any
                        // depth, before any per-file or total budgeting.
                        skipped += dir.relativeTo(root).invariantSeparatorsPath + "/" to
                            directoryBytes(dir)
                        false
                    }
                    else -> true
                }
            }
            .forEach { file ->
                if (file == root || file.isDirectory) return@forEach
                val relative = file.relativeTo(root).invariantSeparatorsPath
                when {
                    Files.isSymbolicLink(file.toPath()) -> skipped += "$relative (symlink)" to 0L
                    !file.isFile -> skipped += relative to 0L
                    !file.canRead() -> skipped += "$relative (not readable by the app)" to file.length()
                    isSecretWorkspacePath(relative) -> skipped += relative to file.length()
                    BackupMediaPolicy.isMediaFile(relative, file) ->
                        skipped += "$relative (media excluded)" to file.length()
                    relative.substringAfterLast('.', "").lowercase() in setOf("apk", "aab", "bak", "perfetto-trace", "perfetto") ->
                        skipped += "$relative (excluded class)" to file.length()
                    file.length() > maxFileBytes -> skipped +=
                        "$relative (over ${maxFileBytes / (1024 * 1024)} MB)" to file.length()
                    else -> candidates += relative to file
                }
            }
        val files = mutableListOf<Pair<String, File>>()
        var total = 0L
        candidates.sortedWith(compareBy({it.second.length()},{it.first})).forEach { (relative, file) ->
            val size = file.length()
            if (total + size > maxTotalBytes) {
                skipped += "$relative (backup size limit)" to size
            } else {
                total += size
                files += relative to file
            }
        }
        files.sortBy { it.first }
        val sortedSkipped = skipped.sortedWith(compareByDescending<Pair<String,Long>>{it.second}.thenBy{it.first})
        return Selection(
            files = files,
            skipped = sortedSkipped.take(MAX_SKIPPED_NAMES).map { "${it.first} (${BackupArchiveCap.formatBytes(it.second)})" },
            totalSkipped = sortedSkipped.size,
            skippedBytes = sortedSkipped.sumOf { it.second },
            skippedGroups = sortedSkipped.groupBy { it.first.substringBefore('/').substringBefore(' ') }
                .entries.sortedByDescending { e -> e.value.sumOf { it.second } }.take(6)
                .joinToString(", ") { e -> "${e.key} ${e.value.size} item(s) ${BackupArchiveCap.formatBytes(e.value.sumOf { it.second })}" }
                .takeIf { it.isNotBlank() },
        )
    }

    /**
     * Total size of the regular files under a skipped folder, for the skip
     * summary. Symlinks are never followed, so a link out of the workspace
     * contributes nothing; unreadable folders contribute what can be seen.
     */
    private fun directoryBytes(dir: File): Long {
        var total = 0L
        dir.walkTopDown()
            .onEnter { !Files.isSymbolicLink(it.toPath()) }
            .forEach { file ->
                if (file.isFile && !Files.isSymbolicLink(file.toPath())) total += file.length()
            }
        return total
    }

    /** A restore path must be relative, forward-slashed and free of traversal segments. */
    fun isSafeRelativePath(relative: String): Boolean {
        if (relative.isBlank() || relative.startsWith("/") || '\\' in relative || '\u0000' in relative) return false
        return relative.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    /**
     * Resolves [relative] inside [root], or null when it escapes. Canonical
     * paths are compared, so a symlinked parent or an existing symlinked
     * target pointing outside [root] is rejected too.
     */
    fun resolveInside(root: File, relative: String): File? {
        if (!isSafeRelativePath(relative)) return null
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(canonicalRoot, relative).canonicalFile }.getOrNull() ?: return null
        return target.takeIf { it.path.startsWith(canonicalRoot.path + File.separator) }
    }
}

/**
 * The appdata.json section: small app-owned stores that are neither
 * settings nor chats. Never contains secrets: voice provider configs only
 * (their keys stay in KeyStore), daily-backup keep/enabled only (never the
 * folder or password), automation tasks, model shortcuts/visibility and
 * marketplace sources. Provider ids in shortcuts, visibility and
 * automations are restored as-is and may orphan when providers were
 * restored under new ids; there is no map available outside settings
 * restore, and an orphaned entry is inert.
 */
@Serializable
data class AppDataBackup(
    val format: String = "ah2-appdata",
    val version: Int = 1,
    val automations: List<AutomationTask> = emptyList(),
    val modelShortcuts: ModelShortcutState = ModelShortcutState(),
    val modelVisibility: ModelVisibilityState = ModelVisibilityState(),
    val dailyBackupKeep: Int? = null,
    val dailyBackupEnabled: Boolean? = null,
    val marketplaceSources: List<MarketplaceSource> = emptyList(),
    val voiceProviders: List<VoiceProviderConfig> = emptyList(),
)

/**
 * Builds and restores the "everything" payload that rides inside a chat
 * backup archive (see [EverythingPayload]): settings,
 * skills, worldbook, plugins, App-workspace files and app data.
 *
 * Keys: when [buildPayload] is called with `includeKeys = true` the
 * settings JSON contains live credentials, so the caller must only write
 * that payload into a password-encrypted archive. With `includeKeys =
 * false` no credential of any kind is included.
 *
 * Deliberate exclusions, also listed in the payload's skipped notes:
 * local models, the Linux environment, caches, the Android keystore and
 * any credential outside the settings section, the ChatGPT sign-in,
 * device-access state and grants (Shizuku, wireless ADB), and the
 * filesDir copies of skills/worldbook, which travel as bundles instead.
 * Memories appear twice by design, inside the settings file and in the
 * chat archive; both restores merge, so the duplication is harmless.
 */
class FullBackup(private val container: AppContainer) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun worldBookFallbacks() = WorldBook.fallbacks(
        container.workspace.appPrivateRoot,
        File(container.appContext.filesDir, "skills"),
        container.workspace.sharedFolder,
        File(container.workspace.sharedFolder.parentFile, "AndroidHarness"),
    )

    suspend fun buildPayload(includeKeys: Boolean): EverythingPayload =
        withContext(Dispatchers.IO) {
            val notes = mutableListOf<String>()
            // Settings is the core section: a failure here fails the backup
            // rather than silently producing an incomplete one.
            val settings = SettingsBackup(container)
            val settingsJson = settings.encodeFile(settings.buildFile(includeKeys))

            val skillEntries = runCatching { container.skills.exportEntries() }
                .onFailure { if (it is CancellationException) throw it; notes += "Skills could not be read and were not included." }
                .getOrDefault(emptyList())
            val skillsJson = MassTransfer.exportSkills(skillEntries)

            var worldbookJson: String? = null
            var worldbookEntries = 0
            runCatching {
                val current = container.workspace.current.first()
                when (val loaded = WorldBook.load(current, worldBookFallbacks())) {
                    is WorldBook.LoadResult.Loaded -> {
                        worldbookJson = MassTransfer.exportWorldBook(loaded.book)
                        worldbookEntries = loaded.book.entries.size
                    }
                    is WorldBook.LoadResult.Missing -> notes += "No worldbook found; none included."
                    is WorldBook.LoadResult.Failed -> notes += "Worldbook could not be read (${loaded.message}); not included."
                }
            }.onFailure {
                if (it is CancellationException) throw it
                notes += "Worldbook could not be read and was not included."
            }

            var pluginRecords = emptyList<InstalledPlugin>()
            var pluginFiles = emptyList<Pair<String, File>>()
            runCatching {
                val allRecords = container.pluginManager.store.list()
                val kept = mutableListOf<InstalledPlugin>()
                val keptFiles = mutableListOf<Pair<String, File>>()
                allRecords.forEach { record ->
                    val files = container.pluginManager.store.exportPackageFiles(record)
                    val media = files.filter { (relative, file) -> BackupMediaPolicy.isMediaFile(relative, file) }
                    if (media.isNotEmpty()) {
                        // Excluding only the media would break the package
                        // digest check on restore, so the plugin stays out.
                        notes += "Plugin '${record.name}' not included: it contains " +
                            "${media.size} media file(s), and media is excluded from backups."
                    } else {
                        kept += record
                        keptFiles += files.map { (relative, file) -> "${record.directory}/$relative" to file }
                    }
                }
                pluginRecords = kept
                pluginFiles = keptFiles
            }.onFailure {
                if (it is CancellationException) throw it
                pluginRecords = emptyList()
                pluginFiles = emptyList()
                notes += "Plugins could not be read and were not included."
            }
            val pluginsJson = json.encodeToString(ListSerializer(InstalledPlugin.serializer()), pluginRecords)

            val selection = FullBackupPolicy.selectWorkspaceFiles(container.workspace.appPrivateRoot)
            selection.skippedSummary()?.let { summary ->
                notes += "$summary: " + selection.skipped.joinToString(", ") +
                    (if (selection.totalSkipped > selection.skipped.size) ", and more" else "")
            }

            val appDataJson = runCatching { json.encodeToString(AppDataBackup.serializer(), buildAppData()) }
                .onFailure {
                    if (it is CancellationException) throw it
                    notes += "App data (automations, shortcuts, voice providers) could not be read and was not included."
                }
                .getOrDefault(null)

            notes += if (includeKeys) {
                "API keys are included in the settings section; this backup must stay password-encrypted."
            } else {
                "API keys are not included; re-enter them after restoring."
            }
            notes += "Not included: local models, Linux environment, caches, Android keystore, " +
                "ChatGPT sign-in, device-access grants (Shizuku, wireless ADB), " +
                "empty folders, secret-looking files, workspace files over 16 MB, build/VCS/clone folders (.git, node_modules, .gradle, build, caches, __pycache__, ah2clone), and all media files (images, videos, audio). Backup file is at most 100 MB (100,000,000 bytes)."

            EverythingPayload(
                settingsJson = settingsJson,
                skillsJson = skillsJson,
                worldbookJson = worldbookJson,
                pluginsJson = pluginsJson,
                appDataJson = appDataJson,
                pluginFiles = pluginFiles,
                workspaceFiles = selection.files,
                skills = skillEntries.size,
                worldbookEntries = worldbookEntries,
                plugins = pluginRecords.size,
                includesKeys = includeKeys,
                skipped = notes,
                skippedCount = selection.totalSkipped,
                skippedBytes = selection.skippedBytes,
            )
        }

    private suspend fun buildAppData(): AppDataBackup {
        val daily = container.dailyBackup.settings.value
        return AppDataBackup(
            automations = container.automation.repository.tasks.value.map { task ->
                // A remote URL with embedded credentials never travels.
                val push = task.githubPush?.takeUnless { Regex("://[^/]*@").containsMatchIn(it.remoteUrl) }
                task.copy(githubPush = push, activeRun = null)
            },
            modelShortcuts = ModelShortcuts.get(container.appContext).state.value,
            modelVisibility = ModelVisibility.get(container.appContext).state.value,
            dailyBackupKeep = daily.keep,
            dailyBackupEnabled = daily.enabled,
            marketplaceSources = container.pluginManager.marketplaces.list()
                .filter { isSafeMarketplaceRepo(it.repo) },
            voiceProviders = container.voiceProviders.current().map { provider ->
                // Config only; keys stay in KeyStore. Strip any userinfo a
                // pasted base URL may carry.
                provider.copy(baseUrl = provider.baseUrl.replace(Regex("^(https?://)[^/@]+@"), "$1"))
            },
        )
    }

    /**
     * Restores every section present in [restore], collecting per-section
     * failures as notes instead of aborting the whole restore. Workspace
     * files restore before the worldbook so a REPLACE workspace delete
     * cannot remove the just-restored worldbook store. Settings REPLACE
     * still requires no running tasks (enforced by [SettingsBackup]).
     */
    suspend fun restore(restore: EverythingRestore): EverythingResult =
        withContext(Dispatchers.IO) {
            val notes = mutableListOf<String>()
            var settingsCount = 0
            var skillsCount = 0
            var worldbookCount = 0
            var pluginsCount = 0
            var workspaceCount = 0

            val settingsJson = restore.settingsJson
            if (!settingsJson.isNullOrBlank()) {
                runCatching {
                    val backup = SettingsBackup(container)
                    backup.restore(backup.decodeText(settingsJson), restore.mode)
                    settingsCount = 1
                }.onFailure {
                    if (it is CancellationException) throw it
                    notes += when (it) {
                        is SettingsBackupValidationException -> "Settings not restored. ${it.problem.hint}"
                        else -> "Settings not restored (${it.javaClass.simpleName}). Stop running tasks and retry."
                    }
                }
            }

            val skillsJson = restore.skillsJson
            if (!skillsJson.isNullOrBlank()) {
                runCatching {
                    val (entries, invalid) = MassTransfer.parseSkills(skillsJson)
                    val result = container.skills.importEntries(entries, restore.mode)
                    skillsCount = result.imported
                    if (result.skipped > 0) notes += "${result.skipped} skills skipped (already present)."
                    if (invalid > 0) notes += "$invalid invalid skills in the backup were ignored."
                    if (result.backup.isNotEmpty()) notes += "Previous user skills backed up to ${result.backup}."
                }.onFailure {
                    if (it is CancellationException) throw it
                    notes += "Skills not restored (${it.message?.take(160) ?: it.javaClass.simpleName})."
                }
            }

            runCatching {
                workspaceCount = restoreWorkspace(restore, notes)
            }.onFailure {
                if (it is CancellationException) throw it
                notes += "Workspace files not fully restored (${it.message?.take(160) ?: it.javaClass.simpleName})."
            }

            val worldbookJson = restore.worldbookJson
            if (!worldbookJson.isNullOrBlank()) {
                runCatching {
                    val current = container.workspace.current.first()
                    val loaded = WorldBook.load(current, worldBookFallbacks()) as? WorldBook.LoadResult.Loaded
                    val (book, result) = MassTransfer.applyWorldBook(
                        loaded?.book ?: WorldBook.Book(), worldbookJson, restore.mode,
                    )
                    val target = loaded?.file
                        ?: File(container.workspace.appPrivateRoot, WorldBook.ENTRIES_PATH)
                    WorldBook.saveAtomic(target, book)
                    worldbookCount = result.imported
                    if (result.skipped > 0) notes += "${result.skipped} worldbook entries skipped (already present)."
                }.onFailure {
                    if (it is CancellationException) throw it
                    notes += "Worldbook not restored (${it.message?.take(160) ?: it.javaClass.simpleName})."
                }
            }

            val pluginsJson = restore.pluginsJson
            if (!pluginsJson.isNullOrBlank()) {
                runCatching {
                    val records = json.decodeFromString(
                        ListSerializer(InstalledPlugin.serializer()), pluginsJson,
                    )
                    records.forEach { record ->
                        val staged = File(File(restore.stagingDir, "plugins-files"), record.directory)
                        runCatching {
                            if (container.pluginManager.store.restorePackage(record, staged, restore.mode)) {
                                pluginsCount++
                            } else {
                                notes += "Plugin '${record.name}' already installed in this scope; kept the existing one."
                            }
                        }.onFailure {
                            if (it is CancellationException) throw it
                            notes += "Plugin '${record.name}' not restored (${it.message?.take(160) ?: it.javaClass.simpleName})."
                        }
                    }
                    if (pluginsCount > 0) {
                        notes += "Restored plugins are disabled; re-enable them in Plugins after reviewing."
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    notes += "Plugins not restored (${it.message?.take(160) ?: it.javaClass.simpleName})."
                }
            }

            val appDataJson = restore.appDataJson
            if (!appDataJson.isNullOrBlank()) {
                runCatching {
                    restoreAppData(appDataJson, restore.mode, notes)
                }.onFailure {
                    if (it is CancellationException) throw it
                    notes += "App data not restored (${it.message?.take(160) ?: it.javaClass.simpleName})."
                }
            }

            EverythingResult(
                settings = settingsCount,
                skills = skillsCount,
                worldbook = worldbookCount,
                plugins = pluginsCount,
                workspaceFiles = workspaceCount,
                notes = notes,
            )
        }

    /**
     * Copies stagingDir/workspace into the App workspace. MERGE overwrites
     * same-path files, SKIP_DUPLICATES only adds new ones, REPLACE also
     * deletes App-workspace files absent from the backup (never secret
     * paths, skipped folders or symlinks, and only when the backup carries
     * at least one workspace file). Secret-looking staged files are not
     * restored either; a full backup never contains them.
     */
    private fun restoreWorkspace(restore: EverythingRestore, notes: MutableList<String>): Int {
        val stagedRoot = File(restore.stagingDir, "workspace")
        if (!stagedRoot.isDirectory) return 0
        val root = container.workspace.appPrivateRoot.apply { mkdirs() }
        val staged = mutableListOf<Pair<String, File>>()
        stagedRoot.walkTopDown()
            .onEnter { dir -> dir == stagedRoot || !Files.isSymbolicLink(dir.toPath()) }
            .forEach { file ->
                if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                    staged += file.relativeTo(stagedRoot).invariantSeparatorsPath to file
                }
            }
        staged.sortBy { it.first }
        var copied = 0
        var skipped = 0
        val restoredPaths = mutableSetOf<String>()
        staged.forEach { (relative, file) ->
            val target = FullBackupPolicy.resolveInside(root, relative)
            when {
                target == null || FullBackupPolicy.isSecretWorkspacePath(relative) -> skipped++
                restore.mode == MassImportMode.SKIP_DUPLICATES && target.exists() -> skipped++
                else -> {
                    target.parentFile?.mkdirs()
                    val temp = File(target.parentFile, ".fullbackup-${System.nanoTime()}.tmp")
                    try {
                        file.copyTo(temp, overwrite = false)
                        if (!temp.renameTo(target)) {
                            temp.copyTo(target, overwrite = true)
                            temp.delete()
                        }
                        copied++
                        restoredPaths += relative
                    } finally {
                        temp.delete()
                    }
                }
            }
        }
        if (skipped > 0) notes += "$skipped workspace files skipped (already present, secret-looking or unsafe path)."
        if (restore.mode == MassImportMode.REPLACE && staged.isNotEmpty()) {
            var deleted = 0
            root.walkTopDown()
                .onEnter { dir ->
                    dir == root || (!Files.isSymbolicLink(dir.toPath()) &&
                        !FullBackupPolicy.isSkippedDirName(dir.name))
                }
                .forEach { file ->
                    if (!file.isFile || Files.isSymbolicLink(file.toPath())) return@forEach
                    val relative = file.relativeTo(root).invariantSeparatorsPath
                    if (relative in restoredPaths || FullBackupPolicy.isSecretWorkspacePath(relative)) return@forEach
                    if (file.delete()) deleted++
                }
            if (deleted > 0) notes += "$deleted App-workspace files not in the backup were deleted (replace)."
        }
        return copied
    }

    private fun isSafeMarketplaceRepo(repo: String): Boolean =
        repo.length in 3..200 && repo.none { it.isWhitespace() || it.isISOControl() } &&
            '@' !in repo && "://" !in repo

    private suspend fun restoreAppData(text: String, mode: MassImportMode, notes: MutableList<String>) {
        val data = json.decodeFromString(AppDataBackup.serializer(), text)
        require(data.format == "ah2-appdata") { "Not an AH2 app-data section" }

        // Automations restore disabled and paused: a backup must never
        // start scheduled agent runs by itself.
        val repository = container.automation.repository
        val existingTasks = repository.tasks.value
        val backupTaskIds = data.automations.map { it.id }.toSet()
        if (mode == MassImportMode.REPLACE) {
            existingTasks.filter { it.id !in backupTaskIds }.forEach { repository.delete(it.id) }
        }
        var tasksRestored = 0
        data.automations.take(500).forEach { task ->
            if (mode != MassImportMode.REPLACE && existingTasks.any { it.id == task.id }) return@forEach
            if (task.title.isBlank() || task.prompt.isBlank()) return@forEach
            repository.save(
                task.copy(
                    enabled = false,
                    lastStatus = AutomationStatus.PAUSED,
                    activeRun = null,
                    nextRunAt = null,
                    lastSessionId = null,
                    targetSessionId = null,
                ),
            )
            tasksRestored++
        }
        if (tasksRestored > 0) notes += "$tasksRestored automation tasks restored disabled; review and re-enable them."

        // Shortcuts and visibility provider ids restore as-is and may
        // orphan if providers came back under new ids; orphans are inert.
        val shortcuts = ModelShortcuts.get(container.appContext)
        val currentShortcuts = shortcuts.state.value
        if (mode == MassImportMode.REPLACE) {
            currentShortcuts.favourites.filter { it !in data.modelShortcuts.favourites }
                .forEach { shortcuts.toggle(it) }
            currentShortcuts.recent.map { it.providerId }.distinct()
                .forEach { shortcuts.clearRecent(it) }
        }
        data.modelShortcuts.favourites
            .filter { it !in shortcuts.state.value.favourites }
            .forEach { shortcuts.toggle(it) }
        data.modelShortcuts.recent.asReversed().forEach { shortcuts.selected(it) }

        val visibility = ModelVisibility.get(container.appContext)
        if (mode == MassImportMode.REPLACE) {
            visibility.state.value.selected.keys
                .filter { it !in data.modelVisibility.selected }
                .forEach { visibility.remove(it) }
        }
        data.modelVisibility.selected.forEach { (providerId, models) ->
            visibility.save(providerId, models)
        }

        val marketplaces = container.pluginManager.marketplaces
        val backupRepos = data.marketplaceSources.map { it.repo.lowercase() }.toSet()
        if (mode == MassImportMode.REPLACE) {
            marketplaces.list().filter { it.repo.lowercase() !in backupRepos }
                .forEach { runCatching { marketplaces.remove(it.repo) } }
        }
        data.marketplaceSources.filter { isSafeMarketplaceRepo(it.repo) }.forEach { source ->
            runCatching { marketplaces.add(source) }
        }

        // Voice provider configs only; keys are not in the backup. Existing
        // providers are never deleted here, so their saved keys survive.
        val existingVoiceIds = container.voiceProviders.current().map { it.id }.toSet()
        var voiceRestored = 0
        data.voiceProviders.forEach { provider ->
            if (mode == MassImportMode.SKIP_DUPLICATES && provider.id in existingVoiceIds) return@forEach
            container.voiceProviders.save(provider)
            voiceRestored++
        }
        if (voiceRestored > 0) notes += "$voiceRestored voice provider configs restored; their API keys are not in the backup."

        if (data.dailyBackupKeep != null || data.dailyBackupEnabled != null) {
            container.dailyBackup.update { current ->
                current.copy(
                    keep = data.dailyBackupKeep?.coerceIn(1, 365) ?: current.keep,
                    enabled = data.dailyBackupEnabled ?: current.enabled,
                )
            }
            if (data.dailyBackupEnabled == true) {
                notes += "Daily backup re-enabled from the backup; check its folder and encryption in Settings."
            }
        }
    }
}
