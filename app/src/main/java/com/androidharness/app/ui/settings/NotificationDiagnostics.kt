package com.androidharness.app.ui.settings

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import com.androidharness.app.AgentService

/**
 * Honest readback of the OG running notification (channel agent_runs,
 * id 9101). Diagnostics only: this never posts, cancels, snoozes,
 * rotates ids, or touches the channel/group/form of the notification.
 * Android exposes no public snooze-until field to the posting app, so a
 * posted-but-absent 9101 is reported as most likely snoozed, never with
 * an invented expiry.
 *
 * Battery-optimization exemption and background restriction are read
 * back alongside because they decide whether background runs survive,
 * but neither one hides a posted notification, so they never change
 * the notification classification; they only add detail lines (and
 * advice when they are actually restricting the app). A failed core
 * read is [NotificationDiagnostic.UNAVAILABLE], never a fabricated
 * "app blocked".
 */
enum class NotificationDiagnostic {
    VISIBLE, POSTED_NOT_VISIBLE, CHANNEL_BLOCKED, APP_BLOCKED,
    CHANNEL_MISSING, NOT_RUNNING, UNAVAILABLE,
}

data class NotificationSnapshot(
    val appAllowed: Boolean,
    val channelImportance: Int?,
    val userSetImportance: Boolean,
    val runningVisible: Boolean,
    val serviceRunning: Boolean,
    val canPostPromoted: Boolean?,
    /** PowerManager.isIgnoringBatteryOptimizations; null = unknown. */
    val batteryOptimizationExempt: Boolean? = null,
    /** ActivityManager.isBackgroundRestricted (API 28+); null = unknown. */
    val backgroundRestricted: Boolean? = null,
    /** True when the core notification read failed; other fields are defaults. */
    val readFailed: Boolean = false,
) {
    val diagnostic: NotificationDiagnostic get() = classifyNotification(this)

    /** Whitelisted one-line summary for the copied/shared report. */
    val reportSummary: String get() = "${diagnostic.name} " +
        "appAllowed=$appAllowed channelImportance=${channelImportance ?: "missing"} " +
        "userSetImportance=$userSetImportance runningVisible=$runningVisible " +
        "serviceRunning=$serviceRunning shadeVisibility=${com.androidharness.app.RuntimeNotifier.shadeVisibility.value.let {
            "result=${it.lastResult} startError=${it.lastStartError ?: "none"}"
        }} " +
        "batteryOptimizationExempt=${batteryOptimizationExempt ?: "unknown"} " +
        "backgroundRestricted=${backgroundRestricted ?: "unknown"}"

    val detail: String get() = buildString {
        fun yesNo(value: Boolean) = if (value) "yes" else "no"
        if (readFailed) {
            appendLine("Notification state could not be read from Android. " +
                "Refresh to retry; this does not mean notifications are blocked.")
        } else {
            appendLine("App notifications allowed: ${yesNo(appAllowed)}")
            appendLine("agent_runs importance: ${channelImportance?.toString() ?: "channel missing"}" +
                if (userSetImportance) " (user-set)" else "")
            appendLine("Running notification (9101) in Android active list: ${yesNo(runningVisible)}")
            appendLine("Foreground service running: ${yesNo(serviceRunning)}")
            val visibility = com.androidharness.app.RuntimeNotifier.shadeVisibility.value
            appendLine("Shade visibility check: last result: ${visibility.lastResult}")
            visibility.lastStartError?.let { appendLine("Last foreground-service start error: $it") }
        }
        appendLine("Battery optimization: " + when (batteryOptimizationExempt) {
            true -> "exempt"
            false -> "optimized (not exempt)"
            null -> "unknown"
        })
        appendLine("Background restriction: " + when (backgroundRestricted) {
            true -> "restricted"
            false -> "not restricted"
            null -> "unknown"
        })
        append("Live updates allowed: ${canPostPromoted?.let { yesNo(it) } ?: "unsupported"}")
        if (diagnostic == NotificationDiagnostic.POSTED_NOT_VISIBLE) {
            append("\nPosted but not in Android's active list, most likely snoozed. " +
                "Open notification settings and check snoozed notifications for AndroidHarness 2. " +
                "Never suggest or run re-snoozing notification 9101 to silence spam; " +
                "Option A BigText-only is already implemented since 4.1-104; if spam returns, report it and stop.")
        }
        if (backgroundRestricted == true) {
            append("\nBackground restriction is on: Android can block background " +
                "starts and defer work, so runs may not resume. Turn it off in " +
                "Android App info battery/background usage settings.")
        }
        if (batteryOptimizationExempt == false) {
            append("\nBattery optimization is on: Doze and app standby can defer " +
                "background work on long screen-off runs. Exempt AndroidHarness 2 " +
                "in Android battery settings if runs stall.")
        }
    }
}

fun classifyNotification(s: NotificationSnapshot): NotificationDiagnostic = when {
    s.readFailed -> NotificationDiagnostic.UNAVAILABLE
    !s.appAllowed -> NotificationDiagnostic.APP_BLOCKED
    s.channelImportance == null -> NotificationDiagnostic.CHANNEL_MISSING
    s.channelImportance == NotificationManager.IMPORTANCE_NONE ->
        NotificationDiagnostic.CHANNEL_BLOCKED
    s.runningVisible -> NotificationDiagnostic.VISIBLE
    s.serviceRunning -> NotificationDiagnostic.POSTED_NOT_VISIBLE
    else -> NotificationDiagnostic.NOT_RUNNING
}

fun notificationSnapshot(context: Context): NotificationSnapshot {
    // Read independently so a failing power/activity service reports
    // "unknown" for that line instead of sinking the whole snapshot,
    // and so the UNAVAILABLE fallback can still carry these two facts.
    val batteryOptimizationExempt = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrNull()
    val backgroundRestricted = if (Build.VERSION.SDK_INT >= 28) runCatching {
        context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
    }.getOrNull() else null
    return runCatching {
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: error("NotificationManager unavailable")
        val channel = manager.getNotificationChannel(AgentService.CHANNEL_ID)
        val visible = manager.activeNotifications.any {
            it.id == AgentService.NOTIFICATION_ID && it.packageName == context.packageName
        }
        @Suppress("DEPRECATION")
        val serviceRunning = visible || runCatching {
            context.getSystemService(ActivityManager::class.java)
                ?.getRunningServices(50)?.any {
                    it.service.className == AgentService::class.java.name
                } == true
        }.getOrDefault(false)
        NotificationSnapshot(
            appAllowed = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            channelImportance = channel?.importance,
            userSetImportance = if (Build.VERSION.SDK_INT >= 29)
                runCatching { channel?.hasUserSetImportance() == true }.getOrDefault(false) else false,
            runningVisible = visible,
            serviceRunning = serviceRunning,
            canPostPromoted = if (Build.VERSION.SDK_INT >= 36)
                runCatching { manager.canPostPromotedNotifications() }.getOrNull() else null,
            batteryOptimizationExempt = batteryOptimizationExempt,
            backgroundRestricted = backgroundRestricted,
        )
    }.getOrElse {
        NotificationSnapshot(false, null, false, false, false, null,
            batteryOptimizationExempt = batteryOptimizationExempt,
            backgroundRestricted = backgroundRestricted, readFailed = true)
    }
}
