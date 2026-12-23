package com.androidharness.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.WorldBook
import com.androidharness.app.ui.common.IconButton
import com.androidharness.app.ui.common.OutlinedButton
import com.androidharness.app.ui.common.TextButton
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated World Book manager page (Operit parity, clean-room): expandable
 * groups with counts, search, refresh, add group, import, add entry, and
 * full entry/group CRUD. Store resolution matches AgentEngine exactly:
 * current workspace, then App workspace, then global user skills. Saves are
 * atomic with a timestamped backup when a real file is known.
 */
@Composable
internal fun WorldBookPage(container: AppContainer, settings: AppSettings) {
    val workspace by container.workspace.current.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    var loadResult by remember { mutableStateOf<WorldBook.LoadResult?>(null) }
    var search by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editingEntry by remember { mutableStateOf<WorldBook.Entry?>(null) }
    var addingEntry by remember { mutableStateOf(false) }
    var editingGroup by remember { mutableStateOf<WorldBook.Group?>(null) }
    var addingGroup by remember { mutableStateOf(false) }
    var deletingGroup by remember { mutableStateOf<WorldBook.Group?>(null) }
    var deletingEntry by remember { mutableStateOf<WorldBook.Entry?>(null) }
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var character by remember { mutableStateOf("") }
    var groupFilter by remember { mutableStateOf("") }
    var testMatch by remember { mutableStateOf<WorldBook.Match?>(null) }
    var testOpen by remember { mutableStateOf(false) }

    fun fallbacks() = WorldBook.fallbacks(
        container.workspace.appPrivateRoot,
        File(container.appContext.filesDir, "skills"),
        container.workspace.sharedFolder,
        File(container.workspace.sharedFolder.parentFile, "AndroidHarness"),
    )
    fun reload() {
        val current = workspace ?: return
        scope.launch {
            loadResult = withContext(Dispatchers.IO) { WorldBook.load(current, fallbacks()) }
            testMatch = null
        }
    }
    LaunchedEffect(workspace) { loadResult = null; reload() }

    val loaded = loadResult as? WorldBook.LoadResult.Loaded
    val book = loaded?.book ?: WorldBook.Book()

    fun save(next: WorldBook.Book) {
        val current = workspace ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val file = loaded?.file ?: current.shellRoot?.resolve(WorldBook.ENTRIES_PATH)
                    if (file != null) {
                        WorldBook.saveAtomic(file, next)
                    } else {
                        // SAF workspace: backup sibling, then write through the node.
                        val node = current.resolve(WorldBook.ENTRIES_PATH)
                        if (node.exists) {
                            val stamp = java.time.Instant.now().toString()
                                .replace(Regex("[^0-9]"), "").take(14)
                            current.resolve(".harness/skills/worldbook/entries.backup-$stamp.json")
                                .writeText(node.readText())
                        }
                        node.writeText(WorldBook.serialize(next))
                    }
                }
                error = null; reload()
            } catch (e: Exception) {
                error = e.message?.take(200)
            }
        }
    }

    SettingsAnchor(R.string.worldbook_title) {
        SettingsPanel(Modifier.fillMaxWidth()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(stringResource(R.string.worldbook_title),
                            style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.worldbook_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = settings.worldBookEnabled,
                        onCheckedChange = { scope.launch { container.settings.setWorldBookEnabled(it) } },
                    )
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                Column(Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (val result = loadResult) {
                        null -> Text(
                            stringResource(R.string.worldbook_missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        is WorldBook.LoadResult.Missing -> Column(
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.worldbook_missing),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            result.searchedPaths.forEach { path ->
                                Text(path, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is WorldBook.LoadResult.Failed -> Text(
                            stringResource(R.string.worldbook_error, result.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                        is WorldBook.LoadResult.Loaded -> {
                            Text(stringResource(R.string.worldbook_status,
                                result.book.entries.size, result.book.groups.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(stringResource(R.string.worldbook_source, result.displayPath),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error) }
                    if (!settings.worldBookEnabled) Text(
                        stringResource(R.string.worldbook_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = search, onValueChange = { search = it },
                            label = { Text(stringResource(R.string.worldbook_search),
                                maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            singleLine = true, modifier = Modifier.weight(1f))
                        IconButton(onClick = { reload() }) {
                            Icon(Icons.Rounded.Refresh, stringResource(R.string.worldbook_refresh))
                        }
                    }
                    // Two equal-weight rows: a single row squeezed Add entry
                    // into vertical one-letter-per-line text on narrow screens.
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { addingEntry = true },
                            modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Add, null)
                            Text(stringResource(R.string.worldbook_add_entry),
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(onClick = { addingGroup = true },
                            modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Add, null)
                            Text(stringResource(R.string.worldbook_add_group),
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { importing = true },
                            modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_action_import),
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(onClick = { reload() },
                            modifier = Modifier.weight(1f)) {
                            Icon(Icons.Rounded.Refresh, null)
                            Text(stringResource(R.string.worldbook_refresh),
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    MassTransferSection(
                        fileName = "ah2-worldbook.json",
                        selectedCount = if (search.isBlank()) 0 else book.entries.count { entry ->
                            val needle = search.trim().lowercase()
                            entry.title.lowercase().contains(needle) || entry.id.lowercase().contains(needle) ||
                                entry.content.lowercase().contains(needle) ||
                                entry.keywords.any { it.lowercase().contains(needle) }
                        },
                        onExportAll = { com.androidharness.app.data.MassTransfer.exportWorldBook(book) },
                        onExportSelected = {
                            val needle = search.trim().lowercase()
                            val ids = book.entries.filter { entry ->
                                entry.title.lowercase().contains(needle) || entry.id.lowercase().contains(needle) ||
                                    entry.content.lowercase().contains(needle) ||
                                    entry.keywords.any { it.lowercase().contains(needle) }
                            }.map { it.id }.toSet()
                            com.androidharness.app.data.MassTransfer.exportWorldBook(book, ids)
                        },
                        onPreview = { text ->
                            com.androidharness.app.data.MassTransfer.previewWorldBook(text, book) },
                        onBackup = { "" },
                        onApply = { text, mode ->
                            val (next, result) = com.androidharness.app.data.MassTransfer
                                .applyWorldBook(book, text, mode)
                            save(next)
                            result
                        },
                    )
                    // Groups, expandable with counts; Ungrouped always present.
                    val needle = search.trim().lowercase()
                    fun visible(e: WorldBook.Entry) = needle.isBlank() ||
                        e.title.lowercase().contains(needle) || e.id.lowercase().contains(needle) ||
                        e.content.lowercase().contains(needle) ||
                        e.keywords.any { it.lowercase().contains(needle) }
                    val groups = (book.groups + WorldBook.Group(WorldBook.UNGROUPED_ID,
                        stringResource(R.string.worldbook_ungrouped)))
                        .distinctBy { it.id }
                    groups.forEach { group ->
                        val members = book.entries.filter {
                            (it.groupId == group.id ||
                                (group.id == WorldBook.UNGROUPED_ID &&
                                    book.groups.none { g -> g.id == it.groupId })) && visible(it)
                        }
                        if (needle.isNotBlank() && members.isEmpty()) return@forEach
                        val open = group.id in expanded || needle.isNotBlank()
                        Row(Modifier.fillMaxWidth().clickable {
                            expanded = if (open) expanded - group.id else expanded + group.id
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                            Text("${group.name} (${members.size})", Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall)
                            if (group.id != WorldBook.UNGROUPED_ID) {
                                IconButton(onClick = { editingGroup = group }) {
                                    Icon(Icons.Rounded.Settings, stringResource(R.string.settings_action_edit))
                                }
                                IconButton(onClick = { deletingGroup = group }) {
                                    Icon(Icons.Rounded.Delete, stringResource(R.string.settings_action_delete))
                                }
                            }
                        }
                        if (open) members.forEach { entry ->
                            Row(Modifier.fillMaxWidth().clickable { editingEntry = entry }
                                .padding(start = 32.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    // Full title, wraps cleanly; no data cap.
                                    Text(entry.title, style = MaterialTheme.typography.bodyMedium,
                                        softWrap = true)
                                    val meta = buildList {
                                        if (!entry.enabled) add(stringResource(R.string.worldbook_disabled_entry))
                                        if (entry.always) add(stringResource(R.string.worldbook_always))
                                        if (entry.regex) add(stringResource(R.string.worldbook_regex))
                                        add(stringResource(R.string.worldbook_entry_meta,
                                            entry.priority, entry.scanDepth,
                                            entry.injectionTarget.name.lowercase(),
                                            entry.injectionPosition.name.lowercase().replace('_', ' ')))
                                        if (entry.keywords.isNotEmpty()) add(entry.keywords.joinToString(", "))
                                        if (entry.characterCardIds.isNotEmpty())
                                            add(entry.characterCardIds.joinToString(", "))
                                    }.joinToString(" · ")
                                    if (meta.isNotBlank()) Text(meta,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { deletingEntry = entry }) {
                                    Icon(Icons.Rounded.Delete, stringResource(R.string.settings_action_delete))
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().clickable { testOpen = !testOpen }
                        .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.worldbook_test_match),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleSmall)
                        Icon(if (testOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }
                    if (testOpen) {
                        OutlinedTextField(value = query, onValueChange = { query = it; testMatch = null },
                            label = { Text(stringResource(R.string.worldbook_test_query),
                                maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(value = character,
                                onValueChange = { character = it; testMatch = null },
                                label = { Text(stringResource(R.string.worldbook_test_character),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(value = groupFilter,
                                onValueChange = { groupFilter = it; testMatch = null },
                                label = { Text(stringResource(R.string.worldbook_test_group),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                singleLine = true, modifier = Modifier.weight(1f))
                        }
                        OutlinedButton(enabled = loaded != null, onClick = {
                            testMatch = WorldBook.match(book, query, listOf(character),
                                groupFilter.takeIf { it.isNotBlank() })
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.worldbook_test_match),
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        testMatch?.let { match ->
                            if (match.entries.isEmpty()) Text(stringResource(R.string.worldbook_test_none),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else {
                                Text(stringResource(R.string.worldbook_test_result,
                                    match.entries.size, match.rendered.length),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                match.entries.forEach { entry ->
                                    Text(stringResource(R.string.worldbook_test_reason,
                                        entry.title, match.reasons[entry.id].orEmpty(),
                                        entry.priority,
                                        entry.injectionTarget.name.lowercase(),
                                        entry.injectionPosition.name.lowercase().replace('_', ' ')),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                SelectionContainer { Text(match.rendered,
                                    style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (addingEntry || editingEntry != null) {
        EntryDialog(initial = editingEntry, groups = book.groups,
            characterOptions = WorldBook.characterOptions(book,
                settings.chatAgents.associate { it.id to it.name },
                editingEntry?.characterCardIds.orEmpty()),
            onDismiss = { addingEntry = false; editingEntry = null },
            onSave = { entry -> addingEntry = false; editingEntry = null
                // Editor path: a deliberate human title is stored as
                // typed; the dialog offers a suggested name instead of
                // silently overriding a poor-but-valid one.
                save(WorldBook.upsertEntry(book, entry, generatePoorName = false)) })
    }
    if (addingGroup || editingGroup != null) {
        GroupDialog(initial = editingGroup, groups = book.groups,
            onDismiss = { addingGroup = false; editingGroup = null },
            onSave = { group -> addingGroup = false; editingGroup = null
                save(WorldBook.upsertGroup(book, group, generatePoorName = false)) })
    }
    deletingGroup?.let { group ->
        ConfirmDialog(stringResource(R.string.worldbook_delete_group, group.name),
            onDismiss = { deletingGroup = null },
            onConfirm = { deletingGroup = null; save(WorldBook.deleteGroup(book, group.id)) })
    }
    deletingEntry?.let { entry ->
        ConfirmDialog(stringResource(R.string.worldbook_delete_entry, entry.title),
            onDismiss = { deletingEntry = null },
            onConfirm = { deletingEntry = null; save(WorldBook.deleteEntry(book, entry.id)) })
    }
    if (importing) {
        ImportDialog(onDismiss = { importing = false }, onImport = { text, replace ->
            importing = false
            try {
                val imported = WorldBook.parse(text)
                save(if (replace) WorldBook.migrateNames(
                        imported, regeneratePoorNames = true)
                    else WorldBook.merge(book, imported))
            } catch (e: Exception) { error = e.message?.take(200) }
        })
    }
}

@Composable
private fun ConfirmDialog(text: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) {
            Text(stringResource(R.string.settings_action_delete)) } },
        dismissButton = { TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.settings_action_cancel)) } })
}

@Composable
private fun EntryDialog(initial: WorldBook.Entry?, groups: List<WorldBook.Group>,
    characterOptions: List<Pair<String, String>>,
    onDismiss: () -> Unit, onSave: (WorldBook.Entry) -> Unit) {
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var id by remember { mutableStateOf(initial?.id.orEmpty()) }
    var keywords by remember { mutableStateOf(initial?.keywords?.joinToString(", ").orEmpty()) }
    var content by remember { mutableStateOf(TextFieldValue(initial?.content.orEmpty())) }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var always by remember { mutableStateOf(initial?.always ?: false) }
    var regex by remember { mutableStateOf(initial?.regex ?: false) }
    var caseSensitive by remember { mutableStateOf(initial?.caseSensitive ?: false) }
    var priority by remember { mutableStateOf((initial?.priority ?: WorldBook.DEFAULT_PRIORITY).toString()) }
    var scanDepth by remember { mutableStateOf((initial?.scanDepth ?: 0).toString()) }
    var target by remember { mutableStateOf(initial?.injectionTarget ?: WorldBook.InjectionTarget.USER) }
    var position by remember { mutableStateOf(initial?.injectionPosition ?: WorldBook.InjectionPosition.APPEND) }
    var depth by remember { mutableStateOf((initial?.injectionDepth ?: 0).toString()) }
    var characters by remember { mutableStateOf(initial?.characterCardIds.orEmpty()) }
    var related by remember { mutableStateOf(initial?.related?.joinToString(", ").orEmpty()) }
    var groupId by remember { mutableStateOf(initial?.groupId ?: WorldBook.UNGROUPED_ID) }
    var templateMenu by remember { mutableStateOf(false) }
    var characterMenu by remember { mutableStateOf(false) }
    fun csv(text: String) = text.split(',').map { it.trim() }.filter { it.isNotBlank() }
    fun draft() = WorldBook.Entry(
        id = id.trim().ifBlank { "draft" }, title = title.trim(), keywords = csv(keywords),
        always = always, content = content.text.trim(),
        groupId = groupId.trim().ifBlank { WorldBook.UNGROUPED_ID }, groupPath = "",
        characterCardIds = characters, related = csv(related).toSet(),
        createdAt = initial?.createdAt.orEmpty(), updatedAt = initial?.updatedAt.orEmpty(),
        enabled = enabled, regex = regex, caseSensitive = caseSensitive,
        priority = priority.toIntOrNull() ?: WorldBook.DEFAULT_PRIORITY,
        scanDepth = scanDepth.toIntOrNull() ?: -1,
        injectionTarget = target, injectionPosition = position,
        injectionDepth = depth.toIntOrNull() ?: -1,
        extra = initial?.extra.orEmpty())
    val errors = WorldBook.validateEntry(draft())
    @Composable
    fun toggleRow(label: Int, desc: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(desc), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked, onChange)
        }
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.worldbook_add_entry)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.worldbook_basic_info),
                    style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.worldbook_basic_info_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                // A real name, not the doctrine: one line, short. The
                // validateEntry errors below say exactly what is wrong.
                OutlinedTextField(title, { title = it }, singleLine = true,
                    label = { Text(stringResource(R.string.worldbook_entry_title)) },
                    supportingText = {
                        Text("Short real name, e.g. \"Repo-First Coding\" " +
                            "(max ${WorldBook.MAX_NAME_CHARS} characters)")
                    },
                    modifier = Modifier.fillMaxWidth())
                // Poor-but-valid titles ("High Priority") stay saveable
                // as typed; offer the descriptive name as one tap.
                val suggestedTitle = WorldBook.suggestedName(
                    title.trim(), content.text.trim().ifBlank { null },
                    keywords = csv(keywords))
                if (suggestedTitle != null) {
                    TextButton(onClick = { title = suggestedTitle }) {
                        Text("Use suggested name: \"$suggestedTitle\"")
                    }
                }
                OutlinedTextField(id, { id = it }, singleLine = true, enabled = initial == null,
                    label = { Text(stringResource(R.string.worldbook_id)) },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(keywords, { keywords = it }, minLines = 2, maxLines = 4,
                    label = { Text(stringResource(R.string.worldbook_keywords)) },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(content, { content = it }, minLines = 4, maxLines = 10,
                    label = { Text(stringResource(R.string.worldbook_content)) },
                    modifier = Modifier.fillMaxWidth())
                Column {
                    OutlinedButton(onClick = { templateMenu = true },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.worldbook_insert_template),
                            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    Text(stringResource(R.string.worldbook_insert_template_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    DropdownMenu(expanded = templateMenu, onDismissRequest = { templateMenu = false }) {
                        WorldBook.TEMPLATES.forEach { template ->
                            DropdownMenuItem(text = { Text(template.label) }, onClick = {
                                val inserted = WorldBook.insertTemplate(content.text,
                                    content.selection.start, content.selection.end, template)
                                content = TextFieldValue(inserted,
                                    androidx.compose.ui.text.TextRange(inserted.length))
                                templateMenu = false
                            })
                        }
                    }
                }
                Text(stringResource(R.string.worldbook_character_card),
                    style = MaterialTheme.typography.titleSmall)
                Column {
                    OutlinedButton(onClick = { characterMenu = true },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (characters.isEmpty())
                            stringResource(R.string.worldbook_no_character_card)
                            else characters.joinToString(", ") { cardId ->
                                characterOptions.firstOrNull { it.first == cardId }?.second ?: cardId
                            }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Text(if (characters.isEmpty())
                        stringResource(R.string.worldbook_no_character_card_desc)
                        else stringResource(R.string.worldbook_character_card_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    DropdownMenu(expanded = characterMenu, onDismissRequest = { characterMenu = false }) {
                        DropdownMenuItem(text = {
                            Text(stringResource(R.string.worldbook_no_character_card)) },
                            onClick = { characters = emptySet(); characterMenu = false })
                        characterOptions.forEach { (cardId, name) ->
                            DropdownMenuItem(text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = cardId in characters, onCheckedChange = null)
                                    Text(name)
                                }
                            }, onClick = {
                                characters = if (cardId in characters) characters - cardId
                                    else characters + cardId
                            })
                        }
                    }
                }
                HorizontalDivider()
                Text(stringResource(R.string.worldbook_matching_enablement),
                    style = MaterialTheme.typography.titleSmall)
                toggleRow(R.string.worldbook_enable_entry, R.string.worldbook_enable_entry_desc,
                    enabled) { enabled = it }
                toggleRow(R.string.worldbook_always_active, R.string.worldbook_always_active_desc,
                    always) { always = it }
                toggleRow(R.string.worldbook_regex, R.string.worldbook_regex_desc,
                    regex) { regex = it }
                toggleRow(R.string.worldbook_case_sensitive, R.string.worldbook_case_sensitive_desc,
                    caseSensitive) { caseSensitive = it }
                HorizontalDivider()
                Text(stringResource(R.string.worldbook_injection_strategy),
                    style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.worldbook_injection_strategy_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(priority, { priority = it }, singleLine = true,
                        label = { Text(stringResource(R.string.worldbook_priority)) },
                        modifier = Modifier.weight(1f))
                    OutlinedTextField(scanDepth, { scanDepth = it }, singleLine = true,
                        label = { Text(stringResource(R.string.worldbook_scan_depth)) },
                        modifier = Modifier.weight(1f))
                }
                Text(stringResource(R.string.worldbook_scan_depth_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.worldbook_injection_target),
                    style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(WorldBook.InjectionTarget.SYSTEM to R.string.worldbook_target_system,
                        WorldBook.InjectionTarget.USER to R.string.worldbook_target_user,
                        WorldBook.InjectionTarget.ASSISTANT to R.string.worldbook_target_assistant,
                    ).forEach { (value, label) ->
                        OutlinedButton(onClick = { target = value },
                            modifier = Modifier.weight(1f)) {
                            Text((if (target == value) "✓ " else "") + stringResource(label),
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text(stringResource(R.string.worldbook_injection_target_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.worldbook_injection_position),
                    style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(WorldBook.InjectionPosition.PREPEND to R.string.worldbook_position_prepend,
                        WorldBook.InjectionPosition.APPEND to R.string.worldbook_position_append,
                        WorldBook.InjectionPosition.AT_DEPTH to R.string.worldbook_position_at_depth,
                    ).forEach { (value, label) ->
                        OutlinedButton(onClick = { position = value },
                            modifier = Modifier.weight(1f)) {
                            Text((if (position == value) "✓ " else "") + stringResource(label),
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text(stringResource(R.string.worldbook_injection_position_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (position == WorldBook.InjectionPosition.AT_DEPTH ||
                    target == WorldBook.InjectionTarget.ASSISTANT) {
                    OutlinedTextField(depth, { depth = it }, singleLine = true,
                        label = { Text(stringResource(R.string.worldbook_insertion_depth)) },
                        modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.worldbook_insertion_depth_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedTextField(related, { related = it }, singleLine = true,
                    label = { Text(stringResource(R.string.worldbook_related)) },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(groupId, { groupId = it }, singleLine = true,
                    label = { Text(stringResource(R.string.worldbook_group_id,
                        groups.joinToString(", ") { it.id })) },
                    modifier = Modifier.fillMaxWidth())
                errors.forEach { error ->
                    Text(error, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = errors.isEmpty(), onClick = {
                val slug = id.trim().ifBlank {
                    title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(80)
                        .ifBlank { "entry-${System.currentTimeMillis()}" }
                }
                onSave(draft().copy(id = slug))
            }) { Text(stringResource(R.string.settings_action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.settings_action_cancel)) } })
}

@Composable
private fun GroupDialog(initial: WorldBook.Group?, groups: List<WorldBook.Group>,
    onDismiss: () -> Unit, onSave: (WorldBook.Group) -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var id by remember { mutableStateOf(initial?.id.orEmpty()) }
    var description by remember { mutableStateOf(initial?.description.orEmpty()) }
    var parent by remember { mutableStateOf(initial?.parentId.orEmpty()) }
    // Group names follow the same real-name rule as entry titles.
    val errors = WorldBook.validateGroup(
        WorldBook.Group(initial?.id ?: "draft", name.trim()))
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.worldbook_add_group)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true,
                    label = { Text(stringResource(R.string.worldbook_group_name)) },
                    supportingText = {
                        Text("Short real name, e.g. \"Core Rules\" " +
                            "(max ${WorldBook.MAX_NAME_CHARS} characters)")
                    },
                    modifier = Modifier.fillMaxWidth())
                val suggestedGroupName = WorldBook.suggestedName(
                    name.trim(), description.trim().ifBlank { null },
                    fallback = "Worldbook Group", contentIsDescription = true)
                if (suggestedGroupName != null) {
                    TextButton(onClick = { name = suggestedGroupName }) {
                        Text("Use suggested name: \"$suggestedGroupName\"")
                    }
                }
                OutlinedTextField(id, { id = it }, singleLine = true, enabled = initial == null,
                    label = { Text(stringResource(R.string.worldbook_id)) },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(description, { description = it }, minLines = 2, maxLines = 4,
                    label = { Text(stringResource(R.string.worldbook_group_description)) },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(parent, { parent = it }, singleLine = true,
                    label = { Text(stringResource(R.string.worldbook_group_parent,
                        groups.joinToString(", ") { it.id })) },
                    modifier = Modifier.fillMaxWidth())
                errors.forEach { error ->
                    Text(error, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = errors.isEmpty(), onClick = {
                val slug = id.trim().ifBlank {
                    name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
                        .ifBlank { "group-${System.currentTimeMillis()}" }
                }
                onSave(WorldBook.Group(slug, name.trim(), description.trim(),
                    parent.trim().takeIf { it.isNotBlank() && it != slug }))
            }) { Text(stringResource(R.string.settings_action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.settings_action_cancel)) } })
}

@Composable
private fun ImportDialog(onDismiss: () -> Unit, onImport: (String, Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_action_import)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.worldbook_import_hint),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(text, { text = it }, minLines = 6, maxLines = 12,
                    modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Row {
                TextButton(enabled = text.isNotBlank(),
                    onClick = { onImport(text, false) }) {
                    Text(stringResource(R.string.worldbook_merge)) }
                TextButton(enabled = text.isNotBlank(),
                    onClick = { onImport(text, true) }) {
                    Text(stringResource(R.string.worldbook_replace)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.settings_action_cancel)) } })
}
