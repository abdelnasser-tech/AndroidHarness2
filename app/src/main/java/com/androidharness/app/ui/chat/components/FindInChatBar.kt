package com.androidharness.app.ui.chat.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.data.FindRoleFilter
import com.androidharness.app.data.MessageHit
import com.androidharness.app.ui.common.IconButton
import com.androidharness.app.ui.theme.SearchHighlightBackground
import com.androidharness.app.ui.theme.SearchHighlightForeground
import java.text.DateFormat
import java.util.Date

internal fun findSnippet(text: String, query: String, radius: Int = 90): String {
    val clean = com.androidharness.app.data.db.ChatSearch.stripMarkdown(text)
        .replace(Regex("\\s+"), " ").trim()
    val idx = clean.indexOf(query.trim(), ignoreCase = true)
    if (idx < 0) return clean.take(radius * 2)
    val start = (idx - radius).coerceAtLeast(0)
    val end = (idx + query.trim().length + radius).coerceAtMost(clean.length)
    return (if (start > 0) "…" else "") + clean.substring(start, end) + if (end < clean.length) "…" else ""
}

@Composable
internal fun HighlightedFindText(text: String, query: String, modifier: Modifier = Modifier, maxLines: Int = 2) {
    val q = query.trim()
    val annotated = remember(text, q) {
        buildAnnotatedString {
            if (q.isEmpty()) { append(text); return@buildAnnotatedString }
            var cursor = 0
            while (true) {
                val idx = text.indexOf(q, cursor, ignoreCase = true)
                if (idx < 0) { append(text.substring(cursor)); break }
                append(text.substring(cursor, idx))
                withStyle(SpanStyle(background = SearchHighlightBackground, color = SearchHighlightForeground, fontWeight = FontWeight.Bold)) {
                    append(text.substring(idx, idx + q.length))
                }
                cursor = idx + q.length
            }
        }
    }
    Text(annotated, modifier = modifier, style = MaterialTheme.typography.bodySmall,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/**
 * Chip-row layout contract at 360dp: the filter chips live in a
 * horizontally scrollable row that takes the leftover width, and the
 * Results/Hide results toggle is fixed outside that scroll area, so it
 * is always fully visible on one line and never truncated at the edge.
 * Chip and toggle touch targets keep their default heights.
 */
internal object FindChipRowLayout {
    // FlowRow wraps chips plus the Results toggle instead of a
    // horizontal scroll row, so no chip clips at any font scale and
    // the selected chip is always fully visible.
    const val CHIPS_WRAP_FLOW_ROW = true
    const val RESULTS_TOGGLE_IN_FLOW = true
    const val RESULTS_TOGGLE_MAX_LINES = 1
    const val TOOLS_CHECK_SLOT_RESERVED = true
}

/** Snippet only for collapsed/offscreen context, not visible bubbles. */
internal fun findSnippetVisible(role: String, includeTools: Boolean): Boolean =
    includeTools || role !in setOf("USER", "ASSISTANT")

internal data class FindFilterState(
    val role: FindRoleFilter = FindRoleFilter.ALL,
    val includeTools: Boolean = false,
    val resultsOpen: Boolean = false,
) {
    fun selectRole(next: FindRoleFilter) = copy(role = next)
    fun toggleTools() = copy(includeTools = !includeTools)
}

@Composable
private fun FindChip(
    label: String, selected: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, additive: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    // Exclusive role chips (All/You/Assistant): solid filled primary/red
    // when selected. The additive Tools toggle is distinct: outlined
    // secondary accent with a check, clearly on but not a role selection.
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal) },
        modifier = modifier,
        // Fixed-width check slot: a null leading icon makes the chip
        // jump wider when selected and clips its neighbours.
        leadingIcon = if (additive) {
            { Text(if (selected) "✓" else " ", fontWeight = FontWeight.Bold,
                color = scheme.secondary, modifier = Modifier.size(14.dp)) }
        } else null,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = if (additive) scheme.secondaryContainer else scheme.primary,
            selectedLabelColor = if (additive) scheme.onSecondaryContainer else scheme.onPrimary,
            containerColor = Color.Transparent,
            labelColor = scheme.onSurface,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = scheme.outline,
            selectedBorderColor = if (additive) scheme.secondary else scheme.primary,
        ),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FindInChatBar(
    query: String,
    onQueryChange: (String) -> Unit,
    position: Int,
    total: Int,
    hits: List<MessageHit>,
    roleFilter: FindRoleFilter,
    onRoleFilter: (FindRoleFilter) -> Unit,
    includeTools: Boolean,
    onIncludeTools: (Boolean) -> Unit,
    resultsOpen: Boolean,
    onResultsOpen: (Boolean) -> Unit,
    onSelectHit: (Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(color = scheme.surfaceContainerHigh) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Search, null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
                    cursorBrush = SolidColor(scheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onNext() }),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 8.dp).focusRequester(focus),
                    decorationBox = { inner ->
                        Box {
                            if (query.isEmpty()) Text(
                                stringResource(R.string.ui_find_in_this_chat),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                            inner()
                        }
                    },
                )
                if (query.isNotBlank()) {
                    Text(
                        if (total > 0) com.androidharness.app.data.db.ChatSearch.findPositionLabel(position.coerceAtLeast(0), total)
                        else "No matches in messages",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (total > 0) scheme.onSurfaceVariant else scheme.error,
                        maxLines = 1,
                        modifier = Modifier.clickable(enabled = total > 0) { onResultsOpen(!resultsOpen) }.padding(4.dp),
                    )
                }
                IconButton(onClick = onPrevious, enabled = total > 0) {
                    Icon(Icons.Outlined.KeyboardArrowUp, "Older match", Modifier.size(20.dp))
                }
                IconButton(onClick = onNext, enabled = total > 0) {
                    Icon(Icons.Outlined.KeyboardArrowDown, "Newer match", Modifier.size(20.dp))
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.settings_action_close), Modifier.size(20.dp))
                }
            }
            // FlowRow wraps instead of horizontal scroll: Chat (You +
            // Assistant, Tools excluded), You, Assistant, Tools, and
            // Results/Hide results all stay fully visible, no clipping
            // at any font scale. Tools is additive and off by default.
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                FindChip("Chat", roleFilter == FindRoleFilter.ALL, { onRoleFilter(FindRoleFilter.ALL) })
                FindChip("You", roleFilter == FindRoleFilter.USER, { onRoleFilter(FindRoleFilter.USER) },
                    Modifier.padding(start = 6.dp))
                FindChip("Assistant", roleFilter == FindRoleFilter.ASSISTANT, { onRoleFilter(FindRoleFilter.ASSISTANT) },
                    Modifier.padding(start = 6.dp))
                FindChip("Tools", includeTools, { onIncludeTools(!includeTools) },
                    Modifier.padding(start = 6.dp), additive = true)
                if (total > 0) TextButton(onClick = { onResultsOpen(!resultsOpen) }) {
                    Text(
                        if (resultsOpen) "Hide results" else "Results",
                        maxLines = FindChipRowLayout.RESULTS_TOGGLE_MAX_LINES,
                        softWrap = false,
                    )
                }
            }
            if (query.isNotBlank() && total == 0 && !includeTools) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("No matches in messages", style = MaterialTheme.typography.bodySmall, color = scheme.error, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onIncludeTools(true) }) { Text("Search tools & thoughts too") }
                }
            }
            if (resultsOpen && hits.isNotEmpty()) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                    itemsIndexed(hits, key = { _, hit -> hit.messageId }) { index, hit ->
                        Surface(
                            color = if (index == position) scheme.primaryContainer else Color.Transparent,
                            modifier = Modifier.fillMaxWidth().clickable { onSelectHit(index) },
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        when (hit.role) { "USER" -> "You"; "ASSISTANT" -> "Assistant"; "TOOL" -> "Tool"; else -> hit.role },
                                        style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                                        color = scheme.primary,
                                    )
                                    Text(
                                        " · " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(hit.createdAt)),
                                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
                                    )
                                }
                                if (findSnippetVisible(hit.role, includeTools))
                                    HighlightedFindText(findSnippet(hit.text, query), query, Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
    }
}
