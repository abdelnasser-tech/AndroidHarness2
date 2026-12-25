package com.androidharness.app.ui.settings

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.androidharness.app.AgentService

/**
 * Honest readback of the OG running notification (channel agent_runs,
 * id 9101). Diagnostics only: this never posts, cancels, rotates ids,
 * or touches the channel. Android exposes no public snooze-until field
 * to the posting app, so a posted-but-absent 9101 is reported as most
 * likely snoozed, never with an invented expiry.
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
) {
    val diagnostic: NotificationDiagnostic get() = classifyNotification(this)
    val detail: String get() = buildString {
        appendLine("App notifications allowed: ${if (appAllowed) "yes" else "no"}")
        appendLine("agent_runs importance: ${channelImportance?.toString() ?: "channel missing"}" +
            if (userSetImportance) " (user-set)" else "")
        appendLine("Running notification (9101) in Android active list: ${if (runningVisible) "yes" else "no"}")
        appendLine("Foreground service running: ${if (serviceRunning) "yes" else "no"}")
        append("Live updates allowed: ${canPostPromoted?.let { if (it) "yes" else "no" } ?: "unsupported"}")
        if (diagnostic == NotificationDiagnostic.POSTED_NOT_VISIBLE) {
            append("\nPosted but not in Android's active list, most likely snoozed. " +
                "Open notification settings and check snoozed notifications for AndroidHarness 2.")
        }
    }
}

fun classifyNotification(s: NotificationSnapshot): NotificationDiagnostic = when {
    !s.appAllowed -> NotificationDiagnostic.APP_BLOCKED
    s.channelImportance == null -> NotificationDiagnostic.CHANNEL_MISSING
    s.channelImportance == NotificationManager.IMPORTANCE_NONE ->
        NotificationDiagnostic.CHANNEL_BLOCKED
    s.runningVisible -> NotificationDiagnostic.VISIBLE
    s.serviceRunning -> NotificationDiagnostic.POSTED_NOT_VISIBLE
    else -> NotificationDiagnostic.NOT_RUNNING
}

fun notificationSnapshot(context: Context): NotificationSnapshot = runCatching {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = manager?.getNotificationChannel(AgentService.CHANNEL_ID)
    val visible = manager?.activeNotifications?.any {
        it.id == AgentService.NOTIFICATION_ID && it.packageName == context.packageName
    } == true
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
            runCatching { manager?.canPostPromotedNotifications() }.getOrNull() else null,
    )
}.getOrDefault(NotificationSnapshot(false, null, false, false, false, null))
