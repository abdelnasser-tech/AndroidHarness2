package com.androidharness.app.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.androidharness.app.AppNotifications
import com.androidharness.app.MainActivity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class BackupNotificationKind { MANUAL, DAILY }

data class BackupNotificationContent(val title: String, val text: String, val bigText: String)

object BackupNotificationContentBuilder {
    fun build(
        kind: BackupNotificationKind,
        success: Boolean,
        destinationName: String?,
        sizeBytes: Long?,
        atMillis: Long,
        error: String? = null,
        lastSuccessAt: Long = 0,
        repairNeeded: Boolean = false,
        zone: ZoneId = ZoneId.systemDefault(),
    ): BackupNotificationContent {
        val label = if (kind == BackupNotificationKind.DAILY) "Daily backup" else "Manual backup"
        val title = "$label ${if (success) "complete" else "failed"}"
        val time = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US)
            .format(Instant.ofEpochMilli(atMillis).atZone(zone))
        val destination = destinationName?.takeIf { it.isNotBlank() } ?: "Backup destination"
        val size = sizeBytes?.takeIf { it >= 0 }?.let(::formatSize)
        return if (success) {
            val summary = listOfNotNull(destination, size, time).joinToString(" • ")
            BackupNotificationContent(
                title = title,
                text = summary,
                bigText = buildString {
                    append("Destination: ").append(destination)
                    if (size != null) append("\nSize: ").append(size)
                    append("\nCompleted: ").append(time)
                },
            )
        } else {
            val safeError = sanitizeError(error)
            val lastSuccess = if (lastSuccessAt > 0) {
                DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US)
                    .format(Instant.ofEpochMilli(lastSuccessAt).atZone(zone))
            } else "none recorded"
            BackupNotificationContent(
                title = title,
                text = "$safeError • $time",
                bigText = buildString {
                    append("Destination: ").append(destination)
                    append("\nFailed: ").append(time)
                    append("\n").append(safeError)
                    append("\nLast successful backup: ").append(lastSuccess)
                    if (repairNeeded) append("\nTap Repair destination to fix access, or Retry now.")
                },
            )
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1000) return "$bytes B"
        val units = listOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = "B"
        for (next in units) {
            value /= 1000.0
            unit = next
            if (value < 1000.0) break
        }
        return String.format(Locale.US, "%.1f %s", value, unit)
    }

    fun sanitizeError(error: String?): String {
        var text = error?.takeIf { it.isNotBlank() } ?: "Backup could not be completed."
        text = text.replace(Regex("""(?i)\b(password|passwd|api[_-]?key|token|secret|authorization)\s*[:=]\s*\S+"""), "$1=[redacted]")
        text = text.replace(Regex("""(?i)\bBearer\s+\S+"""), "Bearer [redacted]")
        text = text.replace(Regex("""content://\S+"""), "[destination]")
        text = text.replace(Regex("""file://\S+"""), "[destination]")
        text = text.replace(Regex("""(?:/[\w.@-]+){2,}"""), "[path]")
        text = text.replace(Regex("""https?://\S+"""), "[url]")
        return text.replace(Regex("""\s+"""), " ").trim().take(180)
    }
}

object BackupNotifications {
    const val EXTRA_SETTINGS_PAGE = "backup_settings_page"
    const val EXTRA_BACKUP_ACTION = "backup_action"
    private const val CHANNEL = "backups"
    private const val NOTIFICATION_ID = 0xBA11

    fun post(
        context: Context,
        kind: BackupNotificationKind,
        success: Boolean,
        destinationName: String?,
        sizeBytes: Long?,
        error: String? = null,
        lastSuccessAt: Long = 0,
        repairNeeded: Boolean = false,
        showRetry: Boolean = false,
        enabledSetting: Boolean = true,
        atMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!enabledSetting || !AppNotifications.enabled(context)) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Backups", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Manual and daily backup success or failure"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val content = BackupNotificationContentBuilder.build(kind, success, destinationName, sizeBytes, atMillis, error, lastSuccessAt, repairNeeded)
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_SETTINGS_PAGE, "backup")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun actionIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getActivity(
            context, requestCode,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_SETTINGS_PAGE, "backup")
                .putExtra(EXTRA_BACKUP_ACTION, action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(Notification.BigTextStyle().bigText(content.bigText))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setWhen(atMillis)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (!success) {
            if (repairNeeded) {
                builder.addAction(Notification.Action.Builder(null, "Repair destination", actionIntent("repair", NOTIFICATION_ID + 1)).build())
            }
            if (showRetry) builder.addAction(Notification.Action.Builder(null, "Retry now", actionIntent("retry", NOTIFICATION_ID + 2)).build())
        }
        val notification = builder.build()
        AppNotifications.post(context, NOTIFICATION_ID, notification)
        return true
    }

    fun destinationName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment
    }.getOrNull()

    fun sizeBytes(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }.getOrNull()
}
