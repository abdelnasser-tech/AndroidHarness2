package com.androidharness.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.data.GranularColorElement
import com.androidharness.app.data.GranularColorOverrides
import com.androidharness.app.data.contrastRatio
import com.androidharness.app.data.formatArgbHex
import com.androidharness.app.data.granularColorPresets
import com.androidharness.app.data.parseArgbHex
import com.androidharness.app.ui.common.FilledTonalButton
import com.androidharness.app.ui.common.TextButton
import com.androidharness.app.ui.theme.LocalStatusColors
import com.androidharness.app.ui.theme.granularDefault
import com.androidharness.app.ui.theme.withGranularColors
import kotlinx.coroutines.delay

/**
 * Per-element color overrides. Edits land in a local draft first so sliders
 * recolor the preview (and, after a short debounce, the whole app) live
 * without a DataStore write per slider tick.
 */
@Composable
internal fun GranularColorSection(
    overrides: GranularColorOverrides,
    onChange: (GranularColorOverrides) -> Unit,
) {
    var draft by remember { mutableStateOf(overrides) }
    var lastSent by remember { mutableStateOf(overrides) }
    LaunchedEffect(overrides) {
        if (overrides != draft && overrides != lastSent) draft = overrides
    }
    LaunchedEffect(draft) {
        if (draft != lastSent) {
            delay(350)
            lastSent = draft
            onChange(draft)
        }
    }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<GranularColorElement?>(null) }
    var importExport by remember { mutableStateOf(false) }
    val expanded = remember { mutableStateMapOf("Surfaces" to true, "Chat" to true) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.theme_granular_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.theme_granular_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (draft.values.isNotEmpty()) {
            Text(stringResource(R.string.theme_granular_overrides_count, draft.values.size),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        GranularPreview(draft)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.theme_granular_presets), style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.CenterVertically))
            granularColorPresets.forEach { (name, preset) ->
                FilterChip(selected = draft == preset, onClick = { draft = preset }, label = { Text(name) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { importExport = true }) {
                Text(stringResource(R.string.theme_granular_import_export))
            }
            if (draft.values.isNotEmpty()) {
                TextButton(onClick = { draft = GranularColorOverrides() }) {
                    Text(stringResource(R.string.theme_granular_reset_all), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.theme_granular_search)) },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        GranularColorElement.entries.groupBy { it.group }.forEach { (group, elements) ->
            val shown = elements.filter { query.isBlank() || it.label.contains(query, ignoreCase = true) }
            if (shown.isEmpty()) return@forEach
            val open = query.isNotBlank() || expanded[group] == true
            Row(Modifier.fillMaxWidth().clickable { expanded[group] = !open }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(group, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                val count = shown.count { draft[it] != null }
                if (count > 0) Text("$count", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
            }
            if (open) shown.forEach { element ->
                GranularElementRow(element, draft[element]) { editing = element }
            }
        }
    }

    editing?.let { element ->
        GranularElementDialog(
            element = element,
            overrides = draft,
            onDraft = { draft = it },
            onDismiss = { editing = null },
        )
    }
    if (importExport) {
        GranularImportExportDialog(draft, onImport = { draft = it; importExport = false },
            onDismiss = { importExport = false })
    }
}

@Composable
private fun GranularElementRow(element: GranularColorElement, value: Long?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val status = LocalStatusColors.current
    val effective = value?.let { Color(it) } ?: scheme.granularDefault(element, status)
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ColorSwatch(effective, Modifier.size(36.dp))
        Column(Modifier.weight(1f)) {
            Text(element.label, style = MaterialTheme.typography.bodyLarge)
            Text(value?.let { formatArgbHex(it) } ?: stringResource(R.string.theme_granular_default),
                style = MaterialTheme.typography.bodySmall,
                color = if (value != null) scheme.primary else scheme.onSurfaceVariant)
        }
    }
}

/** Swatch over a checkerboard so alpha is visible. */
@Composable
internal fun ColorSwatch(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.clip(CircleShape)) {
        val cell = size.minDimension / 4f
        for (x in 0 until 4) for (y in 0 until 4) {
            drawRect(if ((x + y) % 2 == 0) Color.White else Color(0xFFBDBDBD),
                Offset(x * cell, y * cell), Size(cell, cell))
        }
        drawRect(color)
    }
}

@Composable
private fun GranularPreview(draft: GranularColorOverrides) {
    val base = MaterialTheme.colorScheme
    val scheme = remember(base, draft) { base.withGranularColors(draft) }
    fun extra(element: GranularColorElement, default: Color): Color =
        draft[element]?.let { Color(it) } ?: default
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.theme_granular_preview), style = MaterialTheme.typography.labelLarge)
        Surface(shape = RoundedCornerShape(20.dp), color = scheme.background,
            border = BorderStroke(1.dp, scheme.outlineVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = RoundedCornerShape(14.dp), color = scheme.surfaceContainerLow,
                    contentColor = scheme.onSurface) {
                    Text("Card · ${scheme.primary.toArgb().toLong().let { formatArgbHex(it and 0xFFFFFFFF) }}",
                        Modifier.padding(10.dp), style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Surface(shape = RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp),
                        color = extra(GranularColorElement.USER_BUBBLE, scheme.surfaceContainerHigh),
                        contentColor = extra(GranularColorElement.USER_BUBBLE_TEXT, scheme.onSurface)) {
                        Text(stringResource(R.string.theme_granular_preview_user),
                            Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Surface(shape = RoundedCornerShape(18.dp),
                    color = extra(GranularColorElement.ASSISTANT_BUBBLE, Color.Transparent),
                    contentColor = extra(GranularColorElement.ASSISTANT_TEXT, scheme.onSurface)) {
                    Text(stringResource(R.string.theme_granular_preview_assistant),
                        Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                Surface(shape = RoundedCornerShape(12.dp),
                    color = extra(GranularColorElement.CODE_BLOCK, scheme.surfaceContainerLowest),
                    contentColor = extra(GranularColorElement.CODE_TEXT, scheme.onSurface)) {
                    Text(stringResource(R.string.theme_granular_preview_code),
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("link", color = extra(GranularColorElement.LINK, scheme.primary),
                        textDecoration = TextDecoration.Underline, style = MaterialTheme.typography.bodyMedium)
                    Text("success", color = extra(GranularColorElement.SUCCESS, LocalStatusColors.current.success),
                        style = MaterialTheme.typography.bodyMedium)
                    Text("warning", color = extra(GranularColorElement.WARNING, LocalStatusColors.current.warning),
                        style = MaterialTheme.typography.bodyMedium)
                    Text("error", color = scheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Button(onClick = {}, colors = ButtonDefaults.buttonColors(
                    containerColor = scheme.primary, contentColor = scheme.onPrimary)) { Text("Primary") }
            }
        }
    }
}

@Composable
private fun GranularElementDialog(
    element: GranularColorElement,
    overrides: GranularColorOverrides,
    onDraft: (GranularColorOverrides) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val status = LocalStatusColors.current
    val initialOverride = remember(element) { overrides[element] }
    val start = initialOverride ?: (scheme.granularDefault(element, status).toArgb().toLong() and 0xFFFFFFFF)
    var argb by remember(element) { mutableLongStateOf(start) }
    var hex by remember(element) { mutableStateOf(formatArgbHex(start).removePrefix("#")) }
    fun apply(value: Long) {
        argb = value and 0xFFFFFFFF
        hex = formatArgbHex(argb).removePrefix("#")
        onDraft(overrides.with(element, argb))
    }
    val alpha = ((argb shr 24) and 0xFF).toInt()
    val against = element.contrastAgainst
    val ratio = against?.let {
        val bg = overrides[it] ?: (scheme.granularDefault(it, status).toArgb().toLong() and 0xFFFFFFFF)
        contrastRatio(argb, bg)
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(element.label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ColorSwatch(Color(argb), Modifier.size(44.dp))
                    Text(formatArgbHex(argb), style = MaterialTheme.typography.titleMedium)
                }
                // HSV picker edits RGB; alpha rides its own slider below.
                key(element) {
                    HsvColorPicker(argb or 0xFF000000) { picked ->
                        apply((argb and 0xFF000000) or (picked and 0x00FFFFFF))
                    }
                }
                ChannelSlider(R.string.theme_granular_red, ((argb shr 16) and 0xFF).toInt()) {
                    apply((argb and 0xFF00FFFF) or (it.toLong() shl 16))
                }
                ChannelSlider(R.string.theme_granular_green, ((argb shr 8) and 0xFF).toInt()) {
                    apply((argb and 0xFFFF00FF) or (it.toLong() shl 8))
                }
                ChannelSlider(R.string.theme_granular_blue, (argb and 0xFF).toInt()) {
                    apply((argb and 0xFFFFFF00) or it.toLong())
                }
                ChannelSlider(R.string.theme_granular_alpha, alpha) {
                    apply((argb and 0x00FFFFFF) or (it.toLong() shl 24))
                }
                OutlinedTextField(hex, { value ->
                    hex = value.take(9).removePrefix("#")
                    parseArgbHex(hex)?.let { parsed -> argb = parsed; onDraft(overrides.with(element, parsed)) }
                }, label = { Text(stringResource(R.string.theme_granular_hex)) }, prefix = { Text("#") },
                    isError = parseArgbHex(hex) == null, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (parseArgbHex(hex) == null) {
                    Text(stringResource(R.string.theme_granular_invalid_hex),
                        color = scheme.error, style = MaterialTheme.typography.bodySmall)
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0xFFFF0000, 0xFFFF9800, 0xFFFFEB3B, 0xFF4CAF50, 0xFF2196F3,
                        0xFF9C27B0, 0xFFFFFFFF, 0xFF000000).forEach { swatch ->
                        ColorSwatch(Color(swatch), Modifier.size(32.dp).clickable { apply(swatch) })
                    }
                }
                if (ratio != null && ratio < 4.5 && against != null) {
                    Text(stringResource(R.string.theme_granular_contrast_warning,
                        against.label, "%.2f".format(ratio)),
                        color = scheme.error, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { onDraft(overrides.with(element, null)); onDismiss() }) {
                    Text(stringResource(R.string.theme_granular_reset_element))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        dismissButton = {
            TextButton(onClick = { onDraft(overrides.with(element, initialOverride)); onDismiss() }) {
                Text(stringResource(R.string.settings_action_cancel))
            }
        })
}

@Composable
private fun ChannelSlider(labelRes: Int, value: Int, onValue: (Int) -> Unit) {
    val label = stringResource(labelRes)
    Text("$label $value", style = MaterialTheme.typography.labelMedium)
    Slider(value = value.toFloat(), valueRange = 0f..255f, steps = 254,
        onValueChange = { onValue(it.toInt()) }, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun GranularImportExportDialog(
    draft: GranularColorOverrides,
    onImport: (GranularColorOverrides) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(draft.exportJson()) }
    var error by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.theme_granular_import_export)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.theme_granular_export_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(text, { text = it; error = false }, modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                    textStyle = MaterialTheme.typography.bodySmall)
                if (error) Text(stringResource(R.string.theme_granular_import_error),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { clipboard.setText(AnnotatedString(draft.exportJson())) }) {
                    Text(stringResource(R.string.theme_granular_copy))
                }
                TextButton(onClick = {
                    val parsed = GranularColorOverrides.importJson(text)
                    if (parsed == null) error = true else onImport(parsed)
                }) { Text(stringResource(R.string.theme_granular_import)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_cancel)) } })
}
