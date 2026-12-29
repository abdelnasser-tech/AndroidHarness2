package com.androidharness.app.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.withTransaction
import com.androidharness.app.data.db.AppDatabase
import com.androidharness.app.data.db.ChatAnswerVersionEntity
import com.androidharness.app.data.db.MessageEntity
import com.androidharness.app.data.db.SavedAnswerEntity
import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.UsageEventEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * Backup-everything payload gathered by the caller (settings, skills,
 * worldbook, plugins, workspace files) and written after the chats, memories,
 * snippets and images. The JSON blobs are opaque here; counts feed the
 * manifest. [pluginFiles] and [workspaceFiles] pair a relative path with the
 * file on disk, written under plugins-files/ and workspace/ respectively.
 */
data class EverythingPayload(
    val settingsJson: String? = null,
    val skillsJson: String? = null,
    val worldbookJson: String? = null,
    val pluginsJson: String? = null,
    val pluginFiles: List<Pair<String, File>> = emptyList(),
    val workspaceFiles: List<Pair<String, File>> = emptyList(),
    val skills: Int = 0,
    val worldbookEntries: Int = 0,
    val plugins: Int = 0,
    val includesKeys: Boolean = false,
    val skipped: List<String> = emptyList(),
    val appDataJson: String? = null,
    /** Workspace items left out by [FullBackupPolicy], for the result summary. */
    val skippedCount: Int = 0,
    val skippedBytes: Long = 0,
)

/**
 * What an everything-restore is handed after chats and memories are in. The
 * JSON blobs are null when the archive did not carry them. [stagingDir] holds
 * the extracted files at their archive paths, so plugin files are under
 * stagingDir/plugins-files/ and workspace files under stagingDir/workspace/;
 * it is deleted as soon as the restorer returns, so copy anything kept.
 */
data class EverythingRestore(
    val settingsJson: String?,
    val skillsJson: String?,
    val worldbookJson: String?,
    val pluginsJson: String?,
    val stagingDir: File,
    val mode: MassImportMode,
    val appDataJson: String? = null,
)

data class EverythingResult(
    val settings: Int = 0,
    val skills: Int = 0,
    val worldbook: Int = 0,
    val plugins: Int = 0,
    val workspaceFiles: Int = 0,
    val notes: List<String> = emptyList(),
)


/**
 * Hard cap on the final backup file, counted on the bytes actually
 * streamed to the destination, so zip overhead and encryption framing
 * (header, per-frame length and GCM tags, final frame) all count.
 * Pure JVM logic so the cap is unit-testable without Android.
 *
 * A write that would cross the cap is refused before any of that chunk
 * is written and throws [ExceededException]; the caller deletes the
 * partial file/document, so an oversized or truncated backup is never
 * left behind and nothing is silently truncated to fit.
 */
object BackupArchiveCap {
    const val MAX_BYTES = 100_000_000L

    /** [actualBytes] is the size reached when the cap stopped the write. */
    class ExceededException(
        val actualBytes: Long,
        val maxBytes: Long = MAX_BYTES,
    ) : ChatBackupException(
        "Backup too large: at least $actualBytes bytes when stopped, over the " +
            "${if (maxBytes == BackupArchiveCap.MAX_BYTES) "100 MB" else BackupArchiveCap.formatBytes(maxBytes)} " +
            "limit ($maxBytes bytes). Partial backup deleted.",
    )

    fun formatBytes(bytes: Long): String = when {
        bytes < 1000 -> "$bytes B"
        bytes < 1000L * 1000 -> "%.1f KB".format(java.util.Locale.US, bytes / 1000.0)
        bytes < 1000L * 1000 * 1000 -> "%.1f MB".format(java.util.Locale.US, bytes / 1_000_000.0)
        else -> "%.2f GB".format(java.util.Locale.US, bytes / 1_000_000_000.0)
    }

    /** Throws [ExceededException] naming the actual size when [actualBytes] is over [maxBytes]. */
    fun requireWithinCap(actualBytes: Long, maxBytes: Long = MAX_BYTES) {
        if (actualBytes > maxBytes) throw ExceededException(actualBytes, maxBytes)
    }

    /** Counts every byte handed to [out] and refuses the chunk that would cross [maxBytes]. */
    class CountingOutputStream(
        out: OutputStream,
        val maxBytes: Long = MAX_BYTES,
    ) : FilterOutputStream(out) {
        var bytesWritten: Long = 0
            private set

        private fun count(len: Int) {
            if (len <= 0) return
            val attempted = bytesWritten + len
            if (attempted > maxBytes) throw ExceededException(attempted, maxBytes)
            bytesWritten = attempted
        }

        override fun write(b: Int) {
            count(1)
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count(len)
            out.write(b, off, len)
        }
    }

    /**
     * Writes a backup to a plain [file] under the cap. On any failure,
     * including crossing the cap, the partial file is deleted before the
     * error propagates. A finished file is re-checked by length, so a
     * writer that bypassed the counting stream still cannot leave an
     * oversized file behind.
     */
    suspend fun <T> writeToFile(
        file: File,
        maxBytes: Long = MAX_BYTES,
        write: suspend (OutputStream) -> T,
    ): T {
        try {
            val result = file.outputStream().buffered(256 * 1024).use { raw ->
                write(CountingOutputStream(raw, maxBytes))
            }
            requireWithinCap(file.length(), maxBytes)
            return result
        } catch (e: Throwable) {
            runCatching { file.delete() }
            throw e
        }
    }
}

/**
 * Backs chats up to, and restores them from, SAF documents. Export streams one chat at a time
 * into a [ChatBackupArchive], so a phone with hundreds of long coding chats never holds more than
 * one of them in memory. Restore reads the same way and saves each chat in its own transaction.
 * Older single-file JSON backups still restore.
 */
class ChatBackupManager(
    private val db: AppDatabase,
    private val appContext: Context,
    private val workspace: com.androidharness.app.workspace.WorkspaceManager = com.androidharness.app.workspace.WorkspaceManager(appContext, db.dao()),
) {
    /** Same-device copy with identity workspace: clone prefix snapshots. */
    var onChatCopied: (suspend (String, String) -> Unit)? = null
    data class ExportOptions(
        val chatIds: Set<String>? = null,
        val memories: Boolean = true,
        val snippets: Boolean = true,
        val images: Boolean = false,
        val usage: Boolean = true,
        /** Non-null encrypts the archive with this password. Null keeps the plaintext default. */
        val password: CharArray? = null,
        /** Non-null adds the backup-everything extras after the images. */
        val everything: EverythingPayload? = null,
    )
    data class ExportResult(
        val sessions: Int,
        val messages: Int,
        val memories: Int = 0,
        val snippets: Int = 0,
        val images: Int = 0,
        /** Files promised by the payload that turned out unreadable. */
        val skippedFiles: Int = 0,
        /** Final archive size as streamed to the destination, encryption included. */
        val archiveBytes: Long = 0,
        /** All skipped items (workspace policy plus unreadable) and their total size. */
        val skippedCount: Int = 0,
        val skippedBytes: Long = 0,
        val skippedSummary: String? = null,
    )
    data class ImportResult(
        val sessions: Int,
        val messages: Int,
        val skipped: Int,
        val memories: Int = 0,
        val snippets: Int = 0,
        val images: Int = 0,
        val copies: Int = 0,
        val everything: EverythingResult = EverythingResult(),
    )

    private val dao get() = db.dao()
    private val imagesDir get() = File(appContext.filesDir, "images")

    /** Every chat, newest first, with message totals for the picker. */
    suspend fun chatsForExport(): List<BackupChatInfo> = withContext(Dispatchers.IO) {
        val counts = dao.messageCounts().associate { it.sessionId to it.count }
        dao.allSessions().map { it.info(counts[it.id] ?: 0) }.sortedByDescending { it.updatedAt }
    }

    suspend fun exportTo(
        uri: Uri,
        options: ExportOptions = ExportOptions(),
        onProgress: (BackupProgress) -> Unit = {},
    ): ExportResult = withContext(Dispatchers.IO) {
        try {
            write(uri, options, onProgress)
        } catch (e: Throwable) {
            // A half-written backup looks restorable but is not, so never leave one behind.
            withContext(NonCancellable) {
                // MediaStore rows are not documents; try both delete routes so
                // a pending partial never lingers in Downloads.
                runCatching { appContext.contentResolver.delete(uri, null, null) }
                runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, uri) }
            }
            if (e is OutOfMemoryError) {
                throw ChatBackupException("This phone ran out of memory. Try backing up fewer chats at a time.")
            }
            throw e
        }
    }

    /** Writes the archive to a plain file (daily-backup staging). Caller owns the file. */
    suspend fun exportToFile(
        file: File,
        options: ExportOptions = ExportOptions(),
        onProgress: (BackupProgress) -> Unit = {},
    ): ExportResult = withContext(Dispatchers.IO) {
        try {
            // write() counts the final bytes again under the cap; this
            // wrapper owns the plain file and deletes any partial.
            BackupArchiveCap.writeToFile(file) { out -> write(out, options, onProgress) }
        } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { file.delete() } }
            if (e is OutOfMemoryError) {
                throw ChatBackupException("This phone ran out of memory. Try backing up fewer chats at a time.")
            }
            throw e
        }
    }

    private suspend fun write(uri: Uri, options: ExportOptions, onProgress: (BackupProgress) -> Unit): ExportResult {
        val resolver = appContext.contentResolver
        val rawOut = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull() ?: resolver.openOutputStream(uri)
            ?: throw ChatBackupException("Could not open the backup destination for writing")
        return rawOut.use { write(it, options, onProgress) }
    }

    private suspend fun write(rawOut: OutputStream, options: ExportOptions, onProgress: (BackupProgress) -> Unit): ExportResult {
        val counts = dao.messageCounts().associate { it.sessionId to it.count }
        val sessions = dao.allSessions().filter { options.chatIds == null || it.id in options.chatIds }
        val memories = if (options.memories) dao.allMemories().toBackupMemories(dao.memoryFolders()) else emptyList()
        val snippets = if (options.snippets) dao.allSnippets().map { it.toBackupSnippet() } else emptyList()
        val everything = options.everything
        // Only files still on disk are promised in the manifest or written;
        // unsafe or duplicate relative paths fail before the file is opened.
        // A file the app process cannot read (for example one created by a
        // root shell inside the workspace) must not kill the whole backup.
        // It is skipped and named in the manifest instead.
        fun readable(file: File): Boolean =
            file.isFile && runCatching { file.inputStream().use { it.read() }; true }.getOrDefault(false)
        var mediaSkippedCount = 0
        var mediaSkippedBytes = 0L
        val skippedImages = BackupMediaPolicy.SkippedImageCounter()
        fun mediaExcluded(relative: String, file: File): Boolean =
            BackupMediaPolicy.isMediaFile(relative, file).also {
                if (it) { mediaSkippedCount++; mediaSkippedBytes += file.length() }
            }
        val unreadable = mutableListOf<String>()
        var unreadableBytes = 0L
        val pluginFiles = everything?.pluginFiles.orEmpty().filter { (relative, file) ->
            !mediaExcluded(relative, file) && readable(file).also { if (!it && file.isFile) { unreadable += "plugins-files/$relative (not readable by the app)"; unreadableBytes += file.length() } }
        }
        val workspaceFiles = everything?.workspaceFiles.orEmpty().filter { (relative, file) ->
            !mediaExcluded(relative, file) && readable(file).also { if (!it && file.isFile) { unreadable += "workspace/$relative (not readable by the app)"; unreadableBytes += file.length() } }
        }
        require(pluginFiles.all { ChatBackupArchive.safeEntryPath(ChatBackupArchive.PLUGIN_FILES_PREFIX + it.first) } &&
            pluginFiles.distinctBy { it.first }.size == pluginFiles.size) { "Unsafe plugin file path in backup" }
        require(workspaceFiles.all { ChatBackupArchive.safeEntryPath(ChatBackupArchive.WORKSPACE_PREFIX + it.first) } &&
            workspaceFiles.distinctBy { it.first }.size == workspaceFiles.size) { "Unsafe workspace file path in backup" }
        val manifest = BackupManifest(
            exportedAt = System.currentTimeMillis(),
            chats = sessions.map { it.info(counts[it.id] ?: 0) },
            workspaces = dao.projectsFlow().first().map { BackupWorkspace(it.id, it.name) },
            memories = memories.size,
            snippets = snippets.size,
            memoryProjects = memories.filter { it.scope == MemoryScope.PROJECT.name }
                .mapNotNull { it.projectId?.takeIf(String::isNotBlank) }.distinct(),
            workProjects = sessions.mapNotNull { it.workProjectId }.distinct().mapNotNull { dao.workProject(it) }
                .map { BackupWorkProject(it.id, it.name, it.selectionJson, it.createdAt, it.chatNamePattern) },
            settings = everything?.settingsJson != null,
            appData = everything?.appDataJson != null,
            skills = everything?.skills ?: 0,
            worldbookEntries = everything?.worldbookEntries ?: 0,
            plugins = everything?.plugins ?: 0,
            workspaceFiles = workspaceFiles.size,
            workspaceBytes = workspaceFiles.sumOf { it.second.length() },
            includesKeys = everything?.includesKeys ?: false,
            skipped = (everything?.skipped.orEmpty() + "Media files (images, videos, audio) are excluded from backups; chat image references are kept as placeholders." + unreadable.take(50)).distinct(),
        )
        // Count at the destination, under the encryption envelope, so
        // header/frame/tag overhead counts toward the 100 MB cap.
        val capped = BackupArchiveCap.CountingOutputStream(rawOut)
        val out = options.password?.let { EncryptedBackupStream.encrypting(capped, it) } ?: capped
        var messages = 0
        var images = 0
        val fitSkipped = mutableListOf<Pair<String, Long>>()
        fun fits(file: File, perFileCap: Long = 16_000_000L): Boolean =
            file.length() <= perFileCap &&
                capped.bytesWritten + file.length() + 8192 <= BackupArchiveCap.MAX_BYTES - 1_000_000L
        ChatBackupArchive.Writer(out).use { archive ->
            archive.manifest(manifest)
                        sessions.forEachIndexed { index, session ->
                coroutineContext.ensureActive()
                onProgress(BackupProgress(index, sessions.size, session.title))
                val rows = dao.messages(session.id)
                messages += rows.size
                // Media never travels, whatever the caller asked for. Image
                // references stay in imagesJson as placeholders.
                rows.forEach { row ->
                    ChatBackupArchive.imageNames(row.imagesJson).forEach { name ->
                        skippedImages.add(name, File(imagesDir, name).length() +
                            File(File(imagesDir, "originals"), name).length())
                    }
                }
                val backupSession = session.toBackup(
                    rows,
                    usage = if (options.usage) dao.usageEvents(session.id) else emptyList(),
                    versions = dao.answerVersionsFor(session.id),
                    saved = dao.savedAnswersFor(session.id),
                )
                archive.chat(backupSession.copy(
                    answerVersions = backupSession.answerVersions.map { version ->
                        val stripped = BackupMediaPolicy.stripEmbeddedMedia(version.messagesJson)
                        mediaSkippedCount += stripped.count; mediaSkippedBytes += stripped.bytes
                        version.copy(messagesJson = stripped.text)
                    },
                    savedAnswers = backupSession.savedAnswers.map { saved ->
                        val stripped = BackupMediaPolicy.stripEmbeddedMedia(saved.text)
                        mediaSkippedCount += stripped.count; mediaSkippedBytes += stripped.bytes
                        saved.copy(text = stripped.text)
                    },
                    messages = backupSession.messages.map { message ->
                    fun strip(value: String?): String? = value?.let {
                        val stripped = BackupMediaPolicy.stripEmbeddedMedia(it)
                        mediaSkippedCount += stripped.count; mediaSkippedBytes += stripped.bytes
                        stripped.text
                    }
                    message.copy(
                        text = strip(message.text) ?: message.text,
                        toolCallsJson = strip(message.toolCallsJson) ?: message.toolCallsJson,
                        thinking = strip(message.thinking) ?: message.thinking,
                        generationJson = strip(message.generationJson),
                        artifactJson = strip(message.artifactJson),
                    )
                }))
            }
            onProgress(BackupProgress(sessions.size, sessions.size))
            if (memories.isNotEmpty()) archive.memories(memories)
            if (snippets.isNotEmpty()) archive.snippets(snippets)
            if (everything != null) {
                fun extraText(name: String, text: String?) {
                    if (text == null) return
                    val stripped = BackupMediaPolicy.stripEmbeddedMedia(text)
                    mediaSkippedCount += stripped.count; mediaSkippedBytes += stripped.bytes
                    archive.text(name, stripped.text)
                }
                extraText(ChatBackupArchive.SETTINGS, everything.settingsJson)
                extraText(ChatBackupArchive.APPDATA, everything.appDataJson)
                extraText(ChatBackupArchive.SKILLS, everything.skillsJson)
                extraText(ChatBackupArchive.WORLDBOOK, everything.worldbookJson)
                extraText(ChatBackupArchive.PLUGINS, everything.pluginsJson)
                var pluginBytes = 0L
                pluginFiles.groupBy { it.first.substringBefore('/') }.values
                    .sortedBy { group -> group.sumOf { it.second.length() } }
                    .forEach { group ->
                        val groupBytes = group.sumOf { it.second.length() }
                        val projected = capped.bytesWritten + groupBytes + group.size * 8192L
                        if (groupBytes > 8_000_000L || pluginBytes + groupBytes > 12_000_000L ||
                            projected > BackupArchiveCap.MAX_BYTES - 1_000_000L) {
                            group.forEach { fitSkipped += "plugins-files/${it.first}" to it.second.length() }
                        } else {
                            group.forEach { (relative, file) ->
                                coroutineContext.ensureActive()
                                archive.file(ChatBackupArchive.PLUGIN_FILES_PREFIX + relative, file)
                            }
                            pluginBytes += groupBytes
                        }
                    }
                // Smallest first = drop largest first until actual streamed
                // bytes fit, so core size is measured, not guessed.
                for ((relative, file) in workspaceFiles.sortedWith(compareBy({ it.second.length() }, { it.first }))) {
                    coroutineContext.ensureActive()
                    if (fits(file)) archive.file(ChatBackupArchive.WORKSPACE_PREFIX + relative, file)
                    else fitSkipped += "workspace/$relative" to file.length()
                }
            }
        }
        val totalMediaSkippedCount = mediaSkippedCount + skippedImages.count
        val totalMediaSkippedBytes = mediaSkippedBytes + skippedImages.bytes
        val skippedCount = (everything?.skippedCount ?: 0) + unreadable.size + fitSkipped.size + totalMediaSkippedCount
        val skippedBytes = (everything?.skippedBytes ?: 0L) + unreadableBytes + fitSkipped.sumOf { it.second } + totalMediaSkippedBytes
        return ExportResult(
            sessions = sessions.size,
            messages = messages,
            memories = memories.size,
            snippets = snippets.size,
            images = images,
            skippedFiles = unreadable.size,
            archiveBytes = capped.bytesWritten,
            skippedCount = skippedCount,
            skippedBytes = skippedBytes,
            skippedSummary = if (skippedCount > 0) {
                "Skipped $skippedCount item(s) totaling " +
                    "${BackupArchiveCap.formatBytes(skippedBytes)} ($skippedBytes bytes). " +
                    (if (totalMediaSkippedCount > 0) "Media excluded: $totalMediaSkippedCount item(s), " +
                        "${BackupArchiveCap.formatBytes(totalMediaSkippedBytes)}. " else "") +
                    (fitSkipped.sortedByDescending { it.second }.take(5)
                        .joinToString(", ", prefix = "Largest skipped to fit: ") {
                            "${it.first} (${BackupArchiveCap.formatBytes(it.second)})"
                        }.takeIf { fitSkipped.isNotEmpty() } ?: "Details are named in the backup manifest.")
            } else null,
        )
    }

    suspend fun prepareImport(uri: Uri, password: CharArray? = null): ChatImportPreview = withContext(Dispatchers.IO) {
        val existing = dao.allSessionIds().toSet()
        val header = sniff(uri)
        val encrypted = EncryptedBackupStream.isEncrypted(header)
        if (encrypted || ChatBackupArchive.isArchive(header)) {
            val manifest = openArchive(uri, encrypted, password).use { ChatBackupArchive.readManifest(it) }
            ChatImportPreview(uri, manifest.chats.map { ImportChat(it, it.id in existing) }, manifest.workspaces,
                manifest.exportedAt, manifest.memories, manifest.snippets, manifest.memoryProjects,
                workProjects = manifest.workProjects, encrypted = encrypted,
                settings = manifest.settings, appData = manifest.appData, skills = manifest.skills,
                worldbookEntries = manifest.worldbookEntries, plugins = manifest.plugins,
                workspaceFiles = manifest.workspaceFiles, workspaceBytes = manifest.workspaceBytes,
                includesKeys = manifest.includesKeys, skipped = manifest.skipped)
        } else {
            val file = open(uri).use { ChatBackupCodec.decode(it) }
            ChatImportPreview(
                uri,
                file.sessions.map { ImportChat(it.info(), it.id in existing) },
                file.workspaces,
                file.exportedAt,
                file.memories.size,
                file.snippets.size,
                file.memories.filter { it.scope == MemoryScope.PROJECT.name }
                    .mapNotNull { it.projectId?.takeIf(String::isNotBlank) }.distinct(),
                legacy = true,
            )
        }
    }

    /** Workspaces the chosen chats (and their memories) point at that this phone does not have. */
    suspend fun missingWorkspaces(
        preview: ChatImportPreview,
        selected: Set<String>,
        policy: DuplicatePolicy,
        extras: Boolean,
    ): List<BackupWorkspace> = withContext(Dispatchers.IO) {
        val available = dao.projectsFlow().first().map { it.id }.toSet()
        val chats = preview.chats.filter { it.info.id in selected && (!it.exists || policy == DuplicatePolicy.KEEP_BOTH) }
        (chats.flatMap { ChatRestoreMapping.referenced(it.info.projectId, it.info.workspaceSelectionJson) } +
            if (extras) preview.memoryProjects else emptyList())
            .distinct().filterNot { it in available }
            .map { id ->
                BackupWorkspace(id, preview.workspaces.firstOrNull { it.id == id }?.name
                    ?: if (id == ChatRestoreMapping.UNASSIGNED) "Chats without a workspace" else
                        chats.firstOrNull { it.info.projectId == id }?.info?.title?.let { "Workspace for $it" } ?: "Restored workspace")
            }
    }

    suspend fun importPrepared(
        preview: ChatImportPreview,
        workspaceMapping: Map<String, String>,
        selected: Set<String> = preview.chats.map { it.info.id }.toSet(),
        policy: DuplicatePolicy = DuplicatePolicy.SKIP,
        extras: Boolean = true,
        onProgress: (BackupProgress) -> Unit = {},
        password: CharArray? = null,
        everythingMode: MassImportMode? = null,
        everythingRestorer: (suspend (EverythingRestore) -> EverythingResult)? = null,
    ): ImportResult = withContext(Dispatchers.IO) {
        require(missingWorkspaces(preview, selected, policy, extras).all { !workspaceMapping[it.id].isNullOrBlank() }) {
            "Choose a workspace for each restored project before importing."
        }
        val job = coroutineContext[Job]
        val total = preview.chats.count { it.info.id in selected }
        var done = 0
        var sessions = 0
        var messages = 0
        var skipped = 0
        var copies = 0
        var images = 0
        var memories = emptyList<BackupMemory>()
        var snippets = emptyList<BackupSnippet>()
        val wanted = HashSet<String>()
        // Backup-everything extras collected during the read; only gathered
        // when a restorer and mode were supplied, otherwise ignored as before.
        val stagingDir = File(appContext.cacheDir, "backup-everything-${UUID.randomUUID()}")
        var settingsJson: String? = null
        var appDataJson: String? = null
        var skillsJson: String? = null
        var worldbookJson: String? = null
        var pluginsJson: String? = null
        var sawExtras = false
        var stagedBytes = 0L
        val available = dao.projectsFlow().first().map { it.id }.toSet()
        val backupProjects = preview.workProjects.associateBy { it.id }

        /** The project a restored chat is filed under: the one already here, or rebuilt from the backup, or none. */
        suspend fun workProject(id: String): String? {
            if (dao.workProject(id) != null) return id
            val saved = backupProjects[id] ?: return null
            return runCatching {
                val selection = ChatRestoreMapping.remapSelection(saved.selectionJson, workspaceMapping)
                workspace.validateSelection(com.androidharness.app.workspace.ChatWorkspaceSelection.decode(selection))
                dao.insertWorkProject(com.androidharness.app.data.db.WorkProjectEntity(saved.id, saved.name.take(100), selection,
                    saved.createdAt, com.androidharness.app.core.ChatSeries.normalize(saved.chatNamePattern)))
                id
            }.getOrNull()
        }

        suspend fun restoreChat(incoming: BackupSession) {
            job?.ensureActive()
            if (incoming.id !in selected) return
            onProgress(BackupProgress(done, total, incoming.title))
            val exists = dao.session(incoming.id) != null
            if (exists && policy == DuplicatePolicy.SKIP) { skipped++; done++; return }
            val remapped = ChatRestoreMapping.remap(if (exists) incoming.asCopy() else incoming, workspaceMapping)
            val session = remapped.copy(workProjectId = remapped.workProjectId?.let { workProject(it) })
            require(ChatRestoreMapping.referenced(session).all { it in available }) {
                "A chosen workspace is no longer available. Review the restored projects again."
            }
            session.workspaceSelectionJson?.let {
                workspace.validateSelection(com.androidharness.app.workspace.ChatWorkspaceSelection.decode(it))
            }
            db.withTransaction {
                dao.insertSession(session.toEntity())
                session.messages.map { it.toEntity(session.id) }.takeIf { it.isNotEmpty() }
                    ?.chunked(500)?.forEach { dao.insertImportedMessages(it) }
                session.usage.map { it.toEntity(session.id) }.takeIf { it.isNotEmpty() }?.let { dao.insertUsageEvents(it) }
                session.answerVersions.map { ChatAnswerVersionEntity(it.id, session.id, it.groupKey, it.messagesJson, it.createdAt) }
                    .takeIf { it.isNotEmpty() }?.let { dao.insertImportedAnswerVersions(it) }
                session.savedAnswers.map { SavedAnswerEntity(it.messageId, session.id, it.text, it.answeredAt, it.savedAt) }
                    .takeIf { it.isNotEmpty() }?.let { dao.insertImportedSavedAnswers(it) }
            }
            if (exists && remapped.projectId == incoming.projectId &&
                remapped.workspaceSelectionJson == incoming.workspaceSelectionJson) {
                runCatching { onChatCopied?.invoke(incoming.id, session.id) }
            }
            session.messages.forEach { wanted += ChatBackupArchive.imageNames(it.imagesJson) }
            sessions++
            messages += session.messages.size
            if (exists) copies++
            done++
        }

        val uri = preview.uri
        try {
            if (preview.legacy) {
                val file = open(uri).use { ChatBackupCodec.decode(it) }
                file.sessions.forEach { restoreChat(it) }
                memories = file.memories
                snippets = file.snippets
            } else openArchive(uri, preview.encrypted, password).use { input ->
                ChatBackupArchive.read(input, object : ChatBackupArchive.Visitor {
                    override suspend fun chat(session: BackupSession) = restoreChat(session)
                    override suspend fun memories(found: List<BackupMemory>) { memories = found }
                    override suspend fun snippets(found: List<BackupSnippet>) { snippets = found }
                    override suspend fun image(name: String, original: Boolean, input: InputStream) {
                        job?.ensureActive()
                        if (name !in wanted) return
                        val target = if (original) File(File(imagesDir, "originals"), name) else File(imagesDir, name)
                        if (target.exists()) return
                        target.parentFile?.mkdirs()
                        val temp = File(target.parentFile, ".restore-${UUID.randomUUID()}")
                        try {
                            temp.outputStream().use { input.copyTo(it, 64 * 1024) }
                            if (!temp.renameTo(target)) error("Could not save a restored image")
                            if (!original) images++
                        } finally { temp.delete() }
                    }
                    override suspend fun extra(name: String, input: InputStream) {
                        job?.ensureActive()
                        if (everythingMode == null || everythingRestorer == null) return
                        sawExtras = true
                        when (name) {
                            ChatBackupArchive.SETTINGS -> settingsJson = input.readBytes().decodeToString()
                            ChatBackupArchive.APPDATA -> appDataJson = input.readBytes().decodeToString()
                            ChatBackupArchive.SKILLS -> skillsJson = input.readBytes().decodeToString()
                            ChatBackupArchive.WORLDBOOK -> worldbookJson = input.readBytes().decodeToString()
                            ChatBackupArchive.PLUGINS -> pluginsJson = input.readBytes().decodeToString()
                            else -> {
                                // plugins-files/... or workspace/...; the archive
                                // already rejected traversal, checked again here
                                // before anything touches the filesystem.
                                if (!ChatBackupArchive.safeEntryPath(name)) return
                                val target = File(stagingDir, name)
                                val stagingPath = stagingDir.canonicalFile.path
                                if (!target.canonicalFile.path.startsWith(stagingPath + File.separator)) return
                                target.parentFile?.mkdirs()
                                var fileBytes = 0L
                                target.outputStream().use { out ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        job?.ensureActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        fileBytes += read
                                        stagedBytes += read
                                        if (fileBytes > MAX_EXTRA_FILE_BYTES || stagedBytes > MAX_STAGED_BYTES) {
                                            throw ChatBackupException("The extra files in this backup are too large")
                                        }
                                        out.write(buffer, 0, read)
                                    }
                                }
                            }
                        }
                    }
                })
            }
            onProgress(BackupProgress(total, total))

            var restoredMemories = 0
            var restoredSnippets = 0
            if (extras && (memories.isNotEmpty() || snippets.isNotEmpty())) db.withTransaction {
                val memoryPlan = MemoryBackupMerge.plan(dao.allMemories(), memories) { id -> id?.let { workspaceMapping[it] ?: it } }
                val now = System.currentTimeMillis()
                val known = dao.memoryFolders().map { it.name } + dao.allMemories().mapNotNull { it.folder }
                MemoryBackupMerge.newFolders(memoryPlan, known, now).forEach { dao.insertMemoryFolder(it) }
                memoryPlan.forEach { dao.upsertMemory(MemoryBackupMerge.entity(it, now)) }
                restoredMemories = memoryPlan.size
                val snippetPlan = SnippetBackupMerge.plan(dao.allSnippets(), snippets)
                snippetPlan.forEach { dao.insertSnippet(SnippetBackupMerge.entity(it)) }
                restoredSnippets = snippetPlan.size
            }
            val everythingResult = if (sawExtras && everythingMode != null && everythingRestorer != null) {
                everythingRestorer(EverythingRestore(settingsJson, skillsJson, worldbookJson, pluginsJson, stagingDir, everythingMode, appDataJson))
            } else EverythingResult()
            ImportResult(sessions, messages, skipped, restoredMemories, restoredSnippets, images, copies, everythingResult)
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private companion object {
        const val MAX_EXTRA_FILE_BYTES = 100_000_000L
        const val MAX_STAGED_BYTES = 100_000_000L
    }

    private fun open(uri: Uri): InputStream =
        appContext.contentResolver.openInputStream(uri) ?: throw ChatBackupException("Could not open the file")

    private fun sniff(uri: Uri): ByteArray = open(uri).use { input ->
        val header = ByteArray(8)
        var read = 0
        while (read < header.size) { val n = input.read(header, read, header.size - read); if (n < 0) break; read += n }
        header.copyOf(read)
    }

    /**
     * Opens the zip archive inside [uri], decrypting first when [encrypted].
     * A missing or wrong password raises [BackupPasswordRequiredException] so
     * the UI can ask (again) instead of failing the restore outright.
     */
    private fun openArchive(uri: Uri, encrypted: Boolean, password: CharArray?): InputStream {
        if (!encrypted) return open(uri)
        if (password == null || password.isEmpty()) throw BackupPasswordRequiredException()
        return try {
            EncryptedBackupStream.decrypting(open(uri), password)
        } catch (e: IllegalArgumentException) {
            throw BackupPasswordRequiredException(e.message ?: "Incorrect backup password or damaged backup.")
        } catch (e: java.io.IOException) {
            throw BackupPasswordRequiredException(e.message ?: "Incorrect backup password or damaged backup.")
        }
    }
}

internal fun SessionEntity.info(messages: Int) = BackupChatInfo(id, title, createdAt, updatedAt, messages, projectId, workspaceSelectionJson)

internal fun BackupSession.info() = BackupChatInfo(id, title, createdAt, updatedAt, messages.size, projectId, workspaceSelectionJson)

/** A second copy beside a chat already on this phone: fresh ids, so nothing collides or overwrites. */
internal fun BackupSession.asCopy(): BackupSession {
    val ids = messages.associate { it.id to UUID.randomUUID().toString() }
    return copy(
        id = UUID.randomUUID().toString(),
        title = "$title (copy)",
        messages = messages.map { it.copy(id = ids.getValue(it.id)) },
        // Versions embed whole message rows with the original ids, so a copy starts without them.
        answerVersions = emptyList(),
        savedAnswers = savedAnswers.mapNotNull { saved -> ids[saved.messageId]?.let { saved.copy(messageId = it) } },
        compactionRetainedId = compactionRetainedId?.let { ids[it] },
    )
}

private fun SessionEntity.toBackup(
    rows: List<MessageEntity>,
    usage: List<UsageEventEntity>,
    versions: List<ChatAnswerVersionEntity>,
    saved: List<SavedAnswerEntity>,
) = BackupSession(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = updatedAt,
    totalInputTokens = totalInputTokens,
    totalOutputTokens = totalOutputTokens,
    totalCachedTokens = totalCachedTokens,
    totalCacheWriteTokens = totalCacheWriteTokens,
    requestCount = requestCount,
    lastInputTokens = lastInputTokens,
    projectId = projectId,
    compactionSummary = compactionSummary,
    compactionBefore = compactionBefore,
    compactionRetainedId = compactionRetainedId,
    modelSelectionJson = modelSelectionJson,
    workspaceSelectionJson = workspaceSelectionJson,
    conversationJson = conversationJson,
    workProjectId = workProjectId,
    messages = rows.map { m ->
        BackupMessage(
            id = m.id,
            role = m.role,
            text = m.text,
            toolCallsJson = m.toolCallsJson,
            toolCallId = m.toolCallId,
            toolName = m.toolName,
            isError = m.isError,
            thinking = m.thinking,
            thinkingMs = m.thinkingMs,
            outputTokens = m.outputTokens,
            generationMs = m.generationMs,
            firstTokenMs = m.firstTokenMs,
            streamMs = m.streamMs,
            generationJson = m.generationJson,
            imagesJson = m.imagesJson,
            artifactJson = m.artifactJson,
            turnId = m.turnId,
            createdAt = m.createdAt,
        )
    },
    usage = usage.map {
        BackupUsage(it.providerName, it.model, it.inputTokens, it.outputTokens, it.cachedTokens, it.cacheWriteTokens,
            it.createdAt, it.turnId, it.cacheReported, it.inputPrice, it.cacheReadPrice, it.cacheWritePrice,
            it.protocol, it.cacheClass, it.firstDiff, it.outputPrice, it.downgradeLevel, it.attemptKind, it.cacheIdentity,
            it.providerId, it.providerKey)
    },
    answerVersions = versions.map { BackupAnswerVersion(it.id, it.groupKey, it.messagesJson, it.createdAt) },
    savedAnswers = saved.map { BackupSavedAnswer(it.messageId, it.text, it.answeredAt, it.savedAt) },
)

private fun BackupSession.toEntity() = SessionEntity(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = updatedAt,
    totalInputTokens = totalInputTokens,
    totalOutputTokens = totalOutputTokens,
    totalCachedTokens = totalCachedTokens,
    totalCacheWriteTokens = totalCacheWriteTokens,
    requestCount = requestCount,
    lastInputTokens = lastInputTokens,
    projectId = projectId,
    compactionSummary = compactionSummary,
    compactionBefore = compactionBefore,
    compactionRetainedId = compactionRetainedId,
    modelSelectionJson = modelSelectionJson,
    workspaceSelectionJson = workspaceSelectionJson,
    conversationJson = conversationJson,
    workProjectId = workProjectId,
)

private fun BackupMessage.toEntity(sessionId: String) = MessageEntity(
    id = id,
    sessionId = sessionId,
    role = role,
    text = text,
    toolCallsJson = toolCallsJson,
    toolCallId = toolCallId,
    toolName = toolName,
    isError = isError,
    thinking = thinking,
    thinkingMs = thinkingMs,
    outputTokens = outputTokens,
    generationMs = generationMs,
    firstTokenMs = firstTokenMs,
    streamMs = streamMs,
    generationJson = generationJson,
    imagesJson = imagesJson,
    artifactJson = artifactJson,
    turnId = turnId,
    createdAt = createdAt,
)

private fun BackupUsage.toEntity(sessionId: String): UsageEventEntity {
    val diag = com.androidharness.app.llm.CacheDiagnostics(
        protocol, cacheClass, firstDiff, outputPrice, downgradeLevel, attemptKind, cacheIdentity,
    ).sanitized()
    return UsageEventEntity(
    sessionId = sessionId,
    providerName = providerName,
    model = model,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cachedTokens = cachedTokens,
    cacheWriteTokens = cacheWriteTokens,
    createdAt = createdAt,
    turnId = turnId,
    cacheReported = cacheReported,
    inputPrice = inputPrice,
    cacheReadPrice = cacheReadPrice,
    cacheWritePrice = cacheWritePrice,
    protocol = diag.protocol,
    cacheClass = diag.cacheClass,
    firstDiff = diag.firstDiff,
    outputPrice = diag.outputPrice,
    downgradeLevel = diag.downgradeLevel,
    attemptKind = diag.attemptKind,
    cacheIdentity = diag.identityDetail,
    // Sanitized like recordUsage: a hand-edited archive cannot smuggle
    // a display name or URL in as stable attribution.
    providerId = com.androidharness.app.llm.ModelsDev
        .attributionForWrite(providerId, providerKey).providerId,
    providerKey = com.androidharness.app.llm.ModelsDev
        .attributionForWrite(providerId, providerKey).providerKey,
)
}
