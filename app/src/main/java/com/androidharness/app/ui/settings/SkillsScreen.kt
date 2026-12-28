package com.androidharness.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.AppSettings
import com.androidharness.app.skills.SkillDocument
import com.androidharness.app.skills.SkillMeta
import com.androidharness.app.skills.SkillParseException
import com.androidharness.app.skills.SkillParser
import com.androidharness.app.skills.SkillSource
import com.androidharness.app.skills.skillDisplayGroups
import com.androidharness.app.tools.skillTemplate
import com.androidharness.app.ui.chat.MarkdownText
import com.androidharness.app.ui.common.AppHeader
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.Checkbox
import com.androidharness.app.ui.common.FilledTonalButton
import com.androidharness.app.ui.common.IconButton
import com.androidharness.app.ui.common.OutlinedButton
import com.androidharness.app.ui.common.SwipeDismissibleSnackbarHost
import com.androidharness.app.ui.common.TextButton
import com.androidharness.app.ui.theme.HarnessMono
import kotlinx.coroutines.launch

/** What the full-screen editor opens with. [note] explains where a save lands when that is not obvious. */
private data class SkillEditRequest(val title: String, val initial: String, val note: String? = null)

private val SOURCE_ORDER = listOf(SkillSource.USER, SkillSource.PROJECT, SkillSource.BUNDLED)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)
@Composable
fun SkillsScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    var revision by remember { mutableIntStateOf(0) }
    val skills = remember(settings.disabledSkills, settings.cavemanInstalled, revision) { container.skills.list() }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()

    var query by rememberSaveable { mutableStateOf("") }
    var status by rememberSaveable { mutableStateOf("all") }
    var source by rememberSaveable { mutableStateOf("") }
    var selectMode by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var editor by remember { mutableStateOf<SkillEditRequest?>(null) }
    var confirmDelete by remember { mutableStateOf<List<String>?>(null) }
    var groupExpansion by remember { mutableStateOf(SkillGroupExpansion()) }
    LaunchedEffect(query) { groupExpansion = groupExpansion.resetSearchCollapse() }
    var creatingGroup by remember { mutableStateOf(false) }
    var renamingGroup by remember { mutableStateOf<String?>(null) }
    var deletingGroup by remember { mutableStateOf<String?>(null) }
    var moveTargets by remember { mutableStateOf<List<String>?>(null) }
    val userGroups = remember(revision, skills) { container.skills.userGroups() }
    val workspaceGroups = remember(revision, skills) { container.skills.workspaceGroups() }
    val moveGroups = remember(userGroups, workspaceGroups) { (userGroups + workspaceGroups).distinct().sorted() }

    val names = remember(skills) { skills.map { it.name }.toSet() }
    val chosen = selected.filter { it in names }.toSet()
    val selecting = selectMode || chosen.isNotEmpty()
    fun stopSelecting() { selectMode = false; selected = emptyList() }
    fun toggleSelected(name: String) { selected = if (name in chosen) (chosen - name).toList() else (chosen + name).toList() }
    BackHandler(enabled = selecting) { stopSelecting() }

    val words = query.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    val matching = skills.filter { skill ->
        (source.isBlank() || skill.source.name == source) &&
            words.all { skill.name.contains(it, true) || skill.description.contains(it, true) ||
                skill.category.contains(it, true) || skill.group.contains(it, true) }
    }
    val visible = matching.filter { status == "all" || (status == "on") == it.enabled }
    val filtering = query.isNotBlank() || status != "all"
    val sourceGroups = SOURCE_ORDER.mapNotNull { origin ->
        val members = visible.filter { it.source == origin }
        // Your skills always show Ungrouped plus every group folder, even
        // empty ones, unless a search or status filter is narrowing the list.
        val showEmpty = origin == SkillSource.USER && !filtering && (source.isBlank() || source == origin.name)
        if (members.isEmpty() && !showEmpty) null else origin to members
    }
    val enabledCount = skills.count { it.enabled }

    /** Applies a bulk switch and offers to put every changed skill back the way it was. */
    fun bulkEnable(on: Boolean) {
        val changed = skills.filter { it.name in chosen && it.enabled != on }.map { it.name }
        stopSelecting()
        if (changed.isEmpty()) return
        scope.launch {
            container.settings.setSkillsEnabled(changed, on)
            val message = context.resources.getQuantityString(if (on) R.plurals.sk_enabled_snack else R.plurals.sk_disabled_snack, changed.size, changed.size)
            if (snackbar.showSnackbar(message, context.getString(R.string.sk_undo), duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                container.settings.setSkillsEnabled(changed, !on)
            }
        }
    }
    fun toggle(skill: SkillMeta, on: Boolean) { scope.launch { container.settings.setSkillEnabled(skill.name, on) } }

    /** Runs a group folder operation off the main thread, then refreshes and reports the real result. */
    fun groupOp(op: () -> Result<*>, success: (Any?) -> String) {
        scope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { op() }
            revision++
            snackbar.showSnackbar(result.fold({ success(it) }, { it.message ?: context.getString(R.string.sk_group_failed) }))
        }
    }
    fun edit(document: SkillDocument) {
        editor = when (document.meta.source) {
            SkillSource.USER -> SkillEditRequest(context.getString(R.string.settings_skills_edit_title, document.meta.name), document.raw)
            SkillSource.BUNDLED -> SkillEditRequest(context.getString(R.string.settings_skills_edit_title, document.meta.name), document.raw,
                context.getString(R.string.sk_copy_note))
            SkillSource.PROJECT -> null
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { SwipeDismissibleSnackbarHost(snackbar) },
        topBar = {
            AnimatedContent(selecting, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "skills header") { on ->
                if (on) SelectionHeader(
                    count = chosen.size,
                    allSelected = visible.isNotEmpty() && visible.all { it.name in chosen },
                    onClose = ::stopSelecting,
                    onSelectAll = { all -> selected = if (all) (chosen + visible.map { it.name }).toList() else (chosen - visible.map { it.name }.toSet()).toList() },
                ) else AppHeader(
                    title = stringResource(R.string.settings_page_skills_title),
                    subtitle = stringResource(R.string.sk_summary, enabledCount, skills.size),
                    onBack = onBack,
                    actions = {
                        IconButton(onClick = { selectMode = true }, enabled = skills.isNotEmpty()) {
                            Icon(Icons.Rounded.Checklist, stringResource(R.string.sk_select))
                        }
                    },
                )
            }
        },
        floatingActionButton = {
            AnimatedVisibility(!selecting, enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
                MediumExtendedFloatingActionButton(
                    text = { Text(stringResource(R.string.sk_new)) },
                    icon = { Icon(Icons.Rounded.Add, null) },
                    onClick = { editor = SkillEditRequest(context.getString(R.string.settings_skills_add), skillTemplate()) },
                    expanded = !listState.canScrollBackward,
                    modifier = Modifier.settingsAnchor(R.string.settings_skills_add),
                )
            }
        },
        // Docked in the Scaffold bottom bar, not floated inside the padded
        // content Box. The content padding already reserves FAB and system
        // bar space, so a bottom-aligned toolbar in there plus its own
        // navigationBarsPadding stacked both and floated far above the nav bar.
        bottomBar = {
            AnimatedVisibility(
                selecting,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
            ) {
                val actionable = skills.filter { it.name in chosen && it.source != SkillSource.BUNDLED }.map { it.name }
                Surface(
                    Modifier.fillMaxWidth().navigationBarsPadding()
                        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shadowElevation = 6.dp,
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        skillSelectionToolbarRows.forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                row.forEach { action ->
                                    when (action) {
                                        SkillSelectionAction.ENABLE -> ToolbarAction(
                                            Icons.Rounded.ToggleOn, stringResource(R.string.sk_turn_on),
                                            chosen.isNotEmpty(), Modifier.weight(1f)) { bulkEnable(true) }
                                        SkillSelectionAction.DISABLE -> ToolbarAction(
                                            Icons.Rounded.ToggleOff, stringResource(R.string.sk_turn_off),
                                            chosen.isNotEmpty(), Modifier.weight(1f)) { bulkEnable(false) }
                                        SkillSelectionAction.MOVE -> ToolbarAction(
                                            Icons.AutoMirrored.Rounded.DriveFileMove, stringResource(R.string.sk_move),
                                            chosen.isNotEmpty(), Modifier.weight(1f)) {
                                            if (actionable.isNotEmpty()) moveTargets = actionable
                                            else scope.launch { snackbar.showSnackbar(context.getString(R.string.sk_move_readonly)) }
                                        }
                                        SkillSelectionAction.DELETE -> ToolbarAction(
                                            Icons.Rounded.DeleteOutline, stringResource(R.string.settings_action_delete),
                                            chosen.isNotEmpty(), Modifier.weight(1f)) {
                                            if (actionable.isNotEmpty()) confirmDelete = actionable
                                            else scope.launch { snackbar.showSnackbar(context.getString(R.string.sk_bundled_readonly)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = if (selecting) 24.dp else 120.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                item(key = "controls") {
                    Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        ExpressiveSearchField(query, { query = it.take(120) }, stringResource(R.string.sk_search))
                        ConnectedChoice(
                            listOf(
                                Triple("all", stringResource(R.string.pm_status_all), matching.size),
                                Triple("on", stringResource(R.string.sk_status_on), matching.count { it.enabled }),
                                Triple("off", stringResource(R.string.sk_status_off), matching.count { !it.enabled }),
                            ),
                            status, { status = it },
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SOURCE_ORDER.forEach { origin ->
                                val count = skills.count { it.source == origin }
                                if (count > 0) FilterChip(
                                    selected = source == origin.name,
                                    onClick = { source = if (source == origin.name) "" else origin.name },
                                    label = { Text("${sourceLabel(origin)} $count") },
                                    leadingIcon = { Icon(sourceIcon(origin), null, Modifier.size(FilterChipDefaults.IconSize)) },
                                    shape = CircleShape,
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { creatingGroup = true }) {
                                Icon(Icons.Rounded.CreateNewFolder, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.sk_new_group))
                            }
                            Text(stringResource(R.string.sk_groups_hint), Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(stringResource(R.string.ui_the_model_sees_these_names_every_turn), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        MassTransferSection(
                            fileName = "ah2-skills.json",
                            selectedCount = chosen.size,
                            onExportAll = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.androidharness.app.data.MassTransfer.exportSkills(container.skills.exportEntries()) } },
                            onExportSelected = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.androidharness.app.data.MassTransfer.exportSkills(container.skills.exportEntries(chosen)) } },
                            onPreview = { text -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.androidharness.app.data.MassTransfer.previewSkills(text,
                                    container.skills.userSkillNames(),
                                    container.skills.list().filter { it.source != SkillSource.USER }.map { it.name }.toSet()) } },
                            onBackup = { "" },
                            onApply = { text, mode -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                container.skills.importEntries(
                                    com.androidharness.app.data.MassTransfer.parseSkills(text).first, mode) } },
                            onChanged = { revision++; stopSelecting() },
                        )
                    }
                }
                if (visible.isEmpty()) item(key = "empty") {
                    SkillsEmpty(onClear = { query = ""; status = "all"; source = "" })
                }
                sourceGroups.forEach { (origin, members) ->
                    item(key = "header-${origin.name}") {
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(sourceTitle(origin), Modifier.weight(1f), style = MaterialTheme.typography.titleMediumEmphasized)
                            if (selecting && members.isNotEmpty()) {
                                val all = members.all { it.name in chosen }
                                TextButton(onClick = {
                                    selected = if (all) (chosen - members.map { it.name }.toSet()).toList() else (chosen + members.map { it.name }).toList()
                                }) { Text(stringResource(if (all) R.string.sk_clear_selection else R.string.sk_select_all)) }
                            } else Text(stringResource(R.string.sk_group_count, members.count { it.enabled }, members.size),
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    val showEmptyGroups = origin == SkillSource.USER && !filtering
                    // Every layer displays expandable sections. Folder
                    // groups win; workspace and bundled canonical skills
                    // group by frontmatter category without moving folders.
                    val displayGroups = skillDisplayGroups(
                        members,
                        emptyFolderGroups = if (showEmptyGroups) userGroups else emptyList(),
                    )
                    displayGroups.forEach { displayGroup ->
                        val group = displayGroup.label
                        val groupMembers = displayGroup.members
                        val collapseKey = "${origin.name}|${displayGroup.key}"
                        val expanded = groupExpansion.isExpanded(collapseKey, searching = query.isNotBlank())
                        item(key = "group-$collapseKey") {
                            var menuOpen by remember { mutableStateOf(false) }
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                    .combinedClickable(onClick = {
                                        groupExpansion = groupExpansion.toggle(collapseKey, searching = query.isNotBlank())
                                    }, role = Role.Button,
                                        onClickLabel = stringResource(if (expanded) R.string.sk_collapse_group else R.string.sk_expand_group))
                                    .padding(start = 8.dp, end = 4.dp, top = 10.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(when {
                                    group.isEmpty() -> Icons.Rounded.FolderOff
                                    displayGroup.isFolderGroup -> Icons.Rounded.Folder
                                    else -> Icons.AutoMirrored.Rounded.Label
                                }, null,
                                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                                Text(if (group.isEmpty()) stringResource(R.string.sk_ungrouped) else group,
                                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(stringResource(R.string.sk_group_count, groupMembers.count { it.enabled }, groupMembers.size),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (selecting && groupMembers.isNotEmpty()) {
                                    val all = groupMembers.all { it.name in chosen }
                                    TextButton(onClick = {
                                        selected = if (all) (chosen - groupMembers.map { it.name }.toSet()).toList()
                                            else (chosen + groupMembers.map { it.name }).toList()
                                    }) { Text(stringResource(if (all) R.string.sk_clear_selection else R.string.sk_select_all)) }
                                }
                                if (origin == SkillSource.USER && displayGroup.isFolderGroup && group.isNotEmpty() && !selecting) {
                                    Box {
                                        IconButton(onClick = { menuOpen = true }) {
                                            Icon(Icons.Rounded.MoreVert, stringResource(R.string.sk_group_actions))
                                        }
                                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.sk_rename_group)) },
                                                leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null) },
                                                onClick = { menuOpen = false; renamingGroup = group },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.sk_delete_group)) },
                                                leadingIcon = { Icon(Icons.Rounded.FolderDelete, null) },
                                                onClick = { menuOpen = false; deletingGroup = group },
                                            )
                                        }
                                    }
                                }
                                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null,
                                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (expanded) {
                            if (groupMembers.isEmpty()) item(key = "group-empty-$collapseKey") {
                                Text(stringResource(R.string.sk_group_empty),
                                    Modifier.padding(start = 36.dp, top = 2.dp, bottom = 8.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            itemsIndexed(groupMembers, key = { _, skill -> "${origin.name}-${displayGroup.key}-${skill.name}" }) { index, skill ->
                                SkillRow(
                                    skill = skill,
                                    shape = segmentShape(index, groupMembers.size),
                                    selecting = selecting,
                                    checked = skill.name in chosen,
                                    onClick = { if (selecting) toggleSelected(skill.name) else detail = skill.name },
                                    onLongClick = { selectMode = true; toggleSelected(skill.name) },
                                    onToggle = { toggle(skill, it) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    detail?.let { name ->
        val document = remember(name, revision, settings.disabledSkills) { container.skills.document(name) }
        if (document == null) LaunchedEffect(name) { detail = null }
        else SkillDetailSheet(
            document = document,
            onDismiss = { detail = null },
            onToggle = { toggle(document.meta, it) },
            onEdit = { edit(document) },
            onDelete = { confirmDelete = listOf(document.meta.name) },
            onMove = { moveTargets = listOf(document.meta.name) },
            onCopied = { scope.launch { snackbar.showSnackbar(context.getString(R.string.sk_copied)) } },
        )
    }
    editor?.let { request ->
        SkillEditor(
            request = request,
            onDismiss = { editor = null },
            onSave = { content ->
                val parsed = container.skills.saveUser(content)
                editor = null
                revision++
                detail = parsed.name
                scope.launch { snackbar.showSnackbar(context.getString(R.string.sk_saved, parsed.name)) }
            },
        )
    }
    confirmDelete?.let { targets ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            icon = { Icon(Icons.Rounded.DeleteOutline, null) },
            title = { Text(pluralStringResource(R.plurals.sk_delete_title, targets.size, targets.size)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.sk_delete_hint))
                    Text(targets.take(8).joinToString(", ") + if (targets.size > 8) ", +${targets.size - 8}" else "",
                        style = MaterialTheme.typography.bodySmall, fontFamily = HarnessMono)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val result = container.skills.deleteSkills(targets)
                    confirmDelete = null
                    if (detail in result.deletedNames) detail = null
                    stopSelecting()
                    revision++
                    scope.launch {
                        val message = when {
                            result.deletedNames.isNotEmpty() && result.refusedNames.isEmpty() ->
                                context.getString(R.string.sk_delete_result, result.deletedNames.size)
                            result.deletedNames.isNotEmpty() ->
                                context.getString(R.string.sk_delete_result, result.deletedNames.size) + " " +
                                    context.getString(R.string.sk_delete_refused, result.refusedNames.joinToString(", "))
                            else -> context.getString(R.string.sk_delete_refused, result.refusedNames.joinToString(", "))
                        }
                        snackbar.showSnackbar(message)
                    }
                }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) {
                    Text(stringResource(R.string.settings_action_delete))
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.settings_action_cancel)) } },
        )
    }
    if (creatingGroup) GroupNameDialog(
        title = stringResource(R.string.sk_new_group),
        initial = "",
        validate = { container.skills.normalizeGroup(it)?.isNotEmpty() == true },
        onDismiss = { creatingGroup = false },
        onConfirm = { name ->
            creatingGroup = false
            groupOp({ container.skills.createGroup(name) }, { context.getString(R.string.sk_group_created, it as String) })
        },
    )
    renamingGroup?.let { group ->
        GroupNameDialog(
            title = stringResource(R.string.sk_rename_group),
            initial = group,
            validate = { container.skills.normalizeGroup(it)?.isNotEmpty() == true },
            onDismiss = { renamingGroup = null },
            onConfirm = { name ->
                renamingGroup = null
                groupOp({ container.skills.renameGroup(group, name) }, { context.getString(R.string.sk_group_renamed, it as String) })
            },
        )
    }
    deletingGroup?.let { group ->
        AlertDialog(
            onDismissRequest = { deletingGroup = null },
            icon = { Icon(Icons.Rounded.FolderDelete, null) },
            title = { Text(stringResource(R.string.sk_delete_group_title, group)) },
            text = { Text(stringResource(R.string.sk_delete_group_hint)) },
            confirmButton = {
                Button(onClick = {
                    deletingGroup = null
                    groupOp({ container.skills.deleteGroup(group) },
                        { context.resources.getQuantityString(R.plurals.sk_group_deleted, it as Int, it) })
                }) { Text(stringResource(R.string.sk_delete_group)) }
            },
            dismissButton = { TextButton(onClick = { deletingGroup = null }) { Text(stringResource(R.string.settings_action_cancel)) } },
        )
    }
    moveTargets?.let { targets ->
        MoveToGroupDialog(
            count = targets.size,
            groups = moveGroups,
            validate = { container.skills.normalizeGroup(it) != null },
            onDismiss = { moveTargets = null },
            onConfirm = { group ->
                moveTargets = null
                stopSelecting()
                groupOp({ container.skills.moveSelectedSkills(targets, group) },
                    { context.resources.getQuantityString(R.plurals.sk_moved_snack, it as Int, it) })
            },
        )
    }
}

@Composable
private fun GroupNameDialog(
    title: String,
    initial: String,
    validate: (String) -> Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by rememberSaveable(initial) { mutableStateOf(initial) }
    val valid = validate(name)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.CreateNewFolder, null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(84) },
                    label = { Text(stringResource(R.string.sk_group_name)) },
                    singleLine = true,
                    isError = name.isNotBlank() && !valid,
                    supportingText = { Text(stringResource(R.string.sk_group_name_hint)) },
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(name.trim()) }, enabled = valid) {
                Text(stringResource(R.string.settings_action_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_cancel)) } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MoveToGroupDialog(
    count: Int,
    groups: List<String>,
    validate: (String) -> Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var newGroup by rememberSaveable { mutableStateOf("") }
    val target = if (newGroup.isNotBlank()) newGroup.trim() else chosen
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null) },
        title = { Text(pluralStringResource(R.plurals.sk_move_title, count, count)) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(stringResource(R.string.sk_move_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                (listOf("") + groups).forEach { group ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .combinedClickable(onClick = { chosen = group; newGroup = "" }, role = Role.RadioButton)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RadioButton(selected = newGroup.isBlank() && chosen == group,
                            onClick = { chosen = group; newGroup = "" })
                        Icon(if (group.isEmpty()) Icons.Rounded.FolderOff else Icons.Rounded.Folder, null, Modifier.size(20.dp))
                        Text(if (group.isEmpty()) stringResource(R.string.sk_ungrouped) else group,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                OutlinedTextField(
                    value = newGroup,
                    onValueChange = { newGroup = it.take(84) },
                    label = { Text(stringResource(R.string.sk_new_group)) },
                    singleLine = true,
                    isError = newGroup.isNotBlank() && !validate(newGroup),
                    supportingText = { Text(stringResource(R.string.sk_group_name_hint)) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            Button(onClick = { target?.let(onConfirm) }, enabled = target != null && validate(target)) {
                Text(stringResource(R.string.sk_move))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_cancel)) } },
    )
}

@Composable
private fun sourceLabel(source: SkillSource) = stringResource(when (source) {
    SkillSource.USER -> R.string.sk_source_yours
    SkillSource.PROJECT -> R.string.sk_source_workspace
    SkillSource.BUNDLED -> R.string.ui_bundled
})

@Composable
private fun sourceTitle(source: SkillSource) = stringResource(when (source) {
    SkillSource.USER -> R.string.ui_your_skills
    SkillSource.PROJECT -> R.string.ui_this_workspace
    SkillSource.BUNDLED -> R.string.ui_bundled
})

private fun sourceIcon(source: SkillSource) = when (source) {
    SkillSource.USER -> Icons.Rounded.Person
    SkillSource.PROJECT -> Icons.Rounded.FolderOpen
    SkillSource.BUNDLED -> Icons.Rounded.Inventory2
}

/** Expressive grouped lists round the outer corners of a group and keep the joins tight. */
private fun segmentShape(index: Int, count: Int): Shape {
    val outer = 24.dp; val inner = 6.dp
    return RoundedCornerShape(
        topStart = if (index == 0) outer else inner, topEnd = if (index == 0) outer else inner,
        bottomStart = if (index == count - 1) outer else inner, bottomEnd = if (index == count - 1) outer else inner,
    )
}

@Composable
private fun SelectionHeader(count: Int, allSelected: Boolean, onClose: () -> Unit, onSelectAll: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 64.dp).padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.sk_stop_selecting)) }
            AnimatedContent(count, label = "selected count", modifier = Modifier.weight(1f).padding(horizontal = 8.dp)) { n ->
                Text(pluralStringResource(R.plurals.sk_selected, n, n), style = MaterialTheme.typography.titleMediumEmphasized)
            }
            TextButton(onClick = { onSelectAll(!allSelected) }) {
                Icon(if (allSelected) Icons.Rounded.Deselect else Icons.Rounded.SelectAll, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (allSelected) R.string.sk_clear_selection else R.string.sk_select_all))
            }
        }
    }
}

@Composable
private fun ToolbarAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, modifier = modifier, shape = CircleShape, color = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = LocalContentColor.current.copy(alpha = if (enabled) 1f else .38f)) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(22.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SkillAvatar(skill: SkillMeta, size: Int = 42) {
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(if (skill.enabled) when (skill.source) {
        SkillSource.USER -> scheme.primaryContainer
        SkillSource.PROJECT -> scheme.secondaryContainer
        SkillSource.BUNDLED -> scheme.tertiaryContainer
    } else scheme.surfaceContainerHighest, label = "skill avatar")
    val content = if (!skill.enabled) scheme.onSurfaceVariant else when (skill.source) {
        SkillSource.USER -> scheme.onPrimaryContainer
        SkillSource.PROJECT -> scheme.onSecondaryContainer
        SkillSource.BUNDLED -> scheme.onTertiaryContainer
    }
    Surface(Modifier.size(size.dp), shape = MaterialShapes.Cookie6Sided.toShape(), color = container, contentColor = content) {
        Box(contentAlignment = Alignment.Center) {
            Text(skill.name.take(1).uppercase(), style = if (size > 48) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SkillRow(
    skill: SkillMeta,
    shape: Shape,
    selecting: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val background by animateColorAsState(if (checked) scheme.secondaryContainer else scheme.surfaceContainerLow, label = "skill row")
    val enabledState = stringResource(if (skill.enabled) R.string.sk_status_on else R.string.sk_status_off)
    val state = if (selecting) stringResource(if (checked) R.string.sk_state_selected else R.string.sk_state_not_selected, enabledState) else enabledState
    Surface(
        Modifier.fillMaxWidth().clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, role = if (selecting) Role.Checkbox else Role.Button,
                onClickLabel = stringResource(if (selecting) R.string.sk_select else R.string.sk_open))
            .semantics { stateDescription = state },
        shape = shape,
        color = background,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AnimatedContent(selecting, transitionSpec = { scaleIn() + fadeIn() togetherWith scaleOut() + fadeOut() }, label = "row leading") { on ->
                if (on) Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) { Checkbox(checked = checked, onCheckedChange = null) }
                else SkillAvatar(skill)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(skill.name, style = MaterialTheme.typography.titleSmall, fontFamily = HarnessMono, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (skill.enabled) scheme.onSurface else scheme.onSurfaceVariant)
                if (skill.description.isNotBlank()) Text(skill.description, style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (skill.category.isNotBlank() && skill.category != "general") Text(skill.category.replaceFirstChar(Char::titlecase),
                    style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                if (skill.duplicateCount > 0) Text(
                    pluralStringResource(R.plurals.sk_duplicate_warning, skill.duplicateCount, skill.duplicateCount),
                    style = MaterialTheme.typography.labelSmall, color = scheme.error)
            }
            if (!selecting) {
                val label = stringResource(R.string.sk_enable_named, skill.name)
                Switch(checked = skill.enabled, onCheckedChange = onToggle, modifier = Modifier.semantics { contentDescription = label })
            }
        }
    }
}

@Composable
private fun SkillsEmpty(onClear: () -> Unit) = Surface(Modifier.fillMaxWidth().padding(top = 8.dp), shape = RoundedCornerShape(32.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        @OptIn(ExperimentalMaterial3ExpressiveApi::class)
        Surface(Modifier.size(72.dp), shape = MaterialShapes.Puffy.toShape(), color = MaterialTheme.colorScheme.tertiaryContainer) {
            Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.SearchOff, null, Modifier.size(32.dp)) }
        }
        Text(stringResource(R.string.sk_empty), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(stringResource(R.string.sk_empty_hint), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        FilledTonalButton(onClick = onClear) { Text(stringResource(R.string.pm_clear_filters)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SkillDetailSheet(
    document: SkillDocument,
    onDismiss: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onMove: () -> Unit,
    onCopied: () -> Unit,
) {
    val meta = document.meta
    val scheme = MaterialTheme.colorScheme
    val clipboard = LocalClipboardManager.current
    val parsed = remember(document.raw) { runCatching { SkillParser.parse(document.raw) }.getOrNull() }
    var markdown by rememberSaveable { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = scheme.surfaceContainerLow) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SkillAvatar(meta, size = 60)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(meta.name, style = MaterialTheme.typography.titleLargeEmphasized, fontFamily = HarnessMono)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatPill(sourceIcon(meta.source), sourceLabel(meta.source))
                        StatPill(Icons.Rounded.Folder, if (meta.group.isEmpty()) stringResource(R.string.sk_ungrouped) else meta.group)
                        if (meta.category.isNotBlank()) StatPill(Icons.AutoMirrored.Rounded.Label, meta.category.replaceFirstChar(Char::titlecase))
                    }
                }
            }
            parsed?.description?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            if (meta.duplicateCount > 0) Text(
                pluralStringResource(R.plurals.sk_duplicate_detail, meta.duplicateCount, meta.duplicateCount, meta.relativeDir),
                style = MaterialTheme.typography.bodySmall, color = scheme.error)
            Surface(shape = RoundedCornerShape(24.dp), color = if (meta.enabled) scheme.primaryContainer else scheme.surfaceContainerHighest,
                onClick = { onToggle(!meta.enabled) }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(if (meta.enabled) R.string.sk_status_on else R.string.sk_status_off), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(if (meta.enabled) R.string.sk_enabled_hint else R.string.sk_disabled_hint), style = MaterialTheme.typography.bodySmall)
                    }
                    val label = stringResource(R.string.sk_enable_named, meta.name)
                    Switch(checked = meta.enabled, onCheckedChange = onToggle, modifier = Modifier.semantics { contentDescription = label })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                when (meta.source) {
                    SkillSource.USER -> Button(onClick = onEdit, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                        Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.settings_action_edit))
                    }
                    SkillSource.BUNDLED -> FilledTonalButton(onClick = onEdit, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                        Icon(Icons.Rounded.EditNote, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.sk_edit_copy))
                    }
                    SkillSource.PROJECT -> Text(stringResource(R.string.sk_workspace_note), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant)
                }
                OutlinedButton(onClick = { clipboard.setText(AnnotatedString(document.raw)); onCopied() }, modifier = Modifier.heightIn(min = 52.dp)) {
                    Icon(Icons.Rounded.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.sk_copy))
                }
                OutlinedButton(onClick = onMove, enabled = meta.source != SkillSource.BUNDLED, modifier = Modifier.heightIn(min = 52.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.sk_move))
                }
                if (meta.source != SkillSource.BUNDLED) com.androidharness.app.ui.common.FilledTonalIconButton(onClick = onDelete, modifier = Modifier.size(52.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = scheme.errorContainer, contentColor = scheme.onErrorContainer)) {
                    Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.settings_action_delete))
                }
            }
            if (meta.source == SkillSource.BUNDLED) Text(stringResource(R.string.sk_bundled_readonly),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            ConnectedChoice(listOf(Triple(false, stringResource(R.string.sk_preview), null), Triple(true, stringResource(R.string.sk_markdown), null)),
                markdown, { markdown = it })
            Surface(shape = RoundedCornerShape(24.dp), color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.padding(16.dp)) {
                    if (markdown) SelectionContainer {
                        Text(document.raw, style = MaterialTheme.typography.bodySmall, fontFamily = HarnessMono)
                    } else MarkdownText(parsed?.body?.trim().orEmpty().ifBlank { document.raw }, media = false)
                }
            }
            if (document.files.isNotEmpty()) {
                Text(stringResource(R.string.sk_files, document.files.size), style = MaterialTheme.typography.titleSmall)
                Surface(shape = RoundedCornerShape(20.dp), color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        document.files.take(40).forEach { file ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(Icons.Rounded.Description, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
                                Text(file, style = MaterialTheme.typography.bodySmall, fontFamily = HarnessMono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (document.files.size > 40) Text("+${document.files.size - 40}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            document.folder?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = HarnessMono, color = scheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SkillEditor(
    request: SkillEditRequest,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var text by rememberSaveable(request) { mutableStateOf(request.initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    val parsed = remember(text) { runCatching { SkillParser.parse(text) }.getOrNull() }
    val changed = text != request.initial
    fun close() { if (changed) discard = true else onDismiss() }
    fun save() {
        try { SkillParser.validateUserContent(text); onSave(text) }
        catch (e: SkillParseException) { error = e.message }
    }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = scheme.surface) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 4.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = ::close) { Icon(Icons.Rounded.Close, stringResource(R.string.settings_action_cancel)) }
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(request.title, style = MaterialTheme.typography.titleMediumEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(R.string.ui_catalog_line, parsed?.name ?: "?", parsed?.catalogDescription ?: stringResource(R.string.sk_fix_frontmatter)),
                            style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(onClick = ::save, enabled = error == null && parsed != null) {
                        Icon(Icons.Rounded.Check, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.settings_action_save))
                    }
                }
                request.note?.let { note ->
                    Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), shape = RoundedCornerShape(20.dp), color = scheme.tertiaryContainer) {
                        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Rounded.Info, null, Modifier.size(20.dp))
                            Text(note, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = runCatching { SkillParser.validateUserContent(it); null }.exceptionOrNull()?.message
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(16.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = HarnessMono),
                    label = { Text(stringResource(R.string.settings_skills_file)) },
                    shape = RoundedCornerShape(20.dp),
                    isError = error != null,
                    supportingText = {
                        Text(error ?: stringResource(R.string.sk_chars, text.length, com.androidharness.app.skills.ParsedSkill.MAX_USER_CHARS))
                    },
                )
            }
        }
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.sk_discard_title)) },
        confirmButton = { TextButton(onClick = { discard = false; onDismiss() }) { Text(stringResource(R.string.sk_discard)) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(R.string.sk_keep_editing)) } },
    )
}
