package com.androidharness.app.ui.settings

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.androidharness.app.R
import com.androidharness.app.data.MassImportMode
import com.androidharness.app.data.MassPreview
import com.androidharness.app.data.MassResult
import com.androidharness.app.ui.common.OutlinedButton
import com.androidharness.app.ui.common.TextButton
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared mass export/import block for Skills, Memory and Worldbook pages.
 * Export all or the current selection to a file or the share sheet; import
 * from a file or pasted JSON, always with a conflict preview and a
 * merge / replace / skip-duplicates choice. [onBackup] writes the
 * pre-import backup of the current store before [onApply] runs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MassTransferSection(
    fileName: String,
    selectedCount: Int,
    onExportAll: suspend () -> String,
    onExportSelected: suspend () -> String,
    onPreview: suspend (String) -> MassPreview,
    onBackup: suspend () -> String,
    onApply: suspend (String, MassImportMode) -> MassResult,
    onChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingText by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<MassPreview?>(null) }
    var mode by remember { mutableStateOf(MassImportMode.MERGE) }
    var pasting by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var exportText by remember { mutableStateOf<String?>(null) }

    fun fail(e: Exception) { error = e.message?.take(200) ?: e.javaClass.simpleName }

    val createFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val text = exportText
        exportText = null
        if (uri == null || text == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                        ?: error("Could not open file")
                }
                status = context.getString(R.string.mass_exported); error = null
            } catch (e: Exception) { fail(e) }
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                        ?: error("Could not read file")
                }
                preview = onPreview(text)
                pendingText = text
                error = null
            } catch (e: Exception) { fail(e) }
        }
    }

    fun export(selected: Boolean, share: Boolean) {
        scope.launch {
            try {
                val text = if (selected) onExportSelected() else onExportAll()
                if (share) {
                    val file = withContext(Dispatchers.IO) {
                        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
                        File(dir, fileName).apply { writeText(text) }
                    }
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", file)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, fileName))
                } else {
                    exportText = text
                    createFile.launch(fileName)
                }
                error = null
            } catch (e: Exception) { fail(e) }
        }
    }

    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.mass_transfer_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mass_backup_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { export(selected = false, share = false) }) {
                    Text(stringResource(R.string.mass_export_all))
                }
                OutlinedButton(enabled = selectedCount > 0,
                    onClick = { export(selected = true, share = false) }) {
                    Text(stringResource(R.string.mass_export_selected, selectedCount))
                }
                OutlinedButton(onClick = { export(selected = selectedCount > 0, share = true) }) {
                    Text(stringResource(R.string.mass_share))
                }
                OutlinedButton(onClick = { openFile.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                    Text(stringResource(R.string.mass_import_file))
                }
                OutlinedButton(onClick = { pasting = true }) {
                    Text(stringResource(R.string.mass_import_paste))
                }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error) }
        }
    }

    if (pasting) {
        AlertDialog(
            onDismissRequest = { pasting = false },
            title = { Text(stringResource(R.string.mass_import_paste)) },
            text = {
                OutlinedTextField(value = pasteText, onValueChange = { pasteText = it },
                    label = { Text(stringResource(R.string.mass_paste_hint)) },
                    modifier = Modifier.fillMaxWidth(), minLines = 6, maxLines = 12)
            },
            confirmButton = {
                TextButton(enabled = pasteText.isNotBlank(), onClick = {
                    val text = pasteText
                    pasting = false; pasteText = ""
                    scope.launch {
                        try { preview = onPreview(text); pendingText = text; error = null }
                        catch (e: Exception) { fail(e) }
                    }
                }) { Text(stringResource(R.string.settings_action_import)) }
            },
            dismissButton = { TextButton(onClick = { pasting = false }) {
                Text(stringResource(R.string.settings_action_cancel)) } },
        )
    }

    val currentPreview = preview
    val currentText = pendingText
    if (currentPreview != null && currentText != null) {
        AlertDialog(
            onDismissRequest = { preview = null; pendingText = null },
            title = { Text(stringResource(R.string.mass_preview_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.mass_preview_counts,
                        currentPreview.total, currentPreview.newCount, currentPreview.conflictCount,
                        currentPreview.duplicateCount, currentPreview.invalidCount))
                    if (currentPreview.note.isNotBlank()) Text(currentPreview.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (currentPreview.conflicts.isNotEmpty()) Text(
                        currentPreview.conflicts.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall)
                    listOf(
                        MassImportMode.MERGE to R.string.mass_mode_merge,
                        MassImportMode.REPLACE to R.string.mass_mode_replace,
                        MassImportMode.SKIP_DUPLICATES to R.string.mass_mode_skip,
                    ).forEach { (value, label) ->
                        androidx.compose.foundation.layout.Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = mode == value, onClick = { mode = value })
                            Text(stringResource(label))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val text = currentText
                    val chosen = mode
                    preview = null; pendingText = null
                    scope.launch {
                        try {
                            val backup = onBackup()
                            val result = onApply(text, chosen)
                            status = context.getString(R.string.mass_done, result.imported, result.skipped) +
                                listOf(backup, result.backup).filter { it.isNotBlank() }
                                    .joinToString("") { "\nBackup: $it" }
                            error = null
                            onChanged()
                        } catch (e: Exception) { fail(e) }
                    }
                }) { Text(stringResource(R.string.mass_apply)) }
            },
            dismissButton = { TextButton(onClick = { preview = null; pendingText = null }) {
                Text(stringResource(R.string.settings_action_cancel)) } },
        )
    }
}
