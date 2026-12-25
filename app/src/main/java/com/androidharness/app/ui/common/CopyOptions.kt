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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.Surface
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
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

@Composable
private fun CopyGridChip(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        modifier = modifier.height(36.dp).clickable(onClick = onClick),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(label, fontSize = 13.sp, maxLines = 1, textAlign = TextAlign.Center,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface)
        }
    }
}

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
        // Preview owns vertical scrolling; sheet drag must not fight it.
        sheetGesturesEnabled = false,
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
                .height(maxSheetHeight)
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CopyGridChip(context.getString(R.string.copy_whole_turn), scope == CopyText.Scope.WHOLE_TURN, Modifier.weight(1f)) { scope = CopyText.Scope.WHOLE_TURN }
                CopyGridChip(context.getString(R.string.copy_all_assistant), scope == CopyText.Scope.ALL_ASSISTANT, Modifier.weight(1f)) { scope = CopyText.Scope.ALL_ASSISTANT }
            }
            if (format == CopyText.Format.XML) {
                CopyGridChip(context.getString(R.string.copy_thoughts_activity_tools), scope == CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS, Modifier.fillMaxWidth()) { scope = CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CopyGridChip(context.getString(R.string.copy_user_assistant), scope == CopyText.Scope.USER_ASSISTANT, Modifier.weight(1f)) { scope = CopyText.Scope.USER_ASSISTANT }
                CopyGridChip(context.getString(R.string.copy_this_message), scope == CopyText.Scope.MESSAGE, Modifier.weight(1f)) { scope = CopyText.Scope.MESSAGE }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CopyGridChip(context.getString(R.string.copy_only_fails), scope == CopyText.Scope.ONLY_FAILS, Modifier.weight(1f)) { scope = CopyText.Scope.ONLY_FAILS }
                Spacer(Modifier.weight(1f))
            }
            Text("Format", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CopyGridChip(context.getString(R.string.copy_format_plain), format == CopyText.Format.PLAIN, Modifier.weight(1f)) { format = CopyText.Format.PLAIN; if (scope == CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS) scope = CopyText.Scope.WHOLE_TURN }
                CopyGridChip(context.getString(R.string.copy_format_markdown), format == CopyText.Format.MARKDOWN, Modifier.weight(1f)) { format = CopyText.Format.MARKDOWN; if (scope == CopyText.Scope.THOUGHTS_ACTIVITY_TOOLS) scope = CopyText.Scope.WHOLE_TURN }
                CopyGridChip(context.getString(R.string.copy_format_xml), format == CopyText.Format.XML, Modifier.weight(1f)) { format = CopyText.Format.XML }
            }
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(
                    exact.ifBlank {
                        context.getString(
                            if (scope == CopyText.Scope.ONLY_FAILS) R.string.copy_no_fails
                            else R.string.copy_nothing)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(remember(scope, format) { ScrollState(0) })
                        .padding(top = 4.dp, end = 4.dp, bottom = 24.dp),
                )
            }
            Text(
                context.getString(R.string.copy_char_count, full.length.toString()),
                modifier = Modifier.padding(top = 4.dp),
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
