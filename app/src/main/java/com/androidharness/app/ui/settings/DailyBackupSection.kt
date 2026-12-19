package com.androidharness.app.ui.settings

import android.content.Intent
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import java.text.DateFormat
import java.util.Date

/** Daily automatic chat backups, issue #154. See DailyBackupManager. */
@Composable
internal fun DailyBackupSection(container: AppContainer) {
    val context = LocalContext.current
    val settings by container.dailyBackup.settings.collectAsState()
    var hourText by remember(settings.hour) { mutableStateOf(settings.hour.toString()) }
    var minuteText by remember(settings.minute) { mutableStateOf(settings.minute.toString().padStart(2, '0')) }
    var keepText by remember(settings.keep) { mutableStateOf(settings.keep.toString()) }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            container.dailyBackup.update { it.copy(folderUri = uri.toString()) }
        }
    }

    fun commitNumbers() {
        val hour = hourText.toIntOrNull()?.coerceIn(0, 23) ?: settings.hour
        val minute = minuteText.toIntOrNull()?.coerceIn(0, 59) ?: settings.minute
        val keep = keepText.toIntOrNull()?.coerceIn(1, 365) ?: settings.keep
        container.dailyBackup.update { it.copy(hour = hour, minute = minute, keep = keep) }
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
                        commitNumbers()
                        container.dailyBackup.update { it.copy(enabled = on) }
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    hourText, { hourText = it.filter(Char::isDigit).take(2) },
                    label = { Text(stringResource(R.string.daily_backup_hour)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(96.dp),
                )
                OutlinedTextField(
                    minuteText, { minuteText = it.filter(Char::isDigit).take(2) },
                    label = { Text(stringResource(R.string.daily_backup_minute)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(96.dp),
                )
                OutlinedTextField(
                    keepText, { keepText = it.filter(Char::isDigit).take(3) },
                    label = { Text(stringResource(R.string.daily_backup_keep)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(96.dp),
                )
            }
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
                        container.dailyBackup.update { it.copy(folderUri = null) }
                    }) { Text(stringResource(R.string.daily_backup_use_default)) }
                }
            }
            Row {
                Checkbox(settings.includeMemories, { on ->
                    container.dailyBackup.update { it.copy(includeMemories = on) }
                })
                Text(stringResource(R.string.daily_backup_memories), Modifier.padding(top = 12.dp))
            }
            Row {
                Checkbox(settings.includeSnippets, { on ->
                    container.dailyBackup.update { it.copy(includeSnippets = on) }
                })
                Text(stringResource(R.string.daily_backup_snippets), Modifier.padding(top = 12.dp))
            }
            Row {
                Checkbox(settings.includeImages, { on ->
                    container.dailyBackup.update { it.copy(includeImages = on) }
                })
                Text(stringResource(R.string.daily_backup_images), Modifier.padding(top = 12.dp))
            }
            Row {
                Checkbox(settings.notify, { on ->
                    container.dailyBackup.update { it.copy(notify = on) }
                })
                Text(stringResource(R.string.daily_backup_notify), Modifier.padding(top = 12.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    commitNumbers()
                    container.dailyBackup.backupNow()
                }) { Text(stringResource(R.string.daily_backup_now)) }
                OutlinedButton(onClick = { commitNumbers() }) {
                    Text(stringResource(R.string.daily_backup_save_schedule))
                }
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
            settings.lastStatus?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
