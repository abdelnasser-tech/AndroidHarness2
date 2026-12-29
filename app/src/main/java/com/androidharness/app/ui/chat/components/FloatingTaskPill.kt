package com.androidharness.app.ui.chat.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.androidharness.app.R
import com.androidharness.app.agent.TodoItem
import com.androidharness.app.ui.common.IconButton
import com.androidharness.app.ui.theme.LocalStatusColors
import com.androidharness.app.ui.theme.expressiveDefaultSpatialSpec
import com.androidharness.app.ui.theme.expressiveEffectsSpec
import com.androidharness.app.ui.theme.expressiveSpatialSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Task pill/panel sizes: status glyphs read at arm's length, targets meet 48dp. */
internal object TaskUiSizes {
    /** Smallest status/control glyph in the task UI. */
    val MIN_ICON = 20.dp
    /** Slot every row status icon sits in; the text column starts after it. */
    val STATUS_SLOT = 24.dp
    /** Visual diameter every status glyph aims for inside the slot. */
    val STATUS_GLYPH = 22.dp
    /** Pending ring diameter: a full-slot empty circle read oversized beside
     *  the inset cookie/block glyphs, so it sits inside the slot instead. */
    val PENDING_RING = 20.dp
    /** Row start padding, shared by header, task rows, and the completed row
     *  so their left columns line up exactly. */
    val ROW_START = 10.dp
    /** Gap between the status slot and the row text. */
    val STATUS_GAP = 10.dp
    /** PlayArrow's triangle fills only ~11x14 of its 24 viewport, so the
     *  nominal icon must overshoot the slot for the triangle itself to read
     *  at glyph size (24 * 1.15 nominal, ~13x16dp triangle). */
    const val PLAY_ICON_FRACTION = 1.15f
    /** Minimum touch target: pill, collapse button, completed-count row. */
    val TOUCH_TARGET = 48.dp
    val PILL_HEIGHT = 48.dp
    val RING = 34.dp
    /** Widest the pill label may grow before it ellipsizes. */
    val PILL_TEXT_MAX = 200.dp
}

/** Pill label width cap for a screen: chrome is margins + ring + paddings. */
internal fun taskPillTextMaxWidth(screenWidth: Dp): Dp =
    (screenWidth - 32.dp - 61.dp).coerceIn(100.dp, TaskUiSizes.PILL_TEXT_MAX)

/** Nominal size each status draws at inside the fixed 24dp slot. Filled and
 *  ring shapes draw at their visual diameter; icon-font glyphs (block, pause,
 *  the morphing cookie) are inset in their nominal box, so they draw at the
 *  full slot to land at the same visual diameter. */
internal fun taskStatusGlyphSize(status: TodoItem.Status): Dp = when (status) {
    TodoItem.Status.COMPLETED -> TaskUiSizes.STATUS_GLYPH
    TodoItem.Status.PENDING -> TaskUiSizes.PENDING_RING
    TodoItem.Status.IN_PROGRESS,
    TodoItem.Status.BLOCKED,
    TodoItem.Status.DEFERRED -> TaskUiSizes.STATUS_SLOT
}

/** Ring count size: bigger than the old 9sp, shrinking only for 2-3 digit totals. */
internal fun taskRingCountSp(done: Int, total: Int): Int = when {
    total >= 100 || done >= 100 -> 9
    total >= 10 || done >= 10 -> 10
    else -> 11
}

/** When the floating task list opens by itself, and for how long. */
internal object TaskPeek {
    const val CREATED_MS = 5_000L
    /** How long the pill names a task that just finished before it moves on to the next one. */
    const val ANNOUNCE_MS = 2_200L
    /** A finished list stays on screen this long before the pill leaves. */
    const val DONE_MS = 3_500L

    /** Only a new list opens by itself; later changes animate the pill instead. */
    fun duration(before: List<TodoItem>, after: List<TodoItem>): Long? =
        if (before.isEmpty() && after.isNotEmpty()) CREATED_MS else null

    /** True for a change to a list that was already showing. */
    fun isUpdate(before: List<TodoItem>, after: List<TodoItem>): Boolean =
        before.isNotEmpty() && after.isNotEmpty() && before != after

    /** The task this update finished, if any: the last one that turned completed. */
    fun finished(before: List<TodoItem>, after: List<TodoItem>): String? =
        if (before.isEmpty()) null else after.indices.lastOrNull { i ->
            after[i].status == TodoItem.Status.COMPLETED && before.getOrNull(i)?.let {
                it.content == after[i].content && it.status != TodoItem.Status.COMPLETED
            } == true
        }?.let { after[it].content }

    /** Rows that are new or changed status, so the open list can point them out. */
    fun changed(before: List<TodoItem>, after: List<TodoItem>): Set<Int> =
        if (before.isEmpty()) emptySet() else after.indices.filter { before.getOrNull(it) != after[it] }.toSet()
}

/** Panel rows: open and parked work always shows; completed work collapses to one count row. */
internal object TodoPanel {
    data class Row(val index: Int, val todo: TodoItem)
    data class Presentation(val activeRows: List<Row>, val completedRows: List<Row>, val completedCount: Int)

    fun presentation(todos: List<TodoItem>, showCompleted: Boolean): Presentation {
        val completed = todos.withIndex().filter { it.value.status == TodoItem.Status.COMPLETED }
        val active = todos.withIndex().filter { it.value.status != TodoItem.Status.COMPLETED }
        return Presentation(
            activeRows = active.map { Row(it.index, it.value) },
            completedRows = if (showCompleted) completed.map { Row(it.index, it.value) } else emptyList(),
            completedCount = completed.size,
        )
    }
}

/**
 * Row presentation status when no run is busy: in_progress is stopped and
 * blocked is calm waiting/paused, not a red alarm after the turn ended.
 * Stored status is unchanged; only presentation downgrades.
 */
internal fun taskDisplayStatus(status: TodoItem.Status, busy: Boolean): TodoItem.Status =
    if (!busy && (status == TodoItem.Status.IN_PROGRESS ||
            status == TodoItem.Status.BLOCKED)) TodoItem.Status.DEFERRED else status

/** Counts for the pill ring/header, including archived completed work. */
internal data class TaskCountPresentation(
    val done: Int,
    val total: Int,
    val archivedCompleted: Int,
    val parkedWaiting: Boolean,
)

internal fun taskCountPresentation(todos: List<TodoItem>, busy: Boolean): TaskCountPresentation {
    val activeDone = todos.count { it.status == TodoItem.Status.COMPLETED }
    val archived = todos.maxOfOrNull { it.completedWorkCount } ?: 0
    val parkedWaiting = !busy && todos.isNotEmpty() && activeDone == 0 &&
        todos.all { it.status.parked } && archived > 0
    return if (parkedWaiting) {
        TaskCountPresentation(
            done = archived,
            total = archived + todos.size,
            archivedCompleted = archived,
            parkedWaiting = true,
        )
    } else {
        TaskCountPresentation(activeDone, todos.size, archived, false)
    }
}

/** Secondary row line for parked work: reason, owner, and next action. */
internal fun taskParkedDetail(todo: TodoItem, nextLabel: String): String =
    listOf(todo.reason, todo.owner,
        todo.nextAction.takeIf { it.isNotBlank() }?.let { "$nextLabel: $it" }.orEmpty())
        .filter { it.isNotBlank() }.joinToString(" · ")

internal fun taskOwnerIsUser(owner: String): Boolean =
    owner.trim().lowercase() in setOf("user", "you", "me", "the user")

/**
 * The agent's task list as a draggable floating pill above the composer. It
 * opens by itself for 5s when the agent writes a new list, then folds back
 * into the pill. Later changes stay in the pill: the ring bounces, a finished
 * task flashes a check with its name, and the label ticks over to the next
 * task. A tap opens or closes the list, and touching the open list keeps it
 * open until the pill is tapped again.
 */
@Composable
internal fun FloatingTaskDock(sessionKey: String?, todos: List<TodoItem>, busy: Boolean = true) {
    if (sessionKey == null) return
    var shownTodos by remember(sessionKey) { mutableStateOf(todos) }
    // Reopening a chat shows its list quietly; only changes from here on open it.
    var previous by remember(sessionKey) { mutableStateOf(todos) }
    var changed by remember(sessionKey) { mutableStateOf(emptySet<Int>()) }
    var changeId by remember(sessionKey) { mutableIntStateOf(0) }
    var peekUntil by remember(sessionKey) { mutableLongStateOf(0L) }
    var bump by remember(sessionKey) { mutableIntStateOf(0) }
    var announce by remember(sessionKey) { mutableStateOf<TaskAnnouncement?>(null) }
    var pinned by rememberSaveable(sessionKey) { mutableStateOf(false) }
    var peeking by remember(sessionKey) { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    val allDone = todos.isNotEmpty() && todos.all { it.status == TodoItem.Status.COMPLETED }
    // Completed plus blocked/deferred is settled: nothing is left to do now.
    val settled = todos.isNotEmpty() && todos.none { it.status.open }
    var lingering by remember(sessionKey) { mutableStateOf(false) }
    val now = { android.os.SystemClock.uptimeMillis() }

    LaunchedEffect(todos) {
        if (todos.isNotEmpty()) shownTodos = todos
        TaskPeek.duration(previous, todos)?.let { span -> peekUntil = now() + span }
        if (TaskPeek.isUpdate(previous, todos)) {
            changed = TaskPeek.changed(previous, todos)
            changeId++
            bump++
            TaskPeek.finished(previous, todos)?.let { announce = TaskAnnouncement(it, bump) }
        }
        previous = todos
    }
    LaunchedEffect(announce) {
        if (announce == null) return@LaunchedEffect
        delay(TaskPeek.ANNOUNCE_MS)
        announce = null
    }
    LaunchedEffect(peekUntil) {
        if (peekUntil <= now()) return@LaunchedEffect
        peeking = true
        delay(peekUntil - now())
        peeking = false
    }
    // A finished list says so for a moment, then the pill leaves.
    LaunchedEffect(settled, peekUntil) {
        if (!settled) { lingering = false; return@LaunchedEffect }
        lingering = true
        delay(maxOf(peekUntil - now(), 0L) + (if (announce != null) TaskPeek.ANNOUNCE_MS else 0L) + TaskPeek.DONE_MS)
        lingering = false
        pinned = false
    }
    val expanded = (pinned || peeking) && !dragging
    // A tap on the pill while the list is open reaches the list's window first as a tap
    // outside, which already closes it; the pill must not open it again right after.
    var dismissedAt by remember { mutableLongStateOf(0L) }
    fun toggle() {
        if (expanded) { pinned = false; peeking = false }
        else if (now() - dismissedAt > 400) pinned = true
    }
    val visible = todos.isNotEmpty() && (!settled || lingering || pinned)

    val density = LocalDensity.current
    val keyboardOpen = WindowInsets.ime.getBottom(density) > 0
    LaunchedEffect(keyboardOpen) { if (keyboardOpen) { pinned = false; peeking = false } }
    BackHandler(enabled = expanded) { pinned = false; peeking = false }

    val context = LocalContext.current
    val store = remember(context.applicationContext) {
        SubagentBubblePositionStore(context, name = "task-pill-position", default = SubagentBubblePosition(1f, .78f))
    }
    var savedPosition by remember(sessionKey, store) { mutableStateOf(store.read()) }
    var placement by remember(sessionKey) { mutableStateOf<SubagentBubblePlacement?>(null) }
    var anchorTop by remember { mutableIntStateOf(0) }
    val popupVisibility = remember(sessionKey) { MutableTransitionState(false) }
    popupVisibility.targetState = visible && !keyboardOpen

    val active = shownTodos.firstOrNull { it.status == TodoItem.Status.IN_PROGRESS }
        ?: shownTodos.firstOrNull { it.status == TodoItem.Status.PENDING }
    val finishedTask = announce?.text
    val allCompleted = stringResource(R.string.ui_all_tasks_completed)
    val blockedCount = shownTodos.count { it.status == TodoItem.Status.BLOCKED }
    val deferredCount = shownTodos.count { it.status == TodoItem.Status.DEFERRED }
    val counts = taskCountPresentation(shownTodos, busy)
    val waitingLabel = stringResource(R.string.ui_waiting)
    val completedEarlierLabel = stringResource(
        R.string.ui_todo_completed_count, counts.archivedCompleted)
    val settledLabel = when {
        allDone -> allCompleted
        counts.parkedWaiting -> "$completedEarlierLabel · $waitingLabel"
        !busy && blockedCount > 0 -> waitingLabel
        blockedCount > 0 -> stringResource(R.string.ui_todo_blocked_count, blockedCount)
        deferredCount > 0 -> stringResource(R.string.ui_todo_deferred_count, deferredCount)
        else -> allCompleted
    }
    // Not busy: an in_progress item is stopped/stale, not active work.
    // The count stays truthful (2/4 is still 2/4); only the active
    // presentation goes away until a run actually resumes it.
    val staleActive = !busy && active?.status == TodoItem.Status.IN_PROGRESS
    val stoppedLabel = stringResource(R.string.goal_state_stopped)
    val label = finishedTask ?: if (settled || active == null) settledLabel
        else if (staleActive) "$stoppedLabel: ${active.content}" else active.content
    // One width for the whole list, fitting its longest name: a pill window that changes size
    // has to move to stay in place, and that move shows as a shake.
    val pillSize = taskPillSize(shownTodos.map { it.content } +
        shownTodos.map { "$stoppedLabel: ${it.content}" } + allCompleted + settledLabel)
    val gap = with(density) { 16.dp.roundToPx() }
    val edge = with(density) { 16.dp.roundToPx() }
    val topInset = maxOf(WindowInsets.safeDrawing.getTop(density), ViewCompat.getRootWindowInsets(LocalView.current)
        ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())?.top ?: 0)
    val position = remember(sessionKey, gap, edge, pillSize, topInset) {
        SubagentBubblePositionProvider(gap, edge, pillSize, topInset, { savedPosition }) { placement = it }
    }
    val panelHeight = with(density) { (placement?.maxPanelHeight ?: 0).toDp() }.coerceAtLeast(0.dp)

    Box(Modifier.fillMaxWidth().height(0.dp).onPlaced { val next = it.positionInWindow().y.toInt(); if (next != anchorTop) anchorTop = next }) {
        if (anchorTop >= with(density) { 64.dp.roundToPx() } &&
            (popupVisibility.currentState || popupVisibility.targetState || !popupVisibility.isIdle)) {
            // The pill's window keeps one size. The open list lives in a window of its own,
            // so neither window has to move while the list animates.
            Popup(popupPositionProvider = position, onDismissRequest = { pinned = false; peeking = false },
                properties = PopupProperties(focusable = false, dismissOnBackPress = true,
                    dismissOnClickOutside = false, clippingEnabled = true, usePlatformDefaultWidth = false)) {
                CompositionLocalProvider(LocalDensity provides density) {
                    AnimatedVisibility(popupVisibility,
                        enter = fadeIn(expressiveEffectsSpec()) + scaleIn(expressiveSpatialSpec(), initialScale = .55f),
                        exit = fadeOut(tween(180)) + scaleOut(tween(180, easing = FastOutLinearInEasing), targetScale = .8f)) {
                        FloatingTaskPill(
                            todos = shownTodos, label = label, expanded = expanded, busy = busy,
                            changed = changed, changeId = changeId, pillSize = pillSize,
                            bump = bump, finishedTask = finishedTask != null,
                            onToggle = { toggle() },
                            onTouchList = { pinned = true },
                            maxPanelHeight = panelHeight,
                            pillOffset = { width -> placement?.bubbleOffset(width) ?: 0 },
                            panelAbove = placement?.panelAbove ?: true,
                            onDragStart = { dragging = true; pinned = false; peeking = false },
                            onDrag = { delta -> placement?.let { savedPosition = savedPosition.moved(delta, it.bounds) } },
                            onDragEnd = { store.save(savedPosition); dragging = false },
                            showPanel = false,
                        )
                    }
                }
            }
            FloatingPanelPopup(expanded && popupVisibility.targetState, placement, taskPanelWidth(), panelHeight,
                dismissOnClickOutside = pinned, onDismiss = { dismissedAt = now(); pinned = false; peeking = false }) { open ->
                CompositionLocalProvider(LocalDensity provides density) {
                    FloatingTaskPill(
                        todos = shownTodos, label = label, expanded = open, busy = busy,
                        changed = changed, changeId = changeId, pillSize = pillSize,
                        bump = bump, finishedTask = finishedTask != null,
                        onToggle = { toggle() },
                        onTouchList = { pinned = true },
                        maxPanelHeight = panelHeight,
                        pillOffset = { 0 },
                        panelAbove = placement?.panelAbove ?: true,
                        onDragStart = {}, onDrag = {}, onDragEnd = {},
                        showPill = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun taskPillSize(labels: List<String>): IntSize {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium)
    val widest = labels.maxOf { measurer.measure(AnnotatedString(it), style = style, maxLines = 1).size.width }
    val maxWidth = taskPillTextMaxWidth(LocalConfiguration.current.screenWidthDp.dp)
    return with(density) {
        val textWidth = widest.coerceAtMost(maxWidth.roundToPx())
        IntSize(5.dp.roundToPx() + RING.roundToPx() + 8.dp.roundToPx() + textWidth + 14.dp.roundToPx(),
            TaskUiSizes.PILL_HEIGHT.roundToPx())
    }
}

/** The open task list is a little narrower than the subagent panel, so it covers less of the chat. */
@Composable
private fun taskPanelWidth(): Dp = (LocalConfiguration.current.screenWidthDp.dp - 32.dp).coerceIn(0.dp, 280.dp)

private val RING = TaskUiSizes.RING

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FloatingTaskPill(
    todos: List<TodoItem>,
    label: String,
    expanded: Boolean,
    changed: Set<Int>,
    changeId: Int,
    pillSize: IntSize,
    bump: Int,
    finishedTask: Boolean,
    onToggle: () -> Unit,
    onTouchList: () -> Unit,
    maxPanelHeight: Dp,
    pillOffset: (Int) -> Int,
    panelAbove: Boolean,
    onDragStart: () -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    showPanel: Boolean = true,
    showPill: Boolean = true,
    busy: Boolean = true,
) {
    if (todos.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val success = LocalStatusColors.current.success
    val density = LocalDensity.current
    val activeDone = todos.count { it.status == TodoItem.Status.COMPLETED }
    val allDone = activeDone == todos.size
    val blocked = todos.count { it.status == TodoItem.Status.BLOCKED }
    val deferred = todos.count { it.status == TodoItem.Status.DEFERRED }
    val counts = taskCountPresentation(todos, busy)
    val done = counts.done
    val total = counts.total
    val waitingLabel = stringResource(R.string.ui_waiting)
    val parkedSuffix = buildString {
        if (!busy && blocked > 0) append(", ").append(waitingLabel)
        else if (blocked > 0) append(", ").append(stringResource(R.string.ui_todo_blocked_count, blocked))
        if (deferred > 0) append(", ").append(stringResource(R.string.ui_todo_deferred_count, deferred))
    }
    val summary = if (counts.parkedWaiting) {
        stringResource(R.string.ui_todo_completed_count, counts.archivedCompleted) +
            " · " + waitingLabel
    } else {
        stringResource(R.string.ui_of_completed, done.toString(), total.toString()) + parkedSuffix
    }
    val headerSummary = if (counts.parkedWaiting) {
        stringResource(R.string.ui_todo_completed_count, counts.archivedCompleted) +
            " · " + waitingLabel
    } else {
        stringResource(R.string.task_list_header_count, done, total) + parkedSuffix
    }
    val progress by animateFloatAsState(
        if (total == 0) 0f else done.toFloat() / total,
        expressiveSpatialSpec(), label = "Task ring progress")
    val dragStart by rememberUpdatedState(onDragStart)
    val dragMove by rememberUpdatedState(onDrag)
    val dragEnd by rememberUpdatedState(onDragEnd)
    val touchList by rememberUpdatedState(onTouchList)
    var showCompleted by remember { mutableStateOf(false) }
    val width = taskPanelWidth()
    val sizeSpec = spring<IntSize>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

    val panel: @Composable () -> Unit = {
        val origin = TransformOrigin(1f, if (panelAbove) 1f else 0f)
        val anchor = if (panelAbove) Alignment.Bottom else Alignment.Top
        AnimatedVisibility(expanded && maxPanelHeight >= 80.dp,
            enter = expandVertically(sizeSpec, expandFrom = anchor) + fadeIn(expressiveEffectsSpec()) +
                scaleIn(expressiveDefaultSpatialSpec(), initialScale = .86f, transformOrigin = origin),
            exit = shrinkVertically(tween(160, easing = FastOutLinearInEasing), shrinkTowards = anchor) + fadeOut(tween(140)) +
                scaleOut(tween(160, easing = FastOutLinearInEasing), targetScale = .92f, transformOrigin = origin)) {
            Column(horizontalAlignment = AbsoluteAlignment.Right) {
                if (!panelAbove) Spacer(Modifier.height(8.dp))
                Surface(Modifier.width(width).heightIn(max = maxPanelHeight)
                    // Any touch on the open list keeps it open; the pill closes it.
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false); touchList() } },
                    shape = RoundedCornerShape(20.dp), color = scheme.surfaceContainerHigh, shadowElevation = 9.dp,
                    // Opaque surface plus a hairline edge: the floating panel
                    // covers chat content (the Thoughts header included), and
                    // without an edge that content read as overlapping rows.
                    border = androidx.compose.foundation.BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = .6f))) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 6.dp)) {
                        // One line of header: the title and the count, then the collapse button.
                        Row(Modifier.fillMaxWidth().heightIn(min = TaskUiSizes.TOUCH_TARGET).padding(start = TaskUiSizes.ROW_START), verticalAlignment = Alignment.CenterVertically) {
                            AnimatedContent(headerSummary, Modifier.weight(1f), label = "Task summary", transitionSpec = {
                                (slideInVertically(expressiveDefaultSpatialSpec()) { it / 2 } + fadeIn(expressiveEffectsSpec())) togetherWith
                                    (slideOutVertically(expressiveEffectsSpec()) { -it / 2 } + fadeOut(tween(90)))
                            }) { text -> Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium,
                                color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            IconButton(onClick = onToggle, modifier = Modifier.size(TaskUiSizes.TOUCH_TARGET)) {
                                Icon(Icons.Default.Remove, stringResource(R.string.ui_collapse_task_list), Modifier.size(TaskUiSizes.MIN_ICON), tint = scheme.onSurfaceVariant)
                            }
                        }
                        val presentation = TodoPanel.presentation(todos, showCompleted)
                        Column(Modifier.padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            presentation.activeRows.forEachIndexed { position, row ->
                                key(row.index, row.todo.content) {
                                    TaskRow(row.todo, row.index, first = position == 0,
                                        last = position == presentation.activeRows.lastIndex && presentation.completedCount == 0,
                                        changed = row.index in changed, changeId = changeId, busy = busy)
                                }
                            }
                            if (presentation.completedCount > 0) {
                                val completedToggleLabel = stringResource(
                                    if (showCompleted) R.string.ui_collapse_task_list else R.string.ui_expand_task_list)
                                Row(Modifier.fillMaxWidth()
                                    .heightIn(min = TaskUiSizes.TOUCH_TARGET)
                                    .clip(RoundedCornerShape(
                                        topStart = if (presentation.activeRows.isEmpty()) 14.dp else 5.dp,
                                        topEnd = if (presentation.activeRows.isEmpty()) 14.dp else 5.dp,
                                        bottomStart = if (presentation.completedRows.isEmpty()) 14.dp else 5.dp,
                                        bottomEnd = if (presentation.completedRows.isEmpty()) 14.dp else 5.dp))
                                    .background(scheme.surfaceContainerLowest)
                                    .clickable(role = Role.Button, onClickLabel = completedToggleLabel) {
                                        showCompleted = !showCompleted
                                    }
                                    .padding(start = TaskUiSizes.ROW_START, end = 10.dp, top = 6.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(TaskUiSizes.STATUS_GAP)) {
                                    Box(Modifier.size(TaskUiSizes.STATUS_SLOT), contentAlignment = Alignment.Center) {
                                        Box(Modifier.size(taskStatusGlyphSize(TodoItem.Status.COMPLETED))
                                            .background(success, CircleShape), contentAlignment = Alignment.Center) {
                                            Icon(Icons.Filled.Check, null, Modifier.size(TaskUiSizes.MIN_ICON), tint = scheme.surface)
                                        }
                                    }
                                    Text(stringResource(R.string.ui_todo_completed_count, presentation.completedCount),
                                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f))
                                    Icon(if (showCompleted) Icons.Filled.Remove else Icons.Filled.Add, null,
                                        Modifier.size(TaskUiSizes.MIN_ICON), tint = scheme.onSurfaceVariant)
                                }
                            }
                            presentation.completedRows.forEachIndexed { position, row ->
                                key(row.index, row.todo.content) {
                                    TaskRow(row.todo, row.index, first = false,
                                        last = position == presentation.completedRows.lastIndex,
                                        changed = row.index in changed, changeId = changeId, busy = busy)
                                }
                            }
                        }
                    }
                }
                if (panelAbove) Spacer(Modifier.height(8.dp))
            }
        }
    }

    val pill: @Composable () -> Unit = {
        val toggleLabel = stringResource(if (expanded) R.string.ui_collapse_task_list else R.string.ui_expand_task_list)
        val title = stringResource(R.string.ui_task_list)
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        var lifted by remember { mutableStateOf(false) }
        // Squish on press, rise while dragged, square off a little while open.
        val scale = animateFloatAsState(when { lifted -> 1.08f; pressed -> .93f; else -> 1f }, expressiveSpatialSpec(), label = "Task pill scale")
        // The curve settles without overshoot; a bouncy corner reads as the pill wobbling.
        val corner by animateDpAsState(if (expanded) 14.dp else 20.dp,
            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow), label = "Task pill corner")
        val elevation by animateDpAsState(if (lifted) 10.dp else 3.dp, expressiveEffectsSpec(), label = "Task pill elevation")
        val edge by animateColorAsState(if (expanded) scheme.primary.copy(alpha = .8f) else scheme.outline.copy(alpha = .45f),
            expressiveEffectsSpec(), label = "Task pill edge")
        val shape = RoundedCornerShape(corner)
        Box(Modifier.size(with(density) { pillSize.width.toDp() }, with(density) { pillSize.height.toDp() })
            .pointerInput(Unit) { detectDragGestures(onDragStart = { lifted = true; dragStart() }, onDragEnd = { lifted = false; dragEnd() },
                onDragCancel = { lifted = false; dragEnd() }, onDrag = { change, delta -> change.consume(); dragMove(delta) }) }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onToggle)
            .clearAndSetSemantics {
                contentDescription = title
                stateDescription = "$summary. $label"
                role = Role.Button
                onClick(label = toggleLabel) { onToggle(); true }
            },
            contentAlignment = Alignment.Center) {
            Surface(Modifier.fillMaxSize().graphicsLayer { scaleX = scale.value; scaleY = scale.value }
                .border(1.dp, edge, shape),
                shape = shape, color = scheme.surfaceContainerHighest, shadowElevation = elevation) {
                Row(Modifier.padding(start = 5.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TaskRing(progress, done, total, allDone, finishedTask, bump)
                    AnimatedContent(label, Modifier.weight(1f), label = "Task pill label", transitionSpec = {
                        (slideInVertically(expressiveDefaultSpatialSpec()) { it } + fadeIn(expressiveEffectsSpec())) togetherWith
                            (slideOutVertically(expressiveEffectsSpec()) { -it } + fadeOut(tween(90))) using
                            SizeTransform(clip = true) { _, _ -> sizeSpec }
                    }) { text ->
                        Text(text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium,
                            color = if (allDone || finishedTask) success else scheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    // Measure pill and panel in one pass so a growing panel never nudges a dragged pill sideways.
    Layout(content = { Box { if (showPanel) panel() }; Box { if (showPill) pill() } }) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val panelPlaceable = measurables[0].measure(loose)
        val pillPlaceable = measurables[1].measure(loose)
        val w = constraints.constrainWidth(maxOf(panelPlaceable.width, pillPlaceable.width))
        val h = constraints.constrainHeight(panelPlaceable.height + pillPlaceable.height)
        layout(w, h) {
            panelPlaceable.place(w - panelPlaceable.width, if (panelAbove) 0 else pillPlaceable.height)
            pillPlaceable.place(pillOffset(w), if (panelAbove) panelPlaceable.height else 0)
        }
    }
}

/** A finished task the pill names for a moment; [id] makes a repeat name start over. */
internal data class TaskAnnouncement(val text: String, val id: Int)

private enum class RingFace { PROGRESS, JUST_FINISHED, ALL_DONE }

/**
 * Wavy ring that fills as tasks finish, with the count inside. Each update
 * bounces it and sends a ring of color outward; a finished task pops a check
 * in before the count rolls over, and a finished list turns into a check cookie.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskRing(progress: Float, done: Int, total: Int, allDone: Boolean, justFinished: Boolean, bump: Int) {
    val scheme = MaterialTheme.colorScheme
    val success = LocalStatusColors.current.success
    val bounce = remember { Animatable(1f) }
    val burst = remember { Animatable(1f) }
    val twist = remember { Animatable(0f) }
    LaunchedEffect(bump) {
        if (bump == 0) return@LaunchedEffect
        kotlinx.coroutines.coroutineScope {
            launch {
                bounce.animateTo(1.22f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessHigh))
                bounce.animateTo(1f, spring(dampingRatio = .38f, stiffness = Spring.StiffnessMediumLow))
            }
            launch { burst.snapTo(0f); burst.animateTo(1f, tween(650, easing = androidx.compose.animation.core.LinearOutSlowInEasing)) }
            // The ring winds back a little and springs forward as it fills.
            launch { twist.snapTo(-50f); twist.animateTo(0f, spring(dampingRatio = .45f, stiffness = Spring.StiffnessLow)) }
        }
    }
    val face = when { allDone && !justFinished -> RingFace.ALL_DONE; justFinished -> RingFace.JUST_FINISHED; else -> RingFace.PROGRESS }
    val accent = if (justFinished || allDone) success else scheme.primary
    Box(Modifier.size(RING), contentAlignment = Alignment.Center) {
        // A ring of color that rises out of the dial and fades on every update.
        Box(Modifier.size(RING).graphicsLayer {
            val p = burst.value
            val grow = 1f + .55f * p
            scaleX = grow; scaleY = grow
            alpha = if (p >= 1f) 0f else (1f - p) * .6f
        }.border(2.dp, accent, CircleShape))
        Box(Modifier.size(RING).graphicsLayer { scaleX = bounce.value; scaleY = bounce.value }, contentAlignment = Alignment.Center) {
            AnimatedContent(face, label = "Task ring", transitionSpec = {
                (scaleIn(expressiveSpatialSpec(), initialScale = .3f) + fadeIn(expressiveEffectsSpec())) togetherWith
                    (scaleOut(tween(140), targetScale = .6f) + fadeOut(tween(120)))
            }) { state ->
                when (state) {
                    RingFace.ALL_DONE -> Box(Modifier.size(RING).background(success, MaterialShapes.Cookie9Sided.toShape()),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Check, null, Modifier.size(TaskUiSizes.MIN_ICON), tint = scheme.surface)
                    }
                    RingFace.JUST_FINISHED -> Box(Modifier.size(RING), contentAlignment = Alignment.Center) {
                        com.androidharness.app.ui.common.AppCircularProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxSize(),
                            color = success, trackColor = androidx.compose.ui.graphics.Color.Transparent)
                        Box(Modifier.size(TaskUiSizes.STATUS_SLOT).background(success, CircleShape),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Check, null, Modifier.size(TaskUiSizes.MIN_ICON), tint = scheme.surface)
                        }
                    }
                    RingFace.PROGRESS -> Box(Modifier.size(RING), contentAlignment = Alignment.Center) {
                        // No track ring: only the colored progress arc and
                        // count show on the pill.
                        com.androidharness.app.ui.common.AppCircularProgressIndicator(progress = { progress },
                            modifier = Modifier.fillMaxSize().graphicsLayer { rotationZ = twist.value },
                            color = scheme.primary, trackColor = androidx.compose.ui.graphics.Color.Transparent)
                        AnimatedContent(done, label = "Task ring count", transitionSpec = {
                            (slideInVertically(expressiveDefaultSpatialSpec()) { it } + fadeIn(expressiveEffectsSpec())) togetherWith
                                (slideOutVertically(expressiveEffectsSpec()) { -it } + fadeOut(tween(90)))
                        }) { count ->
                            val countSp = taskRingCountSp(count, total)
                            Text("$count/$total",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = countSp.sp, lineHeight = (countSp + 1).sp),
                                fontWeight = FontWeight.SemiBold, color = scheme.onSurface,
                                maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskRow(todo: TodoItem, index: Int, first: Boolean, last: Boolean, changed: Boolean, changeId: Int, busy: Boolean = true) {
    val scheme = MaterialTheme.colorScheme
    val success = LocalStatusColors.current.success
    val displayStatus = taskDisplayStatus(todo.status, busy)
    val calmBlocked = !busy && todo.status == TodoItem.Status.BLOCKED
    val stale = displayStatus != todo.status && !calmBlocked
    val status = when {
        stale -> stringResource(R.string.goal_state_stopped)
        calmBlocked && taskOwnerIsUser(todo.owner) ->
            stringResource(R.string.ui_waiting_for_your_answer)
        calmBlocked -> stringResource(R.string.ui_paused)
        else -> stringResource(when (todo.status) {
            TodoItem.Status.COMPLETED -> R.string.ui_completed
            TodoItem.Status.IN_PROGRESS -> R.string.ui_in_progress
            TodoItem.Status.PENDING -> R.string.ui_pending
            TodoItem.Status.BLOCKED -> R.string.ui_blocked
            TodoItem.Status.DEFERRED -> R.string.ui_deferred
        })
    }
    val parkedDetail = if (todo.status.parked) {
        taskParkedDetail(todo, stringResource(R.string.ui_next))
    } else ""
    val base = when (displayStatus) {
        TodoItem.Status.IN_PROGRESS -> scheme.secondaryContainer
        TodoItem.Status.BLOCKED -> scheme.tertiaryContainer
        else -> scheme.surfaceContainerLowest
    }
    // A changed row glows and pops, then settles into its normal color.
    val glow = remember { androidx.compose.animation.Animatable(base) }
    val pop = remember { Animatable(1f) }
    LaunchedEffect(changeId, changed) {
        if (changed) {
            glow.snapTo(scheme.primaryContainer)
            pop.snapTo(.94f)
            pop.animateTo(1f, expressiveSpatialSpec())
        }
        glow.animateTo(base, tween(1200))
    }
    LaunchedEffect(base) { glow.animateTo(base, tween(300)) }
    val rise = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(40L + index.coerceAtMost(6) * 45L)
        rise.animateTo(1f, expressiveDefaultSpatialSpec())
    }
    val lift = with(LocalDensity.current) { 14.dp.toPx() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TaskUiSizes.STATUS_GAP),
        modifier = Modifier.fillMaxWidth()
            .graphicsLayer {
                // Scale from the left edge: a center origin inset each row's
                // icon/text column by a different amount while rows staggered
                // in, which read as misaligned rows.
                transformOrigin = TransformOrigin(0f, .5f)
                val p = rise.value
                alpha = p.coerceIn(0f, 1f)
                translationY = (1f - p) * lift
                scaleX = pop.value * (.94f + .06f * p)
                scaleY = pop.value * (.94f + .06f * p)
            }
            .clip(RoundedCornerShape(topStart = if (first) 14.dp else 5.dp, topEnd = if (first) 14.dp else 5.dp,
                bottomStart = if (last) 14.dp else 5.dp, bottomEnd = if (last) 14.dp else 5.dp))
            .background(glow.value)
            .padding(start = TaskUiSizes.ROW_START, end = 10.dp, top = 6.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) {
                stateDescription = if (parkedDetail.isBlank()) status else "$status. $parkedDetail"
            },
    ) {
        // Fixed 24dp status slot for every state, glyph centered in it, so
        // the icon column and the text column never move between rows or
        // across a status change. AnimatedContent gets the slot size too:
        // wrap-content sizing let it animate 22<->24dp and shift the glyph.
        Box(Modifier.size(TaskUiSizes.STATUS_SLOT), contentAlignment = Alignment.Center) {
            AnimatedContent(displayStatus, Modifier.size(TaskUiSizes.STATUS_SLOT),
                contentAlignment = Alignment.Center, label = "Task status", transitionSpec = {
                (scaleIn(expressiveSpatialSpec(), initialScale = .3f) + fadeIn(expressiveEffectsSpec())) togetherWith
                    (scaleOut(tween(120), targetScale = .5f) + fadeOut(tween(100)))
            }) { state ->
                when (state) {
                    TodoItem.Status.COMPLETED -> Box(Modifier.size(taskStatusGlyphSize(state)).background(success, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Check, null, Modifier.size(TaskUiSizes.MIN_ICON), tint = scheme.surface)
                    }
                    // Filled play at an overshoot fraction: the outlined
                    // triangle at 0.9 of the slot was ~10dp wide and read as
                    // a speck beside the pending ring.
                    TodoItem.Status.IN_PROGRESS -> MorphingStatusBadge(WorkState.Running, Icons.Filled.PlayArrow,
                        size = taskStatusGlyphSize(state), showOutcome = false,
                        iconFraction = TaskUiSizes.PLAY_ICON_FRACTION)
                    TodoItem.Status.PENDING -> Box(Modifier.size(taskStatusGlyphSize(state)).border(1.5.dp, scheme.outline, CircleShape))
                    TodoItem.Status.BLOCKED -> Icon(Icons.Outlined.Block, null, Modifier.size(taskStatusGlyphSize(state)), tint = scheme.tertiary)
                    TodoItem.Status.DEFERRED -> Icon(Icons.Outlined.Pause, null, Modifier.size(taskStatusGlyphSize(state)), tint = scheme.onSurfaceVariant)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(todo.content, style = MaterialTheme.typography.bodySmall,
                fontWeight = if (displayStatus == TodoItem.Status.IN_PROGRESS) FontWeight.Medium else FontWeight.Normal,
                textDecoration = if (todo.status == TodoItem.Status.COMPLETED) TextDecoration.LineThrough else null,
                color = when (displayStatus) {
                    TodoItem.Status.COMPLETED -> scheme.onSurfaceVariant
                    TodoItem.Status.IN_PROGRESS -> scheme.onSecondaryContainer
                    TodoItem.Status.PENDING -> scheme.onSurface
                    TodoItem.Status.BLOCKED -> scheme.onTertiaryContainer
                    TodoItem.Status.DEFERRED -> scheme.onSurfaceVariant
                },
                maxLines = 4, overflow = TextOverflow.Ellipsis)
            if (parkedDetail.isNotBlank()) {
                Text(parkedDetail, style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
