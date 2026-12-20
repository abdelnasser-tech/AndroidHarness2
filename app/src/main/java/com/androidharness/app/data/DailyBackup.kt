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

    /** Runs one backup; returns true on success. Records status either way. */
    suspend fun runBackup(scheduled: Boolean = false): Boolean {
        val s = settings.value
        var password: CharArray? = null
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
            val target = createTarget(s, name)
            // Everything, every run. Keys ride along only inside the
            // encrypted form; a plaintext daily archive never carries them.
            val payload = containerProvider()?.let { FullBackup(it).buildPayload(includeKeys = s.encrypt) }
            val result = chatBackup.exportTo(
                target.uri,
                ChatBackupManager.ExportOptions(
                    memories = true,
                    snippets = true,
                    images = true,
                    password = password,
                    everything = payload,
                ),
            )
            target.publish()
            val sizeBytes = BackupNotifications.sizeBytes(appContext, target.uri)
            prune(s)
            val message = if (payload != null) {
                "Backed up ${result.sessions} chats, ${payload.skills} skills, " +
                    "${payload.plugins} plugins and ${payload.workspaceFiles.size} workspace files " +
                    "to ${target.displayName}"
            } else {
                "Backed up ${result.sessions} chats to ${target.displayName}"
            }
            val completedAt = System.currentTimeMillis()
            store.update { it.copy(lastSuccessAt = completedAt, lastStatus = message) }
            BackupNotifications.post(
                appContext,
                if (scheduled) BackupNotificationKind.DAILY else BackupNotificationKind.MANUAL,
                success = true,
                destinationName = target.destinationName,
                sizeBytes = sizeBytes,
                enabledSetting = s.notify,
                atMillis = completedAt,
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val safeError = BackupNotificationContentBuilder.sanitizeError(e.message ?: e.javaClass.simpleName)
            val message = "Backup failed: $safeError"
            val failedAt = System.currentTimeMillis()
            store.update { it.copy(lastFailureAt = failedAt, lastStatus = message) }
            BackupNotifications.post(
                appContext,
                if (scheduled) BackupNotificationKind.DAILY else BackupNotificationKind.MANUAL,
                success = false,
                destinationName = if (s.folderUri == null) "Download/AndroidHarness2/backups" else "Chosen backup folder",
                sizeBytes = null,
                error = safeError,
                enabledSetting = s.notify,
                atMillis = failedAt,
            )
            false
        } finally {
            password?.fill('\u0000')
        }
    }

    private class Target(val uri: Uri, val displayName: String, val destinationName: String, val publish: () -> Unit = {})

    private fun createTarget(s: DailyBackupSettings, name: String): Target {
        s.folderUri?.let { tree ->
            val dir = DocumentFile.fromTreeUri(appContext, Uri.parse(tree))
                ?: throw ChatBackupException("Backup folder is unavailable. Choose it again in Settings.")
            if (!dir.canWrite()) throw ChatBackupException("Backup folder is not writable. Choose it again in Settings.")
            var candidate = name
            var suffix = 2
            while (dir.findFile(candidate) != null) {
                val enc = if (name.endsWith(".enc")) ".enc" else ""
                candidate = name.removeSuffix(".enc").removeSuffix(".${ChatBackupArchive.EXTENSION}") +
                    "-${suffix++}.${ChatBackupArchive.EXTENSION}$enc"
            }
            val file = dir.createFile("application/octet-stream", candidate)
                ?: throw ChatBackupException("Could not create the backup file.")
            return Target(file.uri, candidate, "${dir.name ?: "Chosen backup folder"}/$candidate")
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AndroidHarness2/backups")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw ChatBackupException("Could not create the backup file in Downloads.")
            return Target(uri, name, "Download/AndroidHarness2/backups/$name") {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            }
        }
        // Pre-Android 10 fallback: app-specific external folder, no permission needed.
        val dir = File(appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "AndroidHarness2/backups")
        dir.mkdirs()
        val file = File(dir, name)
        return Target(Uri.fromFile(file), name, "Download/AndroidHarness2/backups/$name")
    }

    private fun prune(s: DailyBackupSettings) {
        runCatching {
            s.folderUri?.let { tree ->
                val dir = DocumentFile.fromTreeUri(appContext, Uri.parse(tree)) ?: return
                val files = dir.listFiles().filter { it.isFile }
                val byName = files.associateBy { it.name.orEmpty() }
                DailyBackupRetention.selectPrune(byName.keys, s.keep)
                    .forEach { byName[it]?.delete() }
                return
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = appContext.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val byName = mutableMapOf<String, Uri>()
                resolver.query(
                    collection,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("${Environment.DIRECTORY_DOWNLOADS}/AndroidHarness2/backups%"),
                    null,
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        byName[cursor.getString(nameCol)] =
                            Uri.withAppendedPath(collection, cursor.getLong(idCol).toString())
                    }
                }
                DailyBackupRetention.selectPrune(byName.keys, s.keep)
                    .forEach { byName[it]?.let { uri -> resolver.delete(uri, null, null) } }
            } else {
                val dir = File(appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "AndroidHarness2/backups")
                val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
                val byName = files.associateBy { it.name }
                DailyBackupRetention.selectPrune(byName.keys, s.keep)
                    .forEach { byName[it]?.delete() }
            }
        }
    }

    companion object {
        const val WORK_NAME = "daily-backup"
        const val WORK_NOW_NAME = "daily-backup-now"
        const val KEY_SCHEDULED = "scheduled"
                private const val PASSWORD_SLOT = "daily-backup-password"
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
            runAttemptCount < 2 -> Result.retry()
            else -> Result.failure()
        }
    }
}
