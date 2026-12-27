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

    // Exact forms a user can actually enter: `7.1.0`, `v7.1.0`, `=7.1.0`,
    // partial tags `v7.1` / `v7`, and full or abbreviated commit SHAs
    // (7-40 hex with both a digit and a letter, so a numeric branch name
    // such as `2024` stays a moving ref). Misreading a moving ref as a pin
    // only skips automatic updates, the safe direction.
    private val exactVersion = Regex(
        "=?v?[0-9]+\\.[0-9]+(?:\\.[0-9]+)?(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?|v[0-9]+")
    private val commitSha = Regex(
        "(?=[0-9a-fA-F]*[0-9])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{7,40}")

    /**
     * True when the install origin is pinned to one exact release: an exact
     * version (`rea-agents@7.1.0`, a `v7.1.0` tag) or a full commit SHA.
     * A pin is a deliberate choice of that code, so automatic updates skip
     * it instead of silently rewriting it to npm `latest` or the default
     * branch. Moving refs (dist-tags such as `beta`, branch names, blank)
     * are not pins. Moving off a pin is a manual reinstall from the new ref.
     */
    fun isPinned(origin: PluginOrigin): Boolean =
        origin.kind in updatableKinds &&
            (exactVersion.matches(origin.ref.trim()) || commitSha.matches(origin.ref.trim()))

    /** Enabled globally, or switched on for at least one project. */
    private fun enabledSomewhere(record: InstalledPlugin): Boolean =
        record.enabled || record.projectOverrides.values.any { it }

    /**
     * Whether this plugin may ever update by itself, ignoring the interval
     * gate: its own toggle is on and explicitly confirmed (new installs
     * default it off; a legacy default-on record without an opt-in stamp
     * is quarantined until confirmed), it is
     * enabled somewhere, its source can be resolved, and it is not pinned
     * to an exact version. A disabled plugin's code is not refreshed in
     * the background; re-enabling it makes it eligible again.
     */
    fun willAutoUpdate(record: InstalledPlugin): Boolean =
        record.autoUpdate && record.autoUpdateOptInAt > 0 && enabledSomewhere(record) &&
            record.origin.kind in updatableKinds && !isPinned(record.origin)

    /**
     * A plugin updates by itself when [willAutoUpdate] holds, whatever its
     * scope (global or project). [force] skips the interval gate for an
     * explicit "update all" from the UI, but never overrides the
     * per-plugin toggle, the enabled state, or an exact-version pin.
     */
    fun eligible(record: InstalledPlugin, now: Long, every: Long, force: Boolean = false): Boolean =
        willAutoUpdate(record) && (force || now - record.checkedAt > every)

    fun due(records: List<InstalledPlugin>, now: Long, every: Long, force: Boolean = false): List<InstalledPlugin> =
        records.filter { eligible(it, now, every, force) }

    /** When the next automatic attempt is due; 0 when it may run now or never runs by itself. */
    fun nextAttemptAt(record: InstalledPlugin, now: Long, every: Long): Long =
        if (!willAutoUpdate(record)) 0
        else (record.checkedAt + every).takeIf { it > now } ?: 0

    /**
     * Revision identity. Exact values match, and a hex short revision
     * (7+ chars) matches the full revision it prefixes, because some
     * records store only the short form while checks resolve the full SHA.
     */
    fun sameRevision(installed: String, remote: String): Boolean {
        val a = installed.trim().lowercase(); val b = remote.trim().lowercase()
        if (a.isBlank() || b.isBlank()) return false
        if (a == b) return true
        val (short, full) = if (a.length < b.length) a to b else b to a
        return short.length >= 7 && short.all { it.isDigit() || it in 'a'..'f' } &&
            full.all { it.isDigit() || it in 'a'..'f' } && full.startsWith(short)
    }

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
        lines += "Next check" to when {
            !record.autoUpdate -> "automatic update off"
            record.autoUpdateUnconfirmed -> "automatic update paused — confirm in Plugins"
            record.origin.kind !in updatableKinds -> "manual only"
            isPinned(record.origin) -> "pinned to ${record.origin.ref.trim()} (automatic update skipped)"
            !enabledSomewhere(record) -> "plugin disabled"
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

    /**
     * Plugins the catalog already proved have an update and that may update
     * by themselves: opening the manager updates these promptly instead of
     * waiting out the interval gate. Pinned and disabled plugins are left
     * alone even when the catalog lists a newer version.
     */
    fun promptUpdateIds(records: List<InstalledPlugin>, updateIds: Set<String>): Set<String> =
        records.filter { it.id in updateIds && willAutoUpdate(it) }
            .map { it.id }.toSet()

    /**
     * The origin an update should resolve: the origin as installed.
     * An exact-version pin (`rea-agents@7.1.0`, a `v7.1.0` tag, a commit
     * SHA) is never rewritten to npm `latest` or the default branch, by
     * automatic updates or by the manual Update button; resolving it
     * returns the pinned release, and moving off the pin is a manual
     * reinstall from the new ref. Dist-tags such as `beta` and branch
     * names already move and resolve to their current target.
     */
    fun updateOrigin(origin: PluginOrigin): PluginOrigin = origin

    /**
     * Whether [new] is the same update source the user confirmed automatic
     * updates for in [old]: same kind, package/repository and subfolder,
     * and the same moving ref. A catalog or marketplace update can replace
     * a record from a different repository, or move it off an exact-version
     * pin onto a moving ref; the opt-in stamp must not carry across that,
     * or the new source would update itself without ever being confirmed
     * (the record lands back in the unconfirmed quarantine instead).
     * Landing on a pin keeps the stamp: a pinned origin never auto-updates,
     * and moving off that pin later is itself a source change. Marketplace
     * entry metadata is ignored; the repository identity governs the code.
     */
    fun sameAutoUpdateSource(old: PluginOrigin, new: PluginOrigin): Boolean {
        if (old.kind != new.kind) return false
        fun target(origin: PluginOrigin): String {
            var text = origin.target.trim()
            if (text.startsWith("git@")) text = "https://" + text.removePrefix("git@").replaceFirst(':', '/')
            text = text.removeSuffix("/").removeSuffix(".git").removeSuffix("/")
            return if (origin.kind in setOf("github", "npm")) text.lowercase() else text
        }
        if (target(old) != target(new)) return false
        fun folder(origin: PluginOrigin) = origin.subdirectory.trim().trim('/').removePrefix("./").let { if (it == ".") "" else it }
        if (folder(old) != folder(new)) return false
        val oldRef = old.ref.trim(); val newRef = new.ref.trim()
        if (oldRef == newRef || isPinned(new)) return true
        // Legacy records can carry a blank ref for the default branch or
        // npm latest; resolving fills that name in, which is not a change.
        val defaults = setOf("", "latest", "main", "master")
        return oldRef in defaults && newRef in defaults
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
            .getOrElse { e ->
                // Only a systemic network failure may retry; a config or
                // programming error would fail identically on every retry.
                return if (e is java.io.IOException && runAttemptCount < 2) Result.retry()
                else Result.failure()
            }
        if (result.failures.isNotEmpty()) {
            notifyFailure(applicationContext, result.failures)
            // No WorkManager retry: per-plugin failures already stamped
            // checkedAt, so a retry pass would check nothing (and a 404,
            // rate limit, or integrity failure cannot pass minutes later
            // anyway). The hourly interval is the retry.
            return Result.success()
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
