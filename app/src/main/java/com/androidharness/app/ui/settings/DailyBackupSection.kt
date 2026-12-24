package com.androidharness.app.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.BackupNotificationContentBuilder
import com.androidharness.app.data.DailyBackupDiagnostics
import com.androidharness.app.data.DailyBackupMigration
import com.androidharness.app.data.DailyBackupSchedule
import com.androidharness.app.data.EncryptedBackupStream
import java.text.DateFormat
import java.util.Date

/**
 * Daily automatic backup of everything, issue #154. See DailyBackupManager.
 * The only choice is how many backups to keep; it runs daily at about 2 AM
 * and always includes everything (see R.string.daily_backup_desc).
 */
@Composable
internal fun DailyBackupSection(container: AppContainer) {
    val context = LocalContext.current
    val settings by container.dailyBackup.settings.collectAsState()
    var keepText by remember(settings.keep) { mutableStateOf(settings.keep.toString()) }
    val keepValue = keepText.toIntOrNull()
    val keepValid = keepValue != null && keepValue in 1..365
    var encryptPassword by remember { mutableStateOf("") }
    var encryptConfirm by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(container.dailyBackup.hasEncryptionPassword()) }
    var passwordError by remember { mutableStateOf(false) }
    var notificationsAllowed by remember {
        mutableStateOf(
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED),
        )
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationsAllowed = granted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
    fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            notificationsAllowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }

    var folderGrantFailed by remember { mutableStateOf(false) }
    var backupClickError by remember { mutableStateOf<String?>(null) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            // Only store the folder when the grant actually persisted.
            // Storing a URI without a grant is how the nightly run dies.
            val granted = runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.isSuccess
            folderGrantFailed = !granted
            if (granted) {
                container.dailyBackup.update { it.copy(folderUri = uri.toString(), repairNeeded = false, retryDue = it.retryDue || it.lastFailureAt > it.lastSuccessAt) }
            }
        }
    }

    /** Commits the keep count only when it is a valid 1..365 value. Never clamps. */
    fun commitKeep(): Boolean {
        val keep = keepText.toIntOrNull()
        if (keep == null || keep !in 1..365) return false
        if (keep != settings.keep) container.dailyBackup.update { it.copy(keep = keep) }
        return true
    }

    SettingsPanel(Modifier.fillMaxWidth().settingsAnchor(R.string.daily_backup_title)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.daily_backup_title), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.daily_backup_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.daily_backup_enable), Modifier.padding(top = 12.dp))
                Switch(
                    checked = settings.enabled,
                    onCheckedChange = { on ->
                        container.dailyBackup.update { it.copy(enabled = on) }
                    },
                )
            }
            OutlinedTextField(
                keepText,
                { input ->
                    keepText = input.filter(Char::isDigit)
                    // Commit on every valid change; an invalid value stays
                    // uncommitted and shows the error below instead of clamping.
                    val keep = keepText.toIntOrNull()
                    if (keep != null && keep in 1..365 && keep != settings.keep) {
                        container.dailyBackup.update { it.copy(keep = keep) }
                    }
                },
                label = { Text(stringResource(R.string.daily_backup_keep)) },
                singleLine = true,
                isError = !keepValid,
                supportingText = if (keepValid) null else ({
                    Text(stringResource(R.string.daily_backup_keep_error))
                }),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(220.dp),
            )
            Text(
                if (settings.folderUri == null) stringResource(R.string.daily_backup_default_folder)
                else stringResource(R.string.daily_backup_custom_folder),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { folderPicker.launch(null) }) {
                    Text(stringResource(R.string.daily_backup_choose_folder))
                }
                if (settings.folderUri != null) {
                    OutlinedButton(onClick = {
                        container.dailyBackup.update { it.copy(folderUri = null, repairNeeded = false, retryDue = it.retryDue || it.lastFailureAt > it.lastSuccessAt) }
                    }) { Text(stringResource(R.string.daily_backup_use_default)) }
                }
            }
            if (folderGrantFailed) {
                Text(
                    "Could not keep access to that folder. Choose it again and allow access.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (settings.repairNeeded) {
                Text(
                    "Backup destination needs repair. Android denied access, or the folder grant is stale. Choose the folder again to grant access, or use Downloads, then retry.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            settings.safetyCopyName?.let { safety ->
                Text(
                    "Safety copy kept inside the app: $safety. It is not in the backup destination yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.daily_backup_notify), Modifier.padding(top = 12.dp))
                    Text(
                        stringResource(R.string.daily_backup_notify_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (settings.notify && !notificationsAllowed) {
                        Text(
                            stringResource(R.string.daily_backup_notify_permission),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Switch(
                    checked = settings.notify,
                    onCheckedChange = { on ->
                        container.dailyBackup.update { it.copy(notify = on) }
                        if (on) requestNotificationsIfNeeded()
                    },
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.daily_backup_encrypt), Modifier.padding(top = 12.dp))
                Switch(
                    checked = settings.encrypt,
                    onCheckedChange = { on -> container.dailyBackup.update { it.copy(encrypt = on) } },
                )
            }
            if (settings.encrypt) {
                Text(
                    stringResource(R.string.daily_backup_encrypt_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(
                        if (hasPassword) R.string.daily_backup_encrypt_saved
                        else R.string.daily_backup_encrypt_missing,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    encryptPassword,
                    { if (it.length <= EncryptedBackupStream.MAX_PASSWORD_LENGTH) encryptPassword = it },
                    label = {
                        Text(stringResource(R.string.daily_backup_encrypt_password,
                            EncryptedBackupStream.MIN_PASSWORD_LENGTH.toString()))
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    encryptConfirm,
                    { if (it.length <= EncryptedBackupStream.MAX_PASSWORD_LENGTH) encryptConfirm = it },
                    label = { Text(stringResource(R.string.daily_backup_encrypt_confirm)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (passwordError) {
                    Text(stringResource(R.string.daily_backup_encrypt_mismatch),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        if (encryptPassword.length >= EncryptedBackupStream.MIN_PASSWORD_LENGTH &&
                            encryptPassword == encryptConfirm
                        ) {
                            val chars = encryptPassword.toCharArray()
                            try {
                                container.dailyBackup.setEncryptionPassword(chars)
                                hasPassword = true
                                passwordError = false
                            } finally {
                                chars.fill('\u0000')
                            }
                            encryptPassword = ""
                            encryptConfirm = ""
                        } else {
                            passwordError = true
                        }
                    }) { Text(stringResource(R.string.daily_backup_encrypt_set)) }
                    if (hasPassword) {
                        OutlinedButton(onClick = {
                            container.dailyBackup.setEncryptionPassword(null)
                            hasPassword = false
                        }) { Text(stringResource(R.string.daily_backup_encrypt_clear)) }
                    }
                }
            }
            val backupRunning = settings.runState in setOf("queued", "running") &&
                !DailyBackupMigration.isStuck(settings, System.currentTimeMillis())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !backupRunning,
                    onClick = {
                        // Validate first: an invalid keep count blocks the backup and
                        // the error under the field explains why. Any other
                        // failure is shown here, never swallowed.
                        backupClickError = null
                        try {
                            if (commitKeep()) {
                                if (settings.notify) requestNotificationsIfNeeded()
                                container.dailyBackup.backupNow()
                            } else {
                                backupClickError = "Fix the keep-last count above, then tap Backup now again."
                            }
                        } catch (e: Exception) {
                            backupClickError = "Backup now could not start: ${e.message ?: e.javaClass.simpleName}"
                        }
                    },
                ) {
                    if (backupRunning) {
                        CircularProgressIndicator(Modifier.width(16.dp), strokeWidth = 2.dp)
                        Text("  Running: ${settings.runPhase ?: settings.runState}")
                    } else {
                        Text(
                            if (settings.repairNeeded || settings.retryDue) "Retry now"
                            else stringResource(R.string.daily_backup_now),
                        )
                    }
                }
                OutlinedButton(onClick = {
                    val diagnostics = DailyBackupDiagnostics.build(
                        settings,
                        Build.VERSION.SDK_INT,
                        if (settings.retryDue) System.currentTimeMillis() else if (settings.enabled) DailyBackupSchedule.nextMidnightMillis() else 0,
                    )
                    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(
                        android.content.ClipData.newPlainText("Daily backup diagnostics", diagnostics),
                    )
                    android.widget.Toast.makeText(
                        context, "Backup diagnostics copied", android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }) { Text("Copy diagnostics") }
            }
            backupClickError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            if (settings.runState != "idle") {
                Text(
                    "Backup state: ${settings.runState}" +
                        (settings.runPhase?.let { " ($it)" } ?: "") +
                        (settings.enqueueState?.let { ", $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (settings.lastSuccessAt > 0) {
                Text(
                    stringResource(
                        R.string.daily_backup_last_success,
                        DateFormat.getDateTimeInstance().format(Date(settings.lastSuccessAt)),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (settings.lastSuccessAt > 0) {
                Text(
                    settings.lastFileName?.let { file ->
                        "Last file: $file (${BackupNotificationContentBuilder.formatSize(settings.lastSizeBytes)})" +
                            (settings.lastSha256?.let { ", SHA-256 ${it.take(12)}..." } ?: ", SHA-256 unknown")
                    } ?: "Last file: unknown (not recorded by the older build and not provable from the destination listing)",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            settings.lastDestination?.let { destination ->
                Text(
                    "Destination: $destination",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (settings.retryDue) {
                Text(
                    "Retry due: now (the failed backup does not wait for the next midnight run)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (settings.enabled) {
                Text(
                    "Next run: about " + DateFormat.getDateTimeInstance()
                        .format(Date(DailyBackupSchedule.nextMidnightMillis())),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            settings.lastStatus?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
