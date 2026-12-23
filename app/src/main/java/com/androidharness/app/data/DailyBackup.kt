package com.androidharness.app.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.androidharness.app.HarnessApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Daily automatic everything backups (issue #154), reusing
 * [ChatBackupManager] so the archive format and restore path are exactly
 * the manual backup's, optionally wrapped in [EncryptedBackupStream] when
 * the user opts in. Every run carries chats, memories, snippets, images
 * and, when a container is available, the [FullBackup] payload: settings,
 * skills, worldbook, plugins, App-workspace files and app data. API keys
 * are included only when encryption is on, so keys never land in a
 * plaintext archive. Runs are fixed at about midnight local (WorkManager is inexact) and notify when the backup notification setting is on.
 */
data class DailyBackupSettings(
    val enabled: Boolean = false,
    val hour: Int = 0,
    val minute: Int = 0,
    val keep: Int = 7,
    /** SAF tree uri chosen by the user; null means Download/AndroidHarness2/backups. */
    val folderUri: String? = null,
    val includeMemories: Boolean = true,
    val includeSnippets: Boolean = true,
    val includeImages: Boolean = true,
    val notify: Boolean = true,
    /**
     * Encrypt each archive with the password stored in Keystore-backed prefs.
     * Default off: plaintext behavior is unchanged until the user opts in.
     * When on but no password is stored, the run fails loudly and writes
     * nothing, never a silent plaintext fallback.
     */
    val encrypt: Boolean = false,
    val lastSuccessAt: Long = 0,
    val lastFailureAt: Long = 0,
    val lastStatus: String? = null,
    val lastFileName: String? = null,
    val lastSizeBytes: Long = 0,
    val lastDestination: String? = null,
    val lastSha256: String? = null,
    /** True when the primary destination denied access and needs a one-time repair. */
    val repairNeeded: Boolean = false,
    /** App-private safety copy kept when the primary destination failed. */
    val safetyCopyName: String? = null,
)

object DailyBackupSchedule {
    const val HOUR = 0
    const val MINUTE = 0

    /** Next local midnight strictly after [now], in [now]'s zone. */
    fun nextMidnightMillis(now: ZonedDateTime = ZonedDateTime.now()): Long =
        nextRunMillis(HOUR, MINUTE, now)

    /** Next local occurrence of hour:minute strictly after [now]. */
    fun nextRunMillis(hour: Int, minute: Int, now: ZonedDateTime = ZonedDateTime.now()): Long {
        require(hour in 0..23 && minute in 0..59)
        var next = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return next.toInstant().toEpochMilli()
    }
}

object DailyBackupRetention {
    // androidharness2-auto-20261219-020000.harnessbackup, optional -2 collision suffix.
    val NAME_PATTERN = Regex("""androidharness2-auto-(\d{8})-(\d{6})(?:-\d+)?\.harnessbackup(?:\.enc)?""")

    fun fileName(atMillis: Long, zone: ZoneId = ZoneId.systemDefault(), encrypted: Boolean = false): String {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .format(Instant.ofEpochMilli(atMillis).atZone(zone))
        return "androidharness2-auto-$stamp.${ChatBackupArchive.EXTENSION}" + if (encrypted) ".enc" else ""
    }

    /** Names to delete so only the newest [keep] own-pattern backups remain. */
    fun selectPrune(names: Collection<String>, keep: Int): List<String> {
        val own = names.filter { NAME_PATTERN.matches(it) }.sortedDescending()
        return own.drop(keep.coerceAtLeast(1))
    }

    data class Entry(val name: String, val id: String, val modifiedAt: Long = 0)

    /** Duplicate display names prune individually; newest name, then newest row, wins. */
    fun selectPruneEntries(entries: Collection<Entry>, keep: Int): List<Entry> =
        entries.filter { NAME_PATTERN.matches(it.name) }
            .sortedWith(compareByDescending<Entry> { it.name }.thenByDescending { it.modifiedAt }.thenByDescending { it.id })
            .drop(keep.coerceAtLeast(1))

    /** First free name: base, then -2, -3, matching [NAME_PATTERN]. */
    fun uniqueName(base: String, existing: Collection<String>): String {
        if (base !in existing) return base
        val enc = if (base.endsWith(".enc")) ".enc" else ""
        val stem = base.removeSuffix(".enc").removeSuffix(".${ChatBackupArchive.EXTENSION}")
        var suffix = 2
        while (true) {
            val candidate = "$stem-${suffix++}.${ChatBackupArchive.EXTENSION}$enc"
            if (candidate !in existing) return candidate
        }
    }
}

enum class DailyBackupDestination { SAF_FOLDER, MEDIASTORE_DOWNLOADS, APP_SPECIFIC }

object DailyBackupDestinationPolicy {
    fun select(sdkInt: Int, folderUri: String?): DailyBackupDestination = when {
        !folderUri.isNullOrBlank() -> DailyBackupDestination.SAF_FOLDER
        sdkInt >= 29 -> DailyBackupDestination.MEDIASTORE_DOWNLOADS
        else -> DailyBackupDestination.APP_SPECIFIC
    }

    fun label(destination: DailyBackupDestination): String = when (destination) {
        DailyBackupDestination.SAF_FOLDER -> "Chosen backup folder"
        DailyBackupDestination.MEDIASTORE_DOWNLOADS -> "Download/AndroidHarness2/backups"
        DailyBackupDestination.APP_SPECIFIC -> "App-specific Downloads folder"
    }
}

enum class DailyBackupPhase { BUILD, STAGE, DESTINATION, VERIFY, PRUNE }

data class DailyBackupFailureInfo(
    val plainMessage: String,
    val repairNeeded: Boolean,
    val retryable: Boolean,
)

object DailyBackupFailure {
    fun classify(error: Throwable, phase: DailyBackupPhase): DailyBackupFailureInfo {
        val chain = generateSequence(error) { it.cause }.toList()
        val text = chain.joinToString(" ") { it.message.orEmpty() }
        val permission = chain.any { it is SecurityException } ||
            text.contains("EACCES", ignoreCase = true) ||
            text.contains("Permission denied", ignoreCase = true) ||
            text.contains("not writable", ignoreCase = true) ||
            text.contains("grant", ignoreCase = true)
        val noSpace = text.contains("ENOSPC", ignoreCase = true) ||
            text.contains("No space left", ignoreCase = true)
        val stale = chain.any { it is FileNotFoundException } ||
            text.contains("unavailable", ignoreCase = true) ||
            text.contains("does not exist", ignoreCase = true)
        return when {
            noSpace -> DailyBackupFailureInfo(
                "Not enough free storage space to write the backup. Free space, then retry.",
                repairNeeded = false, retryable = false,
            )
            permission && phase == DailyBackupPhase.DESTINATION -> DailyBackupFailureInfo(
                "Android denied access to the backup destination. The folder may belong to another app, or its access grant was revoked. Repair the destination once, then retry.",
                repairNeeded = true, retryable = false,
            )
            permission -> DailyBackupFailureInfo(
                "Android denied access while preparing the backup. Unreadable files are skipped, so retry once; if it repeats, copy diagnostics from Daily automatic backups.",
                repairNeeded = false, retryable = true,
            )
            stale && phase == DailyBackupPhase.DESTINATION -> DailyBackupFailureInfo(
                "The backup destination no longer exists or its access grant is stale. Choose the folder again, then retry.",
                repairNeeded = true, retryable = false,
            )
            chain.any { it is IOException } -> DailyBackupFailureInfo(
                "The backup could not be written (${phase.name.lowercase()} step). Retry; if it repeats, copy diagnostics from Daily automatic backups.",
                repairNeeded = phase == DailyBackupPhase.DESTINATION, retryable = true,
            )
            else -> DailyBackupFailureInfo(
                BackupNotificationContentBuilder.sanitizeError(error.message ?: error.javaClass.simpleName),
                repairNeeded = false, retryable = false,
            )
        }
    }
}

object DailyBackupDiagnostics {
    /** Redacted, copyable status. Never includes the folder URI or any password. */
    fun build(settings: DailyBackupSettings, sdkInt: Int, nextRunAt: Long): String {
        val destination = DailyBackupDestinationPolicy.select(sdkInt, settings.folderUri)
        return buildString {
            appendLine("Daily backup diagnostics")
            appendLine("Enabled: ${settings.enabled}")
            appendLine("Destination type: ${destination.name}")
            appendLine("Destination: ${settings.lastDestination ?: DailyBackupDestinationPolicy.label(destination)}")
            appendLine("Keep last: ${settings.keep}")
            appendLine("Encryption on: ${settings.encrypt}")
            appendLine("Repair needed: ${settings.repairNeeded}")
            appendLine("Safety copy: ${settings.safetyCopyName ?: "none"}")
            appendLine("Last success at: ${settings.lastSuccessAt}")
            appendLine("Last failure at: ${settings.lastFailureAt}")
            appendLine("Last file: ${settings.lastFileName ?: "none"}")
            appendLine("Last size bytes: ${settings.lastSizeBytes}")
            appendLine("Last sha256: ${settings.lastSha256 ?: "none"}")
            appendLine("Next run at: $nextRunAt")
            append("Status: ${BackupNotificationContentBuilder.sanitizeError(settings.lastStatus)}")
        }
    }
}

class DailyBackupStore(context: Context) {
    private val prefs = context.getSharedPreferences("daily-backup", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<DailyBackupSettings> = _settings

    private fun load() = DailyBackupSettings(
        enabled = prefs.getBoolean("enabled", false),
        hour = DailyBackupSchedule.HOUR,
        minute = DailyBackupSchedule.MINUTE,
        keep = prefs.getInt("keep", 7).coerceIn(1, 365),
        folderUri = prefs.getString("folderUri", null),
        includeMemories = prefs.getBoolean("includeMemories", true),
        includeSnippets = prefs.getBoolean("includeSnippets", true),
        includeImages = prefs.getBoolean("includeImages", true),
        notify = prefs.getBoolean("notify", true),
        encrypt = prefs.getBoolean("encrypt", false),
        lastSuccessAt = prefs.getLong("lastSuccessAt", 0),
        lastFailureAt = prefs.getLong("lastFailureAt", 0),
        lastStatus = prefs.getString("lastStatus", null),
        lastFileName = prefs.getString("lastFileName", null),
        lastSizeBytes = prefs.getLong("lastSizeBytes", 0),
        lastDestination = prefs.getString("lastDestination", null),
        lastSha256 = prefs.getString("lastSha256", null),
        repairNeeded = prefs.getBoolean("repairNeeded", false),
        safetyCopyName = prefs.getString("safetyCopyName", null),
    )

    @Synchronized
    fun update(transform: (DailyBackupSettings) -> DailyBackupSettings): DailyBackupSettings {
        val raw = transform(_settings.value)
        val next = raw.copy(
            // Fixed local midnight; migrate any stored 02:00 schedule.
            hour = DailyBackupSchedule.HOUR,
            minute = DailyBackupSchedule.MINUTE,
            keep = raw.keep.coerceIn(1, 365),
        )
        prefs.edit()
            .putBoolean("enabled", next.enabled).putInt("hour", next.hour).putInt("minute", next.minute)
            .putInt("keep", next.keep).putString("folderUri", next.folderUri)
            .putBoolean("includeMemories", next.includeMemories)
            .putBoolean("includeSnippets", next.includeSnippets)
            .putBoolean("includeImages", next.includeImages)
            .putBoolean("notify", next.notify)
            .putBoolean("encrypt", next.encrypt)
            .putLong("lastSuccessAt", next.lastSuccessAt)
            .putLong("lastFailureAt", next.lastFailureAt)
            .putString("lastStatus", next.lastStatus)
            .putString("lastFileName", next.lastFileName)
            .putLong("lastSizeBytes", next.lastSizeBytes)
            .putString("lastDestination", next.lastDestination)
            .putString("lastSha256", next.lastSha256)
            .putBoolean("repairNeeded", next.repairNeeded)
            .putString("safetyCopyName", next.safetyCopyName)
            .apply()
        _settings.value = next
        return next
    }
}

class DailyBackupManager(
    private val appContext: Context,
    private val chatBackup: ChatBackupManager,
    private val keys: KeyStoreManager = KeyStoreManager(appContext),
    /**
     * Supplies the app container for the everything payload. A provider
     * rather than the container itself because the container owns this
     * manager. Null (tests, early startup) backs up chats only.
     */
    private val containerProvider: () -> com.androidharness.app.AppContainer? = { null },
) {
    val store = DailyBackupStore(appContext)
    val settings: StateFlow<DailyBackupSettings> get() = store.settings
    private val work get() = WorkManager.getInstance(appContext)

    /** (Re)schedule from current settings; call on setting change and app start. */
    fun reschedule() {
        val s = settings.value
        if (!s.enabled) {
            work.cancelUniqueWork(WORK_NAME)
            return
        }
        // Fixed local midnight; WorkManager is inexact, so wording is
        // "about midnight". Re-anchored on app start, setting change, and
        // after every worker run, which keeps DST and timezone changes on
        // local midnight instead of drifting by a fixed 24 hours.
        val next = DailyBackupSchedule.nextMidnightMillis()
        work.enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<DailyBackupWorker>(24, TimeUnit.HOURS)
                .setNextScheduleTimeOverride(next)
                .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
                .setInputData(workDataOf(KEY_SCHEDULED to true))
                .build(),
        )
    }

    fun update(transform: (DailyBackupSettings) -> DailyBackupSettings) {
        store.update(transform)
        reschedule()
    }

    fun hasEncryptionPassword(): Boolean = !keys.localSecret(PASSWORD_SLOT).isNullOrEmpty()

    /** Stores (or clears, when null) the unattended-backup password in Keystore-backed prefs. */
    fun setEncryptionPassword(password: CharArray?) {
        if (password == null) {
            keys.removeLocalSecret(PASSWORD_SLOT)
        } else {
            EncryptedBackupStream.validatePassword(password)
            keys.putLocalSecret(PASSWORD_SLOT, String(password))
        }
    }

    fun backupNow() {
        work.enqueueUniqueWork(
            WORK_NOW_NAME, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DailyBackupWorker>()
                .setInputData(workDataOf(KEY_SCHEDULED to false))
                .build(),
        )
    }

    @Volatile var lastRunRetryable: Boolean = false
        private set

    /**
     * Runs one backup; returns true only when the verified archive reached
     * the primary destination. The archive is staged and verified in
     * app-private storage first, then published to Downloads through
     * MediaStore (pending until complete) or to the chosen SAF folder
     * through a temporary name plus rename. If the destination denies
     * access, the staged archive is kept as a clearly labeled app-private
     * safety copy and the destination is marked for one-time repair; that
     * is reported as failure, never as a successful daily backup.
     */
    suspend fun runBackup(scheduled: Boolean = false): Boolean {
        val s = settings.value
        var password: CharArray? = null
        var phase = DailyBackupPhase.BUILD
        var staged: File? = null
        var stagedName: String? = null
        return try {
            if (s.encrypt) {
                password = keys.localSecret(PASSWORD_SLOT)?.toCharArray()
                    ?: throw ChatBackupException(
                        "Daily backup encryption is on but no password is stored. " +
                            "Set one in Settings. Nothing was written unencrypted.",
                    )
                EncryptedBackupStream.validatePassword(password)
            }
            val name = DailyBackupRetention.fileName(System.currentTimeMillis(), encrypted = s.encrypt)
            stagedName = name
            phase = DailyBackupPhase.BUILD
            val payload = containerProvider()?.let { FullBackup(it).buildPayload(includeKeys = s.encrypt) }
            phase = DailyBackupPhase.STAGE
            val stagingDir = File(appContext.filesDir, "daily-backup-staging").apply { mkdirs() }
            if (stagingDir.usableSpace in 1 until MIN_FREE_BYTES) {
                throw IOException("ENOSPC: not enough free storage space to stage the backup")
            }
            // Clear stale staging from a killed run; safety copies live elsewhere.
            stagingDir.listFiles()?.forEach { it.delete() }
            val stageFile = File(stagingDir, "$name.part")
            staged = stageFile
            val result = chatBackup.exportToFile(
                stageFile,
                ChatBackupManager.ExportOptions(
                    memories = true,
                    snippets = true,
                    images = true,
                    password = password,
                    everything = payload,
                ),
            )
            phase = DailyBackupPhase.VERIFY
            val sha256 = verifyStaged(stageFile, encrypted = s.encrypt)
            val sizeBytes = stageFile.length()
            phase = DailyBackupPhase.DESTINATION
            val target = publishToDestination(s, name, stageFile, sha256)
            phase = DailyBackupPhase.PRUNE
            prune(s, keepName = target.displayName)
            clearSafetyCopies()
            val skippedNote = if (result.skippedFiles > 0) {
                " ${result.skippedFiles} unreadable file(s) were skipped and named in the backup manifest."
            } else ""
            val message = if (payload != null) {
                "Backed up ${result.sessions} chats, ${payload.skills} skills, " +
                    "${payload.plugins} plugins and ${payload.workspaceFiles.size} workspace files " +
                    "to ${target.destinationName}.$skippedNote"
            } else {
                "Backed up ${result.sessions} chats to ${target.destinationName}.$skippedNote"
            }
            val completedAt = System.currentTimeMillis()
            store.update {
                it.copy(
                    lastSuccessAt = completedAt, lastStatus = message,
                    lastFileName = target.displayName, lastSizeBytes = sizeBytes,
                    lastDestination = target.destinationName, lastSha256 = sha256,
                    repairNeeded = false, safetyCopyName = null,
                )
            }
            lastRunRetryable = false
            BackupNotifications.post(
                appContext,
                if (scheduled) BackupNotificationKind.DAILY else BackupNotificationKind.MANUAL,
                success = true,
                destinationName = target.destinationName,
                sizeBytes = sizeBytes,
                lastSuccessAt = completedAt,
                enabledSetting = s.notify,
                atMillis = completedAt,
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val info = DailyBackupFailure.classify(e, phase)
            lastRunRetryable = info.retryable
            // A verified staged archive survives a destination failure as a
            // labeled safety copy. It is not the daily backup destination.
            var safetyName: String? = null
            val stageFile = staged
            if (phase == DailyBackupPhase.DESTINATION && stageFile != null && stageFile.isFile && stagedName != null) {
                safetyName = runCatching {
                    val dir = File(appContext.filesDir, "daily-backup-safety").apply { mkdirs() }
                    val dest = File(dir, stagedName)
                    if (dest.exists()) dest.delete()
                    if (!stageFile.renameTo(dest)) {
                        stageFile.copyTo(dest, overwrite = true)
                        stageFile.delete()
                    }
                    dir.listFiles()?.filter { it.name != stagedName }?.forEach { it.delete() }
                    stagedName
                }.getOrNull()
            }
            val safetyNote = if (safetyName != null) {
                " A safety copy was kept inside the app ($safetyName); it is not in the backup destination yet."
            } else ""
            val message = "Backup failed: ${info.plainMessage}$safetyNote"
            val failedAt = System.currentTimeMillis()
            store.update {
                it.copy(
                    lastFailureAt = failedAt, lastStatus = message,
                    repairNeeded = info.repairNeeded || it.repairNeeded,
                    safetyCopyName = safetyName ?: it.safetyCopyName,
                )
            }
            BackupNotifications.post(
                appContext,
                if (scheduled) BackupNotificationKind.DAILY else BackupNotificationKind.MANUAL,
                success = false,
                destinationName = DailyBackupDestinationPolicy.label(
                    DailyBackupDestinationPolicy.select(Build.VERSION.SDK_INT, s.folderUri),
                ),
                sizeBytes = null,
                error = info.plainMessage + safetyNote,
                lastSuccessAt = s.lastSuccessAt,
                repairNeeded = info.repairNeeded,
                enabledSetting = s.notify,
                atMillis = failedAt,
            )
            false
        } finally {
            password?.fill('\u0000')
            staged?.let { runCatching { if (it.exists()) it.delete() } }
        }
    }

    private class Target(val displayName: String, val destinationName: String)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not read back the written backup")
        input.use {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Verifies size, hash, and (plaintext) the archive manifest before publishing. */
    private suspend fun verifyStaged(file: File, encrypted: Boolean): String {
        if (!file.isFile || file.length() <= 0) throw IOException("The staged backup is empty")
        val header = ByteArray(64)
        val read = file.inputStream().use { it.read(header) }
        if (encrypted) {
            if (!EncryptedBackupStream.isEncrypted(header.copyOf(read.coerceAtLeast(0)))) {
                throw IOException("The staged backup is not in encrypted form")
            }
        } else {
            if (!ChatBackupArchive.isArchive(header.copyOf(read.coerceAtLeast(0)))) {
                throw IOException("The staged backup is not a readable archive")
            }
            file.inputStream().use { ChatBackupArchive.readManifest(it) }
        }
        return sha256(file)
    }

    private fun publishToDestination(
        s: DailyBackupSettings,
        name: String,
        staged: File,
        expectedSha256: String,
    ): Target = when (DailyBackupDestinationPolicy.select(Build.VERSION.SDK_INT, s.folderUri)) {
        DailyBackupDestination.SAF_FOLDER -> publishToSaf(s, name, staged, expectedSha256)
        DailyBackupDestination.MEDIASTORE_DOWNLOADS -> publishToMediaStore(name, staged, expectedSha256)
        DailyBackupDestination.APP_SPECIFIC -> publishToAppSpecific(name, staged, expectedSha256)
    }

    private fun publishToMediaStore(name: String, staged: File, expectedSha256: String): Target {
        val resolver = appContext.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existing = mutableSetOf<String>()
        resolver.query(
            collection,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            "${MediaStore.Downloads.RELATIVE_PATH} IN (?, ?)",
            arrayOf(RELATIVE_PATH, "$RELATIVE_PATH/"),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) cursor.getString(0)?.let(existing::add)
        }
        val finalName = DailyBackupRetention.uniqueName(name, existing)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, finalName)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Could not create the backup file in Downloads")
        try {
            val out = resolver.openOutputStream(uri, "wt") ?: resolver.openOutputStream(uri)
                ?: throw IOException("Could not open the backup destination for writing")
            out.use { staged.inputStream().use { input -> input.copyTo(it, 64 * 1024) } }
            if (sha256(uri) != expectedSha256) {
                throw IOException("The written backup did not match the verified archive")
            }
            val actualName = BackupNotifications.destinationName(appContext, uri) ?: finalName
            val rows = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null, null,
            )
            if (rows != 1) throw IOException("Could not publish the backup in Downloads")
            return Target(actualName, "Download/AndroidHarness2/backups/$actualName")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun publishToSaf(
        s: DailyBackupSettings,
        name: String,
        staged: File,
        expectedSha256: String,
    ): Target {
        val treeUri = Uri.parse(s.folderUri)
        val granted = appContext.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission
        }
        if (!granted) {
            throw SecurityException("Backup folder access grant is missing or revoked")
        }
        val dir = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw FileNotFoundException("Backup folder is unavailable")
        if (!dir.exists() || !dir.isDirectory) throw FileNotFoundException("Backup folder does not exist")
        if (!dir.canWrite()) throw SecurityException("Backup folder is not writable")
        val children = dir.listFiles().filter { it.isFile }
        val finalName = DailyBackupRetention.uniqueName(name, children.mapNotNull { it.name }.toSet())
        val tempName = ".$finalName.part"
        children.firstOrNull { it.name == tempName }?.delete()
        val temp = dir.createFile("application/octet-stream", tempName)
            ?: throw IOException("Could not create the backup file in the chosen folder")
        try {
            val out = appContext.contentResolver.openOutputStream(temp.uri, "wt")
                ?: appContext.contentResolver.openOutputStream(temp.uri)
                ?: throw IOException("Could not open the backup destination for writing")
            out.use { staged.inputStream().use { input -> input.copyTo(it, 64 * 1024) } }
            if (sha256(temp.uri) != expectedSha256) {
                throw IOException("The written backup did not match the verified archive")
            }
            if (!temp.renameTo(finalName)) {
                throw IOException("Could not publish the backup in the chosen folder")
            }
            val actualName = temp.name ?: finalName
            return Target(actualName, "${dir.name ?: "Chosen backup folder"}/$actualName")
        } catch (e: Exception) {
            runCatching { temp.delete() }
            throw e
        }
    }

    private fun publishToAppSpecific(name: String, staged: File, expectedSha256: String): Target {
        // Android 9 and below only. Labeled honestly: this is the
        // app-specific folder, not shared Download/AndroidHarness2/backups.
        val dir = File(appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "AndroidHarness2/backups")
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Could not create the backup folder")
        val finalName = DailyBackupRetention.uniqueName(
            name,
            dir.listFiles()?.map { it.name }?.toSet().orEmpty(),
        )
        val temp = File(dir, ".$finalName.part")
        staged.copyTo(temp, overwrite = true)
        try {
            if (sha256(temp) != expectedSha256) {
                throw IOException("The written backup did not match the verified archive")
            }
            val dest = File(dir, finalName)
            if (!temp.renameTo(dest)) throw IOException("Could not publish the backup")
            return Target(finalName, "App-specific Downloads/AndroidHarness2/backups/$finalName")
        } catch (e: Exception) {
            runCatching { temp.delete() }
            throw e
        }
    }

    private fun clearSafetyCopies() {
        runCatching {
            File(appContext.filesDir, "daily-backup-safety").listFiles()?.forEach { it.delete() }
        }
    }

    private fun prune(s: DailyBackupSettings, keepName: String) {
        runCatching {
            when (DailyBackupDestinationPolicy.select(Build.VERSION.SDK_INT, s.folderUri)) {
                DailyBackupDestination.SAF_FOLDER -> {
                    val dir = DocumentFile.fromTreeUri(appContext, Uri.parse(s.folderUri)) ?: return
                    val files = dir.listFiles().filter { it.isFile }
                    val entries = files.map {
                        DailyBackupRetention.Entry(it.name.orEmpty(), it.uri.toString(), it.lastModified())
                    }
                    val byId = files.associateBy { it.uri.toString() }
                    DailyBackupRetention.selectPruneEntries(entries, s.keep)
                        .filter { it.name != keepName }
                        .forEach { byId[it.id]?.delete() }
                }
                DailyBackupDestination.MEDIASTORE_DOWNLOADS -> {
                    val resolver = appContext.contentResolver
                    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    val entries = mutableListOf<DailyBackupRetention.Entry>()
                    resolver.query(
                        collection,
                        arrayOf(
                            MediaStore.Downloads._ID,
                            MediaStore.Downloads.DISPLAY_NAME,
                            MediaStore.Downloads.DATE_MODIFIED,
                        ),
                        "${MediaStore.Downloads.RELATIVE_PATH} IN (?, ?)",
                        arrayOf(RELATIVE_PATH, "$RELATIVE_PATH/"),
                        null,
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            entries += DailyBackupRetention.Entry(
                                name = cursor.getString(1).orEmpty(),
                                id = cursor.getLong(0).toString(),
                                modifiedAt = cursor.getLong(2),
                            )
                        }
                    }
                    DailyBackupRetention.selectPruneEntries(entries, s.keep)
                        .filter { it.name != keepName }
                        .forEach {
                            resolver.delete(Uri.withAppendedPath(collection, it.id), null, null)
                        }
                }
                DailyBackupDestination.APP_SPECIFIC -> {
                    val dir = File(
                        appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                        "AndroidHarness2/backups",
                    )
                    val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
                    val entries = files.map {
                        DailyBackupRetention.Entry(it.name, it.absolutePath, it.lastModified())
                    }
                    val byId = files.associateBy { it.absolutePath }
                    DailyBackupRetention.selectPruneEntries(entries, s.keep)
                        .filter { it.name != keepName }
                        .forEach { byId[it.id]?.delete() }
                }
            }
        }
    }

    companion object {
        const val WORK_NAME = "daily-backup"
        const val WORK_NOW_NAME = "daily-backup-now"
        const val KEY_SCHEDULED = "scheduled"
        private const val PASSWORD_SLOT = "daily-backup-password"
        private const val RELATIVE_PATH = "Download/AndroidHarness2/backups"
        private const val MIN_FREE_BYTES = 100L * 1024 * 1024
    }
}

class DailyBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? HarnessApp ?: return Result.failure()
        val manager = app.container.dailyBackup
        val scheduled = inputData.getBoolean(DailyBackupManager.KEY_SCHEDULED, false)
        if (scheduled && !manager.settings.value.enabled) return Result.success()
        val ok = manager.runBackup(scheduled = scheduled)
        // Re-anchor the next run to the configured local time after each run.
        manager.reschedule()
        return when {
            ok -> Result.success()
            manager.lastRunRetryable && runAttemptCount < 2 -> Result.retry()
            else -> Result.failure()
        }
    }
}
