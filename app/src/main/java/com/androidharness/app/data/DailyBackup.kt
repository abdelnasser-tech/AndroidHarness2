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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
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
    val includeImages: Boolean = false,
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
    /** A failure newer than the last success still needs a verified retry. */
    val retryDue: Boolean = false,
    val lastFailureRetryable: Boolean? = null,
    /** idle, queued, running, success, failed, interrupted. Persisted so a tap is never invisible. */
    val runState: String = "idle",
    val runPhase: String? = null,
    val runStartedAt: Long = 0,
    val lastTapAt: Long = 0,
    val enqueueId: String? = null,
    val enqueueState: String? = null,
    val lastErrorClass: String? = null,
    val lastFailurePhase: String? = null,
    /**
     * versionCode of the build that produced the current error banner
     * (G9). 0 = legacy banner written before keying existed. A banner
     * whose versionCode differs from the running build is dropped on
     * start, so an update never inherits the previous build's error.
     */
    val bannerVersionCode: Int = 0,
)

object DailyBackupSchedule {
    const val HOUR = 0
    const val MINUTE = 0

    /** Next local midnight strictly after [now], in [now]'s zone. */
    fun nextMidnightMillis(now: ZonedDateTime = ZonedDateTime.now()): Long =
        nextRunMillis(HOUR, MINUTE, now)

    /** Next local occurrence of hour:minute strictly after [now]. */
    fun missedToday(lastSuccessAt: Long, now: ZonedDateTime = ZonedDateTime.now()): Boolean {
        if (lastSuccessAt <= 0) return false
        return lastSuccessAt < now.toLocalDate().atStartOfDay(now.zone).toInstant().toEpochMilli()
    }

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
    val retryAfterUserChange: Boolean = false,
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
        val capExceeded = chain.filterIsInstance<BackupArchiveCap.ExceededException>().firstOrNull()
        return when {
            // Over the 100 MB cap: retrying the same data cannot help and
            // the destination is not at fault, so no repair, no retry.
            capExceeded != null -> DailyBackupFailureInfo(
                capExceeded.message ?: "Backup too large for the 100 MB limit. Partial backup deleted.",
                repairNeeded = false, retryable = false,
            )
            noSpace -> DailyBackupFailureInfo(
                "Not enough free storage space to write the backup. Free space, then retry.",
                repairNeeded = false, retryable = false, retryAfterUserChange = true,
            )
            permission && phase == DailyBackupPhase.DESTINATION -> DailyBackupFailureInfo(
                "Android denied access to the backup destination. The folder may belong to another app, or its access grant was revoked. Repair the destination once, then retry.",
                repairNeeded = true, retryable = false, retryAfterUserChange = true,
            )
            permission -> DailyBackupFailureInfo(
                "Android denied access while preparing the backup. Unreadable files are skipped, so retry once; if it repeats, copy diagnostics from Daily automatic backups.",
                repairNeeded = false, retryable = true,
            )
            stale && phase == DailyBackupPhase.DESTINATION -> DailyBackupFailureInfo(
                "The backup destination no longer exists or its access grant is stale. Choose the folder again, then retry.",
                repairNeeded = true, retryable = false, retryAfterUserChange = true,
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

object DailyBackupMigration {
    const val STUCK_AFTER_MS = 45L * 60 * 1000

    fun isStaleFailure(s: DailyBackupSettings): Boolean =
        s.lastFailureAt > 0 && s.lastFailureAt > s.lastSuccessAt

    /** An error banner is on screen: repair text, a failed state, or a failure status. */
    fun hasErrorBanner(s: DailyBackupSettings): Boolean =
        s.repairNeeded || s.runState in setOf("failed", "interrupted") ||
            (isStaleFailure(s) && s.lastStatus != null)

    /**
     * G9: drop an error banner written by a different build (upgrade,
     * downgrade, or a legacy unkeyed banner). The banner text and repair
     * flag clear; failure history, the safety copy, and a due retry are
     * kept, so the work is not lost — a retry that fails again under the
     * running build re-banners stamped with its versionCode. Same-build
     * process restart keeps the banner (keyed by versionCode, not by
     * process).
     */
    fun dropStaleVersionBanner(s: DailyBackupSettings, currentVersionCode: Int): DailyBackupSettings {
        if (currentVersionCode <= 0 || s.bannerVersionCode == currentVersionCode ||
            !hasErrorBanner(s)) return s
        return s.copy(
            lastStatus = null, repairNeeded = false,
            lastErrorClass = null, lastFailurePhase = null,
            runState = if (s.runState in setOf("failed", "interrupted")) "idle" else s.runState,
            runPhase = if (s.runState in setOf("failed", "interrupted")) null else s.runPhase,
            bannerVersionCode = currentVersionCode,
        )
    }

    fun isStuck(s: DailyBackupSettings, now: Long): Boolean =
        s.runState in setOf("queued", "running") &&
            (s.runStartedAt <= 0 || now - s.runStartedAt > STUCK_AFTER_MS)

    /**
     * Update/foreground migration. A failure newer than the last success
     * is never carried as a quiet raw error with the next run a day away:
     * it becomes repair plus retry-due-now until a publish and readback
     * verified success clears it. A persisted queued/running state from a
     * dead process becomes interrupted and retryable instead of a stuck
     * duplicate guard.
     */
    fun migrate(
        s: DailyBackupSettings,
        now: Long,
        processRestarted: Boolean = false,
        destinationLabel: String = "Download/AndroidHarness2/backups",
        currentVersionCode: Int = 0,
    ): DailyBackupSettings {
        var next = s
        if ((processRestarted && next.runState in setOf("queued", "running")) || isStuck(next, now)) {
            next = next.copy(
                runState = "interrupted", runPhase = "interrupted", retryDue = true,
                enqueueState = "expired",
                lastStatus = "Backup was interrupted before it finished. Retry is due now; destination: $destinationLabel.",
            )
        }
        // G9/T11: an error banner from another build (or a legacy
        // unkeyed one) clears on first start after the update instead
        // of riding across it. A banner this build produced survives
        // process restart untouched.
        next = dropStaleVersionBanner(next, currentVersionCode)
        // Only reword a banner that is actually present; a dropped
        // banner keeps its failure timestamp as history and must not
        // resurrect on the next foreground migration.
        val knownNonRetryable = next.lastFailureRetryable == false ||
            next.lastErrorClass == "ExceededException" ||
            next.lastStatus?.contains("Backup too large") == true
        if (knownNonRetryable && isStaleFailure(next)) {
            next = next.copy(retryDue = false, repairNeeded = false,
                lastFailureRetryable = false,
                runState = if (next.runState == "queued") "failed" else next.runState,
                runPhase = if (next.runState == "queued") next.lastFailurePhase else next.runPhase,
                enqueueState = if (next.runState == "queued") null else next.enqueueState)
        }
        if (!knownNonRetryable && isStaleFailure(next) && (next.lastStatus != null || next.repairNeeded)) {
            val raw = next.lastStatus.orEmpty()
            val plain = when {
                raw.contains("EACCES", true) || raw.contains("Permission denied", true) ->
                    "Android denied access to the backup destination (permission denied) during the destination step"
                raw.isBlank() || raw.length < 24 ->
                    "The last backup failed (${raw.ifBlank { "unknown error" }})"
                else -> raw.removePrefix("Backup failed: ").removePrefix("Backup failed ")
            }
            next = next.copy(
                repairNeeded = true,
                retryDue = true,
                bannerVersionCode = if (currentVersionCode > 0) currentVersionCode
                    else next.bannerVersionCode,
                lastFailurePhase = next.lastFailurePhase ?: "destination",
                lastErrorClass = next.lastErrorClass ?: if (raw.contains("EACCES", true)) "EACCES" else null,
                lastStatus = "Backup failed: $plain. Destination: $destinationLabel. " +
                    "Repair or retry is due now, not at the next midnight run." +
                    if (next.lastSuccessAt > 0) " Last successful backup is still recorded below." else "",
            )
        }
        return next
    }

    data class ListingEntry(val name: String, val sizeBytes: Long, val modifiedAt: Long, val id: String)

    /**
     * Backfill only when one own-pattern file plausibly is the recorded
     * success: modified in the half hour before it (the run builds, then
     * publishes, then records success) and not after a later failure.
     * Ambiguous or absent listings stay unknown, never invented.
     */
    fun backfillCandidate(s: DailyBackupSettings, entries: List<ListingEntry>): ListingEntry? {
        if (s.lastSuccessAt <= 0 || s.lastFileName != null) return null
        val candidates = entries.filter {
            DailyBackupRetention.NAME_PATTERN.matches(it.name) &&
                it.modifiedAt in (s.lastSuccessAt - 30 * 60 * 1000)..(s.lastSuccessAt + 2 * 60 * 1000)
        }.sortedByDescending { it.modifiedAt }
        val first = candidates.firstOrNull() ?: return null
        // Two different files equally close means we cannot prove which one.
        if (candidates.size > 1 && candidates[1].modifiedAt == first.modifiedAt &&
            candidates[1].name != first.name) return null
        return first
    }

    /** Success clears stale failure only after publish plus readback verify. */
    fun clearAfterVerifiedSuccess(s: DailyBackupSettings, verified: Boolean): DailyBackupSettings =
        if (!verified) s else s.copy(
            lastFailureAt = 0, repairNeeded = false, retryDue = false, lastFailureRetryable = null,
            runState = "success", runPhase = "complete", lastErrorClass = null,
            lastFailurePhase = null, safetyCopyName = null,
        )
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
            appendLine("Retry due now: ${settings.retryDue}")
            appendLine("Run state: ${settings.runState}")
            appendLine("Run phase: ${settings.runPhase ?: "none"}")
            appendLine("Run started at: ${settings.runStartedAt}")
            appendLine("Last Backup now tap at: ${settings.lastTapAt}")
            appendLine("Enqueue id: ${settings.enqueueId ?: "none"}")
            appendLine("Enqueue state: ${settings.enqueueState ?: "none"}")
            appendLine("Banner versionCode: ${settings.bannerVersionCode}")
            appendLine("Last error class: ${settings.lastErrorClass ?: "none"}")
            appendLine("Last failure phase: ${settings.lastFailurePhase ?: "none"}")
            appendLine("Safety copy: ${settings.safetyCopyName ?: "none"}")
            appendLine("Last success at: ${settings.lastSuccessAt}")
            appendLine("Last failure at: ${settings.lastFailureAt}")
            appendLine("Last file: ${settings.lastFileName ?: "unknown"}")
            appendLine("Last size bytes: ${settings.lastSizeBytes}")
            appendLine("Last sha256: ${settings.lastSha256 ?: "unknown"}")
            appendLine("Next run at: $nextRunAt")
            append("Status: ${BackupNotificationContentBuilder.sanitizeError(settings.lastStatus)}")
        }
    }
}

class DailyBackupStore(context: Context, private val currentVersionCode: Int = 0) {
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
        includeImages = false,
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
        retryDue = prefs.getBoolean("retryDue", false),
        lastFailureRetryable = if (prefs.contains("lastFailureRetryable")) prefs.getBoolean("lastFailureRetryable", false) else null,
        runState = prefs.getString("runState", "idle") ?: "idle",
        runPhase = prefs.getString("runPhase", null),
        runStartedAt = prefs.getLong("runStartedAt", 0),
        lastTapAt = prefs.getLong("lastTapAt", 0),
        enqueueId = prefs.getString("enqueueId", null),
        enqueueState = prefs.getString("enqueueState", null),
        lastErrorClass = prefs.getString("lastErrorClass", null),
        lastFailurePhase = prefs.getString("lastFailurePhase", null),
        bannerVersionCode = prefs.getInt("bannerVersionCode", 0),
    )

    @Synchronized
    fun update(transform: (DailyBackupSettings) -> DailyBackupSettings): DailyBackupSettings {
        val raw = transform(_settings.value)
        val next = raw.copy(
            // Media never travels in backups; any stored opt-in is dropped.
            includeImages = false,
            // Fixed local midnight; migrate any stored 02:00 schedule.
            hour = DailyBackupSchedule.HOUR,
            minute = DailyBackupSchedule.MINUTE,
            keep = raw.keep.coerceIn(1, 365),
            // G9: a run or error banner produced by this build is keyed
            // to it, so the next build drops it and this build's own
            // restart keeps it.
            bannerVersionCode = if (currentVersionCode > 0 &&
                (raw.repairNeeded || raw.runState in setOf("queued", "running", "failed")))
                currentVersionCode else raw.bannerVersionCode,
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
            .putBoolean("retryDue", next.retryDue)
            .apply { if (next.lastFailureRetryable == null) remove("lastFailureRetryable") else putBoolean("lastFailureRetryable", next.lastFailureRetryable) }
            .putString("runState", next.runState)
            .putString("runPhase", next.runPhase)
            .putLong("runStartedAt", next.runStartedAt)
            .putLong("lastTapAt", next.lastTapAt)
            .putString("enqueueId", next.enqueueId)
            .putString("enqueueState", next.enqueueState)
            .putString("lastErrorClass", next.lastErrorClass)
            .putString("lastFailurePhase", next.lastFailurePhase)
            .putInt("bannerVersionCode", next.bannerVersionCode)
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
    /** Running build's versionCode; keys error banners (G9). 0 if unreadable. */
    val appVersionCode: Int = runCatching {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt()
        else @Suppress("DEPRECATION") info.versionCode
    }.getOrDefault(0)
    val store = DailyBackupStore(appContext, appVersionCode)
    val settings: StateFlow<DailyBackupSettings> get() = store.settings
    private val work get() = WorkManager.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // New process: any persisted queued/running state belongs to a
        // dead run. Migrate stale failures and stuck guards immediately,
        // before Settings can render the old raw EACCES or a dead button.
        runCatching {
            val label = DailyBackupDestinationPolicy.label(
                DailyBackupDestinationPolicy.select(Build.VERSION.SDK_INT, settings.value.folderUri))
            val migrated = DailyBackupMigration.migrate(
                settings.value, System.currentTimeMillis(),
                processRestarted = true, destinationLabel = label,
                currentVersionCode = appVersionCode)
            if (migrated != settings.value) store.update { migrated }
        }
    }

    private fun destinationLabel(s: DailyBackupSettings): String =
        DailyBackupDestinationPolicy.label(
            DailyBackupDestinationPolicy.select(Build.VERSION.SDK_INT, s.folderUri))

    /** Foreground/update migration plus metadata backfill and retry scheduling. */
    fun migrateOnForeground() {
        runCatching {
            val migrated = DailyBackupMigration.migrate(
                settings.value, System.currentTimeMillis(),
                destinationLabel = destinationLabel(settings.value),
                currentVersionCode = appVersionCode)
            if (migrated != settings.value) store.update { migrated }
        }
        scope.launch { runCatching { backfillLastSuccessMetadata() } }
        if (settings.value.enabled && settings.value.retryDue &&
            settings.value.runState !in setOf("queued", "running")) {
            enqueueRetryNow()
        } else if (settings.value.enabled &&
            settings.value.runState !in setOf("queued", "running") &&
            DailyBackupSchedule.missedToday(settings.value.lastSuccessAt) &&
            !(settings.value.lastFailureRetryable == false &&
              !DailyBackupSchedule.missedToday(settings.value.lastFailureAt))) {
            enqueueRetryNow()
        }
    }

    private fun enqueueRetryNow() {
        val id = UUID.randomUUID().toString()
        store.update {
            it.copy(runState = "queued", runPhase = "queued retry",
                runStartedAt = System.currentTimeMillis(), enqueueId = id,
                enqueueState = "enqueueing retry")
        }
        runCatching {
            work.enqueueUniqueWork(
                WORK_RETRY_NAME, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<DailyBackupWorker>()
                    .setInputData(workDataOf(KEY_SCHEDULED to false, KEY_ENQUEUE_ID to id))
                    .build(),
            )
            store.update { it.copy(enqueueState = "queued with WorkManager") }
        }.onFailure { e ->
            store.update {
                it.copy(runState = "failed", runPhase = "enqueue", retryDue = true,
                    enqueueState = "enqueue failed", lastErrorClass = e.javaClass.simpleName,
                    lastFailurePhase = "enqueue",
                    lastStatus = "Backup retry could not be queued: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** (Re)schedule from current settings; call on setting change and app start. */
    fun reschedule() {
        migrateOnForeground()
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

    /**
     * A tap is visible synchronously: queued state, phase, tap time and
     * enqueue id persist before WorkManager is asked, so the button can
     * never look dead. A stuck in-flight guard expires and is replaced;
     * a live run disables duplicates with its phase named in Settings.
     */
    fun backupNow() {
        val now = System.currentTimeMillis()
        val current = DailyBackupMigration.migrate(
            settings.value, now, destinationLabel = destinationLabel(settings.value),
            currentVersionCode = appVersionCode)
        if (current.runState in setOf("queued", "running") &&
            !DailyBackupMigration.isStuck(current, now)) {
            store.update {
                current.copy(lastTapAt = now,
                    lastStatus = "Backup already ${current.runState} since " +
                        "${java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(current.runStartedAt))} " +
                        "(${current.runPhase ?: "working"}). Duplicate tap ignored until it finishes or times out.")
            }
            return
        }
        val id = UUID.randomUUID().toString()
        store.update {
            current.copy(
                runState = "queued", runPhase = "queued", runStartedAt = now,
                lastTapAt = now, enqueueId = id, enqueueState = "enqueueing",
                lastStatus = "Backup queued. Preparing the archive next.",
            )
        }
        runCatching {
            val operation = work.enqueueUniqueWork(
                WORK_NOW_NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<DailyBackupWorker>()
                    .setInputData(workDataOf(KEY_SCHEDULED to false, KEY_ENQUEUE_ID to id))
                    .build(),
            )
            store.update { it.copy(enqueueState = "queued with WorkManager") }
            operation.result.addListener({
                runCatching {
                    if (settings.value.enqueueId == id &&
                        settings.value.runState == "queued") {
                        store.update { it.copy(enqueueState = "accepted by WorkManager") }
                    }
                }
            }, { it.run() })
        }.onFailure { e ->
            store.update {
                it.copy(runState = "failed", runPhase = "enqueue", retryDue = true,
                    enqueueState = "enqueue failed", lastErrorClass = e.javaClass.simpleName,
                    lastFailurePhase = "enqueue", lastFailureAt = System.currentTimeMillis(),
                    lastStatus = "Backup could not be queued: ${e.message ?: e.javaClass.simpleName}")
            }
            BackupNotifications.post(
                appContext, BackupNotificationKind.MANUAL, success = false,
                destinationName = destinationLabel(settings.value), sizeBytes = null,
                error = "Backup could not be queued: ${e.message ?: e.javaClass.simpleName}",
                lastSuccessAt = settings.value.lastSuccessAt, repairNeeded = true,
                enabledSetting = settings.value.notify,
                atMillis = System.currentTimeMillis(),
            )
        }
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
        val started = System.currentTimeMillis()
        store.update {
            it.copy(runState = "running", runPhase = "building archive",
                runStartedAt = if (it.runStartedAt > 0 && it.runState in setOf("queued", "running")) it.runStartedAt else started,
                enqueueState = it.enqueueState ?: "running",
                lastStatus = "Backup running: building archive.")
        }
        return try {
            withTimeout(RUN_TIMEOUT_MS) { runBackupInternal(scheduled) }
        } catch (e: TimeoutCancellationException) {
            val failedAt = System.currentTimeMillis()
            store.update {
                it.copy(runState = "failed", runPhase = "timeout", retryDue = true,
                    lastFailureAt = failedAt, lastErrorClass = "TimeoutCancellationException",
                    lastFailurePhase = it.runPhase ?: "unknown",
                    lastStatus = "Backup timed out after 40 minutes and was stopped. Retry is due now; destination: ${destinationLabel(it)}.")
            }
            BackupNotifications.post(
                appContext,
                if (scheduled) BackupNotificationKind.DAILY else BackupNotificationKind.MANUAL,
                success = false, destinationName = destinationLabel(settings.value),
                sizeBytes = null, error = "Backup timed out after 40 minutes and was stopped.",
                lastSuccessAt = settings.value.lastSuccessAt, repairNeeded = true,
                enabledSetting = settings.value.notify, atMillis = failedAt,
            )
            false
        }
    }

    private suspend fun runBackupInternal(scheduled: Boolean = false): Boolean {
        val s = settings.value
        fun reportPhase(phase: DailyBackupPhase, label: String) {
            store.update {
                it.copy(runState = "running", runPhase = label,
                    lastStatus = "Backup running: $label.")
            }
        }
        var password: CharArray? = null
        var phase = DailyBackupPhase.BUILD; reportPhase(phase, "building archive")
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
            phase = DailyBackupPhase.BUILD; reportPhase(phase, "building archive")
            val payload = containerProvider()?.let { FullBackup(it).buildPayload(includeKeys = s.encrypt) }
            phase = DailyBackupPhase.STAGE; reportPhase(phase, "staging archive")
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
                    images = false,
                    password = password,
                    everything = payload,
                ),
            )
            phase = DailyBackupPhase.VERIFY; reportPhase(phase, "verifying archive")
            val sha256 = verifyStaged(stageFile, encrypted = s.encrypt)
            val sizeBytes = stageFile.length()
            phase = DailyBackupPhase.DESTINATION; reportPhase(phase, "publishing to destination and reading back")
            val target = publishToDestination(s, name, stageFile, sha256)
            phase = DailyBackupPhase.PRUNE; reportPhase(phase, "pruning old backups")
            prune(s, keepName = target.displayName)
            clearSafetyCopies()
            val skippedNote = result.skippedSummary?.let { " $it" } ?: ""
            val message = if (payload != null) {
                "Backed up ${result.sessions} chats, ${payload.skills} skills, " +
                    "${payload.plugins} plugins and ${payload.workspaceFiles.size} workspace files " +
                    "to ${target.destinationName}.$skippedNote"
            } else {
                "Backed up ${result.sessions} chats to ${target.destinationName}.$skippedNote"
            }
            val completedAt = System.currentTimeMillis()
            store.update {
                // publishToDestination returns only after write plus
                // readback SHA-256 verification, so stale failure clears.
                DailyBackupMigration.clearAfterVerifiedSuccess(
                    it.copy(
                        lastSuccessAt = completedAt, lastStatus = message,
                        lastFileName = target.displayName, lastSizeBytes = sizeBytes,
                        lastDestination = target.destinationName, lastSha256 = sha256,
                    ),
                    verified = true,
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
            if (e !is TimeoutCancellationException) {
                store.update {
                    it.copy(runState = "interrupted", runPhase = phase.name.lowercase(),
                        retryDue = true, lastErrorClass = e.javaClass.simpleName,
                        lastFailurePhase = phase.name.lowercase(),
                        lastStatus = "Backup was interrupted during the ${phase.name.lowercase()} step. Retry is due now.")
                }
            }
            throw e
        } catch (e: Exception) {
            val info = DailyBackupFailure.classify(e, phase)
            lastRunRetryable = info.retryable
            // A verified staged archive survives a destination failure as a
            // labeled safety copy. It is not the daily backup destination.
            var safetyName: String? = null
            val stageFile = staged
            if (phase == DailyBackupPhase.DESTINATION && stageFile != null && stageFile.isFile &&
                stageFile.length() <= BackupArchiveCap.MAX_BYTES && stagedName != null) {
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
            val message = "Backup failed during the ${phase.name.lowercase()} step: ${info.plainMessage} " +
                "Destination: ${destinationLabel(s)}.$safetyNote"
            val failedAt = System.currentTimeMillis()
            store.update {
                it.copy(
                    lastFailureAt = failedAt, lastStatus = message,
                    repairNeeded = info.repairNeeded,
                    retryDue = info.retryable, lastFailureRetryable = info.retryable,
                    enqueueState = if (info.retryable) it.enqueueState else null,
                    runState = "failed",
                    runPhase = phase.name.lowercase(),
                    lastErrorClass = e.javaClass.simpleName,
                    lastFailurePhase = phase.name.lowercase(),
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
                showRetry = info.retryable || info.retryAfterUserChange,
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
        // Final staged size, encryption overhead included, must fit the
        // cap before anything is published; the caller deletes the stage.
        BackupArchiveCap.requireWithinCap(file.length())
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
            out.use { raw -> staged.inputStream().use { input -> input.copyTo(BackupArchiveCap.CountingOutputStream(raw), 64 * 1024) } }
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
            out.use { raw -> staged.inputStream().use { input -> input.copyTo(BackupArchiveCap.CountingOutputStream(raw), 64 * 1024) } }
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
        try {
            temp.outputStream().buffered(256 * 1024).use { raw ->
                staged.inputStream().use { input ->
                    input.copyTo(BackupArchiveCap.CountingOutputStream(raw), 64 * 1024)
                }
            }
            BackupArchiveCap.requireWithinCap(temp.length())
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

    /**
     * Fill last file/size/SHA from the destination listing only when the
     * candidate is provable. Otherwise fields stay unknown in Settings
     * and diagnostics instead of showing none/0 as if measured.
     */
    private fun backfillLastSuccessMetadata() {
        val s = settings.value
        if (s.lastSuccessAt <= 0 || s.lastFileName != null) return
        val entries = mutableListOf<DailyBackupMigration.ListingEntry>()
        val uris = mutableMapOf<String, Uri>()
        when (DailyBackupDestinationPolicy.select(Build.VERSION.SDK_INT, s.folderUri)) {
            DailyBackupDestination.MEDIASTORE_DOWNLOADS -> {
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                appContext.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
                        MediaStore.Downloads.SIZE, MediaStore.Downloads.DATE_MODIFIED),
                    "${MediaStore.Downloads.RELATIVE_PATH} IN (?, ?)",
                    arrayOf(RELATIVE_PATH, "$RELATIVE_PATH/"), null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0).toString()
                        entries += DailyBackupMigration.ListingEntry(
                            cursor.getString(1).orEmpty(), cursor.getLong(2),
                            cursor.getLong(3) * 1000, id)
                        uris[id] = Uri.withAppendedPath(collection, id)
                    }
                }
            }
            DailyBackupDestination.SAF_FOLDER -> {
                val dir = DocumentFile.fromTreeUri(appContext, Uri.parse(s.folderUri)) ?: return
                dir.listFiles().filter { it.isFile }.forEach { file ->
                    val id = file.uri.toString()
                    entries += DailyBackupMigration.ListingEntry(
                        file.name.orEmpty(), file.length(), file.lastModified(), id)
                    uris[id] = file.uri
                }
            }
            DailyBackupDestination.APP_SPECIFIC -> {
                val dir = File(
                    appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                    "AndroidHarness2/backups")
                dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                    entries += DailyBackupMigration.ListingEntry(
                        file.name, file.length(), file.lastModified(), file.absolutePath)
                    uris[file.absolutePath] = Uri.fromFile(file)
                }
            }
        }
        val candidate = DailyBackupMigration.backfillCandidate(s, entries) ?: return
        val sha = uris[candidate.id]?.let { runCatching { sha256(it) }.getOrNull() }
        store.update {
            if (it.lastFileName != null) it else it.copy(
                lastFileName = candidate.name, lastSizeBytes = candidate.sizeBytes,
                lastSha256 = sha,
                lastDestination = it.lastDestination ?: destinationLabel(it) + "/" + candidate.name,
            )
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
        const val WORK_RETRY_NAME = "daily-backup-retry"
        const val KEY_ENQUEUE_ID = "enqueueId"
        private const val RUN_TIMEOUT_MS = 40L * 60 * 1000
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
