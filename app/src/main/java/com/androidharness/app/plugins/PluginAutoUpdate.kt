package com.androidharness.app.plugins

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.androidharness.app.HarnessApp
import java.util.concurrent.TimeUnit

/** Outcome of one automatic-update pass: what changed, and what failed and why. */
data class PluginAutoUpdateResult(
    val updated: List<String> = emptyList(),
    val unchanged: List<String> = emptyList(),
    val failures: List<Pair<String, String>> = emptyList(),
    /** True when another pass held the lock and this pass checked nothing. */
    val skippedBusy: Boolean = false,
    /** Plugins whose source was actually resolved in this pass. */
    val checkedIds: Set<String> = emptySet(),
)

/**
 * Pure decisions behind automatic plugin updates and the Installed list filter, kept
 * separate from IO so both are unit-testable.
 */
object PluginAutoUpdatePolicy {
    /** Sources whose latest revision can be resolved without running anything. */
    val updatableKinds = setOf("npm", "github", "git")

    /** Foreground resumes check at most this often, with this shorter gate. */
    const val FOREGROUND_INTERVAL_MS = 15 * 60 * 1000L

    fun foregroundDue(lastForegroundCheckAt: Long, now: Long): Boolean =
        lastForegroundCheckAt <= 0 || now - lastForegroundCheckAt >= FOREGROUND_INTERVAL_MS

    /**
     * A plugin updates by itself when its own toggle is on, whatever its scope
     * (global or project) and whether it is currently enabled: the toggle is the
     * consent, and updating preserves the enabled state and project overrides.
     * [force] skips the interval gate for an explicit "update all" from the UI,
     * but never overrides the per-plugin toggle.
     */
    fun eligible(record: InstalledPlugin, now: Long, every: Long, force: Boolean = false): Boolean =
        record.autoUpdate && record.origin.kind in updatableKinds &&
            (force || now - record.checkedAt > every)

    fun due(records: List<InstalledPlugin>, now: Long, every: Long, force: Boolean = false): List<InstalledPlugin> =
        records.filter { eligible(it, now, every, force) }

    /** When the next automatic attempt is due; 0 when it may run now. */
    fun nextAttemptAt(record: InstalledPlugin, now: Long, every: Long): Long =
        if (!record.autoUpdate || record.origin.kind !in updatableKinds) 0
        else (record.checkedAt + every).takeIf { it > now } ?: 0

    /**
     * Branch-tracked plugins the catalog already proved have an update and
     * whose toggle is on: opening the manager updates these promptly
     * instead of waiting out the interval gate.
     */
    /** Exact revision identity; short labels are display only and never compared. */
    fun sameRevision(installed: String, remote: String): Boolean =
        installed.isNotBlank() && remote.isNotBlank() && installed.trim() == remote.trim()

    fun updateStatusLines(record: InstalledPlugin, nextAttemptAt: Long): List<Pair<String, String>> {
        fun time(at: Long): String = if (at <= 0) "never" else
            java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
                .format(java.util.Date(at))
        val lines = mutableListOf<Pair<String, String>>()
        lines += "Version" to PluginIdentity.versionLabel(record)
        lines += "Source type" to PluginIdentity.sourceTypeLabel(record)
        lines += "Installed revision" to PluginIdentity.revisionLabel(record)
        lines += "Remote revision" to (PluginIdentity.displayRevision(record.remoteRevision) ?: "not checked yet")
        lines += "Last checked" to time(record.checkedAt)
        lines += "Last update attempt" to time(record.lastUpdateAttemptAt)
        lines += "Last update result" to record.lastUpdateResult.ifBlank { "never attempted" }
        if (record.lastUpdatePhase.isNotBlank()) lines += "Last update phase" to record.lastUpdatePhase
        if (record.lastUpdateError.isNotBlank()) lines += "Last update error" to record.lastUpdateError
        lines += "Next retry" to when {
            !record.autoUpdate -> "automatic update off"
            record.origin.kind !in updatableKinds -> "manual only"
            nextAttemptAt > 0 -> time(nextAttemptAt)
            else -> "now"
        }
        return lines
    }

    /** Short revision label for branch-tracked plugins whose version may not bump. */
    fun shortRevision(revision: String): String {
        val clean = PluginIdentity.displayRevision(revision) ?: return ""
        return if (clean.length >= 12 && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' })
            clean.take(7) else clean
    }

    fun promptUpdateIds(records: List<InstalledPlugin>, updateIds: Set<String>): Set<String> =
        records.filter { it.id in updateIds && it.autoUpdate && it.origin.kind in updatableKinds }
            .map { it.id }.toSet()

    private val exactVersion = Regex("v?[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?")

    /**
     * The origin an update should resolve. Installing from an exact version
     * (`rea-agents@7.1.0`, a `v7.1.0` tag) stores that pin as the origin
     * ref, and resolving it again can only ever return the same release:
     * the update check reports current forever while latest moves on, a
     * silent stale pin. An update the user asked for, or consented to with
     * the auto-update toggle, tracks the moving target instead: npm
     * `latest`, the repository's default branch. Dist-tags such as `beta`
     * and branch names already move and are kept. The prepared update
     * carries this origin, so the stored record stops being pinned.
     */
    fun updateOrigin(origin: PluginOrigin): PluginOrigin = when {
        origin.kind == "npm" && exactVersion.matches(origin.ref.trim()) ->
            origin.copy(ref = "latest")
        origin.kind in setOf("github", "git") && exactVersion.matches(origin.ref.trim()) ->
            origin.copy(ref = "")
        else -> origin
    }

    /**
     * Which installed plugins the Installed tab shows. "updates" is its own filter
     * across both scopes; it must not fall through to the project-scope branch,
     * which hid every global plugin with an update behind an empty list.
     */
    fun visible(
        records: List<InstalledPlugin>,
        scopeFilter: String,
        projectScope: String?,
        updateIds: Set<String>,
        query: String,
    ): List<InstalledPlugin> {
        val words = query.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        return records.filter { record ->
            when (scopeFilter) {
                "global" -> record.scope == "global"
                "project" -> record.scope == projectScope
                "updates" -> record.id in updateIds
                else -> true
            }
        }.filter { record ->
            words.all { record.name.contains(it, true) || record.description.contains(it, true) }
        }
    }
}

/** Periodic background checks so updates land even when the app is rarely opened. */
object PluginAutoUpdateScheduler {
    const val WORK_NAME = "plugin-auto-update-v2"
    const val INTERVAL_HOURS = 1L

    fun schedule(context: Context) {
        runCatching {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork("plugin-auto-update")
            manager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<PluginAutoUpdateWorker>(INTERVAL_HOURS, TimeUnit.HOURS)
                    .setInitialDelay(15, TimeUnit.MINUTES)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                    )
                    .build(),
            )
        }
    }
}

class PluginAutoUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? HarnessApp ?: return Result.failure()
        runCatching { app.container.managedComponentUpdates() }
        val result = runCatching { app.container.pluginManager.autoUpdate() }
            .getOrElse { return if (runAttemptCount < 2) Result.retry() else Result.failure() }
        if (result.failures.isNotEmpty()) {
            notifyFailure(applicationContext, result.failures)
            // One retry for transient network failures; the interval gate in
            // autoUpdate keeps a persistently broken source from being hammered.
            return if (runAttemptCount < 1) Result.retry() else Result.success()
        }
        return Result.success()
    }

    companion object {
        private const val CHANNEL = "plugin-updates"
        private const val NOTIFICATION_ID = 0x504C

        /** Failure notice naming the plugins; no plugin content or credentials. */
        fun notifyFailure(context: Context, failures: List<Pair<String, String>>) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Plugin updates", NotificationManager.IMPORTANCE_LOW),
                )
                val names = failures.joinToString(", ") { it.first }
                manager.notify(
                    NOTIFICATION_ID,
                    Notification.Builder(context, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_sys_warning)
                        .setContentTitle("Plugin update failed")
                        .setContentText(names)
                        .setStyle(Notification.BigTextStyle().bigText(
                            failures.joinToString("\n") { "${it.first}: ${it.second}" },
                        ))
                        .setAutoCancel(true)
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .build(),
                )
            }
        }
    }
}
