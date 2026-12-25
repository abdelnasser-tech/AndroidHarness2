package com.androidharness.app.ui.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.core.CopyText

internal fun copyToClipboard(context: Context, label: String, text: String) {
    if (text.isEmpty()) return
    if (CopyText.needsFile(text)) {
        // Never truncate silently. The full text shares as a file instead.
        Toast.makeText(context, R.string.copy_too_large_shared_file, Toast.LENGTH_LONG).show()
        shareTextFile(context, label, text)
        return
    }
    runCatching {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}

/** Full text as a shared file, for payloads past the clipboard binder cap. */
internal fun shareTextFile(context: Context, title: String, text: String) {
    if (text.isEmpty()) return
    runCatching {
        val directory = File(context.cacheDir, "shared").apply { mkdirs() }
        directory.listFiles()?.filter { it.name.startsWith("harness-copy-") }?.forEach { it.delete() }
        val extension = if (text.trimStart().startsWith("<")) "xml" else "txt"
        val file = File(directory, "harness-copy-${System.currentTimeMillis()}.$extension")
        file.writeText(text)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = if (extension == "xml") "text/xml" else "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal fun shareText(context: Context, title: String, text: String) {
    if (text.isEmpty()) return
    if (CopyText.needsFile(text)) { shareTextFile(context, title, text); return }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal fun copyPreviewViewport(cap: Dp, line: Dp): Dp {
    val limit = minOf(cap, 520.dp)
    if (limit <= 4.dp + line) return limit
    val lines = ((limit - 4.dp) / line).toInt()
    return 4.dp + line * lines
}

internal data class CopyOption(val labelRes: Int, val share: Boolean = false, val text: () -> String)

@Composable
internal fun CopyOptionsMenuItems(options: List<CopyOption>, title: String, onDone: () -> Unit) {
    val context = LocalContext.current
    options.forEach { option ->
        ExpressiveDropdownMenuItem(
            text = { Text(context.getString(option.labelRes)) },
            onClick = {
                onDone()
                val text = option.text()
                if (option.share) shareText(context, title, text)
                else copyToClipboard(context, title, text)
            },
        )
    }
}

internal fun plainMarkdownShareOptions(plain: () -> String, markdown: () -> String, role: String = "assistant"): List<CopyOption> = listOf(
    CopyOption(R.string.copy_plain_text, text = plain),
    CopyOption(R.string.copy_markdown, text = markdown),
    CopyOption(R.string.copy_xml_source, text = { CopyText.xmlSource(role, markdown()) }),
    CopyOption(R.string.copy_share, share = true, text = markdown),
)

/**
 * Operit-style Copy Message sheet, clean-room behavior: scope chips, format
 * chips, scrollable selectable preview of the exact clipboard text, Copy at
 * bottom right. [payload] builds the full untruncated text for a scope and
 * format, preview and copy both use the same capped string.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CopyMessageSheet(
    payload: (CopyText.Scope, CopyText.Format) -> String,
    onDismiss: () -> Unit,
    initialScope: CopyText.Scope = CopyText.Scope.WHOLE_TURN,
    initialFormat: CopyText.Format = CopyText.Format.MARKDOWN,
) {
    val context = LocalContext.current
    var scope by remember { mutableStateOf(initialScope) }
    var format by remember { mutableStateOf(initialFormat) }
    val full = remember(scope, format) { payload(scope, format) }
    val exact = remember(full) { CopyText.clipboard(full) }
    com.androidharness.app.ui.theme.HarnessGlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        // Bound the sheet to the window and let the preview flex, so the
        // counts and Share / Copy / Share file buttons stay pinned and
        // visible instead of being pushed off the bottom on tall content
        // or large fonts (on device, Whole turn XML at 973,071 chars hid
        // the buttons below the truncated-preview note).
        val maxSheetHeight = (LocalConfiguration.current.screenHeightDp * 0.92f).dp
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                context.getString(R.string.copy_message),
                style = MaterialTheme.typography.titleLarge,
            )
            Text("Scope", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOfNotNull(
                    CopyText.Scope.WHOLE_TURN to R.string.copy_whole_turn,
                    CopyText.Scope.ALL_ASSISTANT to R.string.copy_all_assistant,
                    if (format == CopyText.Format.XML)
                        CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS to R.string.copy_thoughts_activity_tools else null,
                    CopyText.Scope.USER_ASSISTANT to R.string.copy_user_assistant,
                    CopyText.Scope.MESSAGE to R.string.copy_this_message,
                    CopyText.Scope.ONLY_FAILS to R.string.copy_only_fails,
                ).forEach { (value, label) ->
                    FilterChip(
                        selected = scope == value,
                        onClick = { scope = value },
                        label = { Text(context.getString(label)) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (scope == value) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                        ),
                    )
                }
            }
            Text("Format", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    CopyText.Format.PLAIN to R.string.copy_format_plain,
                    CopyText.Format.MARKDOWN to R.string.copy_format_markdown,
                    CopyText.Format.XML to R.string.copy_format_xml,
                ).forEach { (value, label) ->
                    FilterChip(
                        selected = format == value,
                        onClick = {
                            format = value
                            if (value != CopyText.Format.XML &&
                                scope == CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS) {
                                scope = CopyText.Scope.WHOLE_TURN
                            }
                        },
                        label = { Text(context.getString(label)) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (format == value) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                        ),
                    )
                }
            }
            SelectionContainer(modifier = Modifier.weight(1f, fill = false)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val lineDp = with(LocalDensity.current) {
                        MaterialTheme.typography.bodyMedium.lineHeight.toDp()
                    }
                    val viewport = copyPreviewViewport(maxHeight, lineDp)
                    Text(
                        exact.ifBlank {
                            context.getString(
                                if (scope == CopyText.Scope.ONLY_FAILS) R.string.copy_no_fails
                                else R.string.copy_nothing)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = minOf(120.dp, viewport), max = viewport)
                            .verticalScroll(remember(scope, format) { ScrollState(0) })
                            .padding(top = 4.dp, bottom = 16.dp),
                    )
                }
            }
            Text(
                context.getString(R.string.copy_char_count, full.length.toString()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (full.length > exact.length) {
                Text(
                    context.getString(R.string.copy_truncated_note, exact.length.toString(), full.length.toString()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        shareText(context, context.getString(R.string.copy_whole_turn), full)
                        onDismiss()
                    },
                    enabled = full.isNotBlank(),
                ) { Text(context.getString(R.string.copy_share)) }
                Button(enabled = full.isNotBlank(), onClick = {
                    if (CopyText.needsFile(full)) {
                        shareTextFile(context, context.getString(R.string.copy_message), full)
                    } else {
                        copyToClipboard(context, context.getString(R.string.copy_message), full)
                    }
                    onDismiss()
                }) {
                    Text(context.getString(
                        if (CopyText.needsFile(full)) R.string.copy_share_file else R.string.ui_copy))
                }
            }
        }
    }
}
