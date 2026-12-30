package com.androidharness.app.ui.chat

import com.androidharness.app.ui.theme.*
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import com.androidharness.app.artifacts.ArtifactAttachment
import com.androidharness.app.core.response.ChatRichResponse
import com.androidharness.app.core.response.ResponseAttachment
import com.androidharness.app.core.response.RichResponse
import com.androidharness.app.core.response.UserMessageContent
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.androidharness.app.R
import com.androidharness.app.ui.chat.components.ChatAppearance

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.SteeringMode
import com.androidharness.app.ui.chat.components.RunTipHost
import com.androidharness.app.ui.settings.settingsTarget
import com.androidharness.app.data.audio.TtsError
import com.androidharness.app.data.audio.TtsPhase
import com.androidharness.app.ui.common.TtsTermsDialog
import com.androidharness.app.ui.common.RumbleFlow
import com.androidharness.app.ui.common.rememberRumble
import com.androidharness.app.ui.common.rememberRumbleFlow
import com.androidharness.app.data.RumbleCue
import com.androidharness.app.ui.common.rumbleStyle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.outlined.ForkRight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import com.androidharness.app.ui.common.SwipeDismissibleSnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.androidharness.app.ui.common.formatTokenCount
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.LaunchedEffect
import android.widget.Toast
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.androidharness.app.agent.AgentMode
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.androidharness.app.core.Role
import com.androidharness.app.core.ChatMessage
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.androidharness.app.ui.chat.components.AgentStatusBar
import com.androidharness.app.ui.chat.components.ApprovalCard
import com.androidharness.app.ui.chat.components.AssistantText
import com.androidharness.app.ui.chat.components.EmptyState
import com.androidharness.app.ui.chat.components.EnvSheet
import com.androidharness.app.ui.chat.components.EnvironmentInstallCard
import com.androidharness.app.ui.chat.components.MainHeader
import com.androidharness.app.ui.chat.components.MessageComposer
import com.androidharness.app.ui.chat.components.ModelPickerSheet
import com.androidharness.app.ui.chat.components.PlanApprovalCard
import com.androidharness.app.ui.chat.components.QuestionCard
import com.androidharness.app.skills.slashInvokedSkillName
import com.androidharness.app.skills.slashSkillInstruction
import com.androidharness.app.ui.chat.components.CompactionBanner
import com.androidharness.app.ui.chat.components.CompactionResultCard
import com.androidharness.app.ui.chat.components.CompactionNoticeLine
import com.androidharness.app.ui.chat.components.MentionSuggestions
import com.androidharness.app.ui.chat.components.SkillsPickerSheet
import com.androidharness.app.ui.chat.components.SkillUsedBadge
import com.androidharness.app.ui.chat.components.SlashSuggestions
import com.androidharness.app.ui.chat.components.SubagentCard
import com.androidharness.app.ui.chat.components.SubagentPagerCard
import com.androidharness.app.ui.chat.components.ThinkingBlock
import com.androidharness.app.ui.chat.components.ToolCallCard
import com.androidharness.app.ui.chat.components.ToolGroupCard
import com.androidharness.app.ui.chat.components.TurnActivityCard
import com.androidharness.app.ui.chat.components.UserBubble
import com.androidharness.app.ui.chat.components.WebPreviewSheet
import com.androidharness.app.browser.BrowserToolActivity
import com.androidharness.app.ui.common.formatRelativeTime
import com.androidharness.app.ui.common.formatDuration
import com.androidharness.app.ui.files.DiffStatText
import com.androidharness.app.ui.github.GitHubWorkspaceDialog
import com.androidharness.app.ui.settings.ProviderManagerSheet
import com.androidharness.app.ui.theme.HarnessMono
import com.androidharness.app.ui.theme.fastEffectsSpec
import com.androidharness.app.ui.theme.motionBlur
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.IconButton
import androidx.compose.material.icons.outlined.Edit
import com.androidharness.app.ui.common.TextButton

/**
 * The chat screen. All visual components live in `ui/chat/components/`; this file
 * owns state wiring, dialogs, and the message list assembly.
 */
@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
fun ChatScreen(
    viewModel: ChatViewModel,
    onOpenDrawer: () -> Unit,
    onOpenFile: (path: String, line: Int?) -> Unit,
    onNewChat: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenFiles: () -> Unit = {},
    onOpenSubagent: (toolCallId: String) -> Unit,
    onOpenSettings: () -> Unit = {},
    onNavigateToSession: (sessionId: String) -> Unit = {},
    searchMessageId: String? = null,
    onSelectSection: (com.androidharness.app.data.ConversationKind) -> Unit = {},
    onNavigateToMessage: (String, String?) -> Unit = { sid, _ -> onNavigateToSession(sid) },
) {
    ChatAppearance {
        // Start from the canvas the previous screen was showing; the bare default would paint
        // one frame without it while the settings flow catches up.
        val appearance by viewModel.container.settings.settings.collectAsStateWithLifecycle(initialValue = remember {
            AppSettings(harnessCanvas = com.androidharness.app.ui.theme.HarnessCanvasMemory.settings ?: com.androidharness.app.data.HarnessCanvasSettings())
        })
        val conversation by viewModel.state.collectAsStateWithLifecycle()
        com.androidharness.app.ui.theme.HarnessCanvasBackdrop(appearance.harnessCanvas, conversation.conversation.isChat, Modifier.fillMaxSize()) {
        ChatScreenContent(viewModel, onOpenDrawer, onOpenFile, onNewChat, onOpenTerminal,
            onOpenFiles, onOpenSubagent, onOpenSettings, onNavigateToSession, searchMessageId, onSelectSection, onNavigateToMessage)
        }
    }
}

/** Own restart scope for the 64 ms activity tick. */
@Composable
private fun LiveAgentStatusBar(
    state: ChatUiState,
    hasStreamingThinking: Boolean,
    streamingTextBlank: Boolean,
    hasStreamingText: Boolean,
    runActivityState: androidx.compose.runtime.State<com.androidharness.app.agent.RunActivity?>,
    currentActionState: androidx.compose.runtime.State<String?>,
    onLoopBreakerAction: (com.androidharness.app.agent.LoopBreakerAction) -> Unit,
) {
    var lastToolShape by remember { mutableStateOf<com.androidharness.app.ui.common.LogoShape?>(null) }
    val runningCall = state.runningCalls.lastOrNull()
    LaunchedEffect(runningCall?.id, state.busy) {
        if (runningCall != null) lastToolShape = com.androidharness.app.ui.chat.components.toolLogoShape(runningCall)
        else if (!state.busy) lastToolShape = null
    }
    val statusShape = com.androidharness.app.ui.chat.components.codeLogoShape(
        runningCall = runningCall,
        waiting = state.pendingApproval != null || state.pendingQuestion != null,
        drafting = state.codeDrafts.values.any { it.stage == com.androidharness.app.agent.CodeDraftStage.GENERATING },
        thinking = hasStreamingThinking && streamingTextBlank,
        writing = hasStreamingText,
        lastTool = lastToolShape.takeIf { state.currentToolAction != null },
    )
    AgentStatusBar(
        action = currentActionState.value,
        busy = state.busy,
        shape = statusShape,
        activity = runActivityState.value,
        stallReport = state.stallReport,
        stateKey = "run-status:${state.sessionId}:${state.currentTurnId ?: state.stallReport?.turnStartedAt ?: "idle"}",
        onLoopBreakerAction = onLoopBreakerAction,
    )
}

@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private fun ChatScreenContent(
    viewModel: ChatViewModel,
    onOpenDrawer: () -> Unit,
    onOpenFile: (path: String, line: Int?) -> Unit,
    onNewChat: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenFiles: () -> Unit = {},
    onOpenSubagent: (toolCallId: String) -> Unit,
    onOpenSettings: () -> Unit = {},
    onNavigateToSession: (sessionId: String) -> Unit = {},
    searchMessageId: String? = null,
    onSelectSection: (com.androidharness.app.data.ConversationKind) -> Unit = {},
    onNavigateToMessage: (String, String?) -> Unit = { sid, _ -> onNavigateToSession(sid) },
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    // Keep streaming text out of the root state snapshot. A 64 ms flush
    // changes only this narrow State, so ChatScreenContent does not
    // recompose end to end; the live bubble and small derived readers below
    // subscribe to it directly. Lazy list content and its derived lookup
    // maps still use one snapshot for everything else.
    // Activity ticks ride the same 64 ms flush as text/thinking:
    // RunManager mutates runActivity output/thinking chars and the
    // ViewModel derives currentAction from it. Strip all four volatile
    // fields from root state; narrow States below feed only the live
    // bubble, thinking item, and status bar.
    val state = remember(viewModel) {
        viewModel.state.map {
            it.copy(streamingText = null, streamingThinking = null,
                runActivity = null, currentAction = null)
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value.copy(
        streamingText = null, streamingThinking = null,
        runActivity = null, currentAction = null)).value
    val streamingTextState = remember(viewModel) {
        viewModel.state.map { it.streamingText }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value.streamingText)
    val streamingThinkingState = remember(viewModel) {
        viewModel.state.map { it.streamingThinking }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value.streamingThinking)
    val runActivityState = remember(viewModel) {
        viewModel.state.map { it.runActivity }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value.runActivity)
    val currentActionState = remember(viewModel) {
        viewModel.state.map { it.currentAction }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.state.value.currentAction)
    val hasStreamingText by remember { derivedStateOf { streamingTextState.value != null } }
    val streamingTextBlank by remember { derivedStateOf { streamingTextState.value.isNullOrBlank() } }
    val hasStreamingThinking by remember { derivedStateOf { !streamingThinkingState.value.isNullOrBlank() } }
    val subagentResults by remember(state.sessionId) {
        state.sessionId?.let { sid -> viewModel.container.runManager.subagents.forSession(sid)
            .map { list -> list.associate { it.id to (it.status to it.output) } }.distinctUntilChanged() }
            ?: kotlinx.coroutines.flow.flowOf(emptyMap())
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    // A turn's subagents settle into one card once every one of them has stopped; the floating popup covers them until then.
    val finishedSubagentsByTurn by remember(state.sessionId) {
        state.sessionId?.let { sid -> viewModel.container.runManager.subagents.forSession(sid)
            .map { list -> list.groupBy { it.turnId }.filterValues { runs -> runs.none { it.status.active } } }.distinctUntilChanged() }
            ?: kotlinx.coroutines.flow.flowOf(emptyMap())
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val globalSettings by viewModel.container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val savedAnswerIds by remember(state.sessionId) {
        state.sessionId?.let { viewModel.container.sessions.savedAnswerIds(it) } ?: kotlinx.coroutines.flow.flowOf(emptySet())
    }.collectAsStateWithLifecycle(initialValue = emptySet())
    val conversationStart = state.conversationReady && !state.isLoadingMessages &&
        state.messages.isEmpty() && !state.busy && !hasStreamingText
    val showChatStartControls = state.conversation.isChat && conversationStart
    var addingStartWorkspace by remember { mutableStateOf(false) }
    // The system folder picker for the add sheet's "System picker" choice.
    val startFolderPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) viewModel.addStartFolder(uri)
    }
    if (addingStartWorkspace) {
        com.androidharness.app.ui.common.AddWorkspaceDialog(viewModel.container,
            onDismiss = { addingStartWorkspace = false },
            onPickSaf = {
                addingStartWorkspace = false
                startFolderPicker.launch(null)
            },
            onSelected = viewModel::chooseStartWorkspace,
            activateWorkspace = state.sessionId == null)
    }
    // Code gets a workspace picker in the same place, with a way to add another workspace.
    val startWorkspaces by remember(state.conversation.isChat) {
        if (state.conversation.isChat) kotlinx.coroutines.flow.flowOf(emptyList()) else viewModel.workspaces
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val startProject by remember(state.sessionId, state.conversation.isChat) {
        if (state.conversation.isChat) kotlinx.coroutines.flow.flowOf(null)
        else viewModel.container.workspace.workProjectForChat(state.sessionId)
    }.collectAsStateWithLifecycle(initialValue = null)
    val startSelection by remember(state.sessionId, state.conversation.isChat) {
        if (state.conversation.isChat) kotlinx.coroutines.flow.flowOf(null)
        else viewModel.container.workspace.selectionForChat(state.sessionId)
    }.collectAsStateWithLifecycle(initialValue = null)
    // Project chats and multi-folder chats keep their own access, edited from the workspace sheet.
    val showCodeWorkspacePicker = !state.conversation.isChat && conversationStart && startWorkspaces.isNotEmpty() &&
        startProject == null && (startSelection?.grants?.size ?: 1) <= 1
    val effectiveImageFrequency = com.androidharness.app.core.ChatExperience
        .effectiveImageFrequency(state.conversation.imageFrequency, globalSettings.chatImageFrequency)
    var showCodeHandoff by remember(state.sessionId) { mutableStateOf(false) }
    val codeHandoff = remember(state.conversation.isChat, state.messages) {
        if (state.conversation.isChat) com.androidharness.app.core.ChatExperience.codeHandoffOffer(state.messages) else null
    }
    if (showCodeHandoff) {
        val projects by viewModel.container.workspace.projects.collectAsStateWithLifecycle(initialValue = emptyList())
        com.androidharness.app.ui.chat.components.ChatCodeHandoffSheet(
            projects = projects, initialProjectId = viewModel.activeWorkspace.value?.id,
            enabled = !state.busy && !state.conversationSaving,
            onDismiss = { showCodeHandoff = false },
            onContinue = { projectId -> viewModel.continueInCode(projectId); showCodeHandoff = false })
    }
    val ttsState by viewModel.container.tts.state.collectAsStateWithLifecycle()
    var ttsTermsError by remember { mutableStateOf<TtsError?>(null) }
    LaunchedEffect(Unit) {
        viewModel.container.tts.errors.collect { error ->
            if (error.termsRequired) ttsTermsError = error
            else Toast.makeText(uiContext, error.message, Toast.LENGTH_LONG).show()
        }
    }
    ttsTermsError?.let { TtsTermsDialog(it) { ttsTermsError = null } }
    val webPreviewAvailable by viewModel.webPreviewAvailable.collectAsStateWithLifecycle()
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_START) {
        viewModel.refreshWebPreviewSources()
    }
    val desktopLayout = com.androidharness.app.ui.LocalDesktopLayout.current
    val currentProject by viewModel.activeWorkspace.collectAsStateWithLifecycle(initialValue = null)
    var githubProject by remember { mutableStateOf<Pair<String, String>?>(null) }
    val listState = rememberChatListState()
    val snackbar = remember { SnackbarHostState() }
    var showContext by remember { mutableStateOf(false) }
    var showResumePrompt by rememberSaveable { mutableStateOf(false) }
    var showStallTimeout by rememberSaveable { mutableStateOf(false) }

    githubProject?.let { (id, name) ->
        GitHubWorkspaceDialog(viewModel.container, id, name,
            onOpenSettings = {
                viewModel.container.pendingSettingsScroll.value = "github"
                onOpenSettings()
            }, onDismiss = { githubProject = null }, sessionId = state.sessionId)
    }
    var activeModelPickerTarget by remember { mutableStateOf<ModelSelectionTarget?>(null) }
    var activeProviderManagerTarget by remember { mutableStateOf<ModelSelectionTarget?>(null) }
    var providerControlRoute by remember { mutableStateOf<Pair<com.androidharness.app.llm.ProviderConfig?, ModelSelectionTarget>?>(null) }
    var addProviderInitially by remember { mutableStateOf(false) }
    var showFallbacks by rememberSaveable { mutableStateOf(false) }
    var fallbackProviderId by rememberSaveable { mutableStateOf<String?>(null) }
    val showModelPicker = activeModelPickerTarget != null
    val showProviderManager = activeProviderManagerTarget != null || providerControlRoute != null
    var showWebPreview by remember { mutableStateOf(false) }
    var webPreviewUrl by remember { mutableStateOf<String?>(null) }
    val imageSources = remember(state.messages) {
        com.androidharness.app.core.ChatActivityPresentation.imageSources(state.messages)
    }
    val responseImages = remember(state.messages, state.conversation.isChat) {
        if (state.conversation.isChat) com.androidharness.app.core.ChatResponseImages.available(state.messages) else null
    }
    var viewerImageUrl by remember { mutableStateOf<String?>(null) }
    viewerImageUrl?.let { imageUrl ->
        com.androidharness.app.ui.chat.components.ImageViewerDialog(
            imageUrl = imageUrl,
            sourceUrl = imageSources[imageUrl],
            onDismiss = { viewerImageUrl = null },
            onOpenSource = { source -> viewerImageUrl = null; webPreviewUrl = source; showWebPreview = true },
        )
    }
    fun watchBrowser(target: String?) {
        webPreviewUrl = target ?: viewModel.container.browser.getActiveUrl()?.takeUnless { it == "about:blank" }
        showWebPreview = true
    }
    val browserTargets = remember(state.messages) { BrowserToolActivity.targets(state.messages) }
    val latestBrowserActivity = remember(state.messages, state.runningCalls, state.pendingApproval, browserTargets) {
        val call = state.runningCalls.lastOrNull { BrowserToolActivity.isBrowserTool(it.name) }
            ?: state.messages.flatMap { it.toolCalls }.lastOrNull { BrowserToolActivity.isBrowserTool(it.name) }
        call?.let {
            BrowserToolActivity.from(it, state.messages.lastOrNull { m -> m.role == Role.TOOL && m.toolCallId == it.id },
                state.runningCalls.any { running -> running.id == it.id }, browserTargets[it.id], state.pendingApproval?.call?.id == it.id)
        }
    }
    var slashExpanded by remember { mutableStateOf(false) }
    // The composer carries its own selection so programmatic edits (mention
    // picks, share prefills) move the cursor instead of leaving it where the
    // user last typed. composerText mirrors value.text for the readers.
    var composerValue by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    val composerText = composerValue.text
    // The "/" menu follows the word under the cursor, so a command works anywhere in the message.
    val slashMenu = remember(composerValue.text, composerValue.selection) {
        SlashCommands.menuQuery(composerValue.text, composerValue.selection.end)
    }
    var draftRestored by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.conversationReady) {
        if (state.conversationReady && !draftRestored) {
            if (composerValue.text.isBlank()) composerValue = TextFieldValue(state.conversation.draftText)
            draftRestored = true
        }
    }
    LaunchedEffect(composerText, state.conversationReady, draftRestored, state.sessionId) {
        if (!state.conversationReady || !draftRestored) return@LaunchedEffect
        viewModel.saveDraft(composerText)
    }
    var attachedConceptJson by rememberSaveable(state.sessionId) { mutableStateOf<String?>(null) }
    val attachedConcept = remember(attachedConceptJson) { ArtifactAttachment.decode(attachedConceptJson) }
    var attachedResponseJson by rememberSaveable(state.sessionId) { mutableStateOf<String?>(null) }
    val attachedResponse = remember(attachedResponseJson) { ResponseAttachment.decode(attachedResponseJson) }
    val scheduleKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val sectionFocus = androidx.compose.ui.platform.LocalFocusManager.current
    var scheduleDraft by remember { mutableStateOf<com.androidharness.app.automation.AutomationTask?>(null) }
    var scheduledComposerText by remember { mutableStateOf<String?>(null) }
    var showScheduledList by remember { mutableStateOf(false) }
    var createdScheduleIds by remember { mutableStateOf(setOf<String>()) }
    val automations by viewModel.container.automation.repository.tasks.collectAsStateWithLifecycle()
    val scheduleConnection by viewModel.container.automation.connection.collectAsStateWithLifecycle()
    val scheduleNow by produceState(System.currentTimeMillis()) {
        while (true) { value = System.currentTimeMillis(); delay(60_000) }
    }
    val chatSchedules = automations.filter { task ->
        (state.sessionId != null && task.targetSessionId == state.sessionId || task.id in createdScheduleIds) &&
            (task.enabled || task.activeRun != null) && task.lastStatus != com.androidharness.app.automation.AutomationStatus.CANCELLED
    }
    fun setComposerText(new: String, cursor: Int = new.length) {
        composerValue = TextFieldValue(new, TextRange(cursor.coerceIn(0, new.length)))
    }
    var attachedSkill by remember { mutableStateOf<String?>(null) }
    scheduleDraft?.let { task ->
        com.androidharness.app.ui.automation.ScheduleMessageSheet(viewModel.container, task,
            onDismiss = { scheduleDraft = null; scheduledComposerText = null },
            onSaved = { saved ->
                if (scheduledComposerText != null && composerText == scheduledComposerText) setComposerText("")
                if (saved.targetSessionId == null) createdScheduleIds = createdScheduleIds + saved.id
            })
    }
    if (showScheduledList) androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = { showScheduledList = false },
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(uiContext.getString(R.string.ui_scheduled_messages), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)) {
            items(chatSchedules, key = { it.id }, contentType = { "schedule" }) { task ->
                com.androidharness.app.ui.automation.ScheduledMessageRow(listOf(task), scheduleConnection, scheduleNow) {
                    showScheduledList = false; scheduleDraft = task
                }
            }
        }
    }

    LaunchedEffect(state.sessionId) {
        val sid = state.sessionId ?: return@LaunchedEffect
        viewModel.container.pendingCodeDraft.filterNotNull().collect { draft ->
            if (draft.sessionId == sid && viewModel.container.pendingCodeDraft.compareAndSet(draft, null)) {
                setComposerText(if (composerValue.text.isBlank()) draft.prompt else "${composerValue.text}\n\n${draft.prompt}")
            }
        }
    }

    // Only the chosen, fully loaded regular Chat may claim a share. Outgoing Code
    // screens can remain composed during navigation, so section gating is essential.
    LaunchedEffect(state.sessionId, state.conversationReady, state.conversation.isChat, draftRestored) {
        if (!state.conversationReady || !state.conversation.isChat || !draftRestored) return@LaunchedEffect
        viewModel.container.pendingShare.filterNotNull().collect { share ->
            if (share.isFor(state.sessionId, state.conversation) &&
                viewModel.container.pendingShare.compareAndSet(share, null)) {
                if (!share.text.isNullOrBlank()) {
                    val current = composerValue.text
                    setComposerText(if (current.isBlank()) share.text else "$current\n\n${share.text}")
                }
                share.streams.forEach { viewModel.attachSharedFile(it, share.mime) }
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.container.pendingAgentPrompt.filterNotNull().collect { prompt ->
            viewModel.state.first { it.providers.isNotEmpty() && it.activeProvider != null }
            viewModel.container.pendingAgentPrompt.value = null
            viewModel.send(prompt)
        }
    }

    // Mode switches announce the model they will use when separate
    // planning/execution models are enabled (see Settings, Planning model).
    val toastContext = LocalContext.current
    LaunchedEffect(state.modeToast) {
        state.modeToast?.let {
            Toast.makeText(toastContext, it, Toast.LENGTH_SHORT).show()
            viewModel.clearModeToast()
        }
    }

    state.pendingWorkspaceMcp?.let { prompts ->
        WorkspaceTrustDialog(
            prompts = prompts,
            onContinue = { allowed, trustAll -> viewModel.approveWorkspaceMcp(allowed, trustAll) },
            onNotNow = { viewModel.denyWorkspaceMcp() },
        )
    }

    if (state.showPlanningPromo) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissPlanningPromo() },
            title = { Text(uiContext.getString(R.string.ui_two_models_one_for_planning_one_for)) },
            text = {
                Text(
                    uiContext.getString(R.string.ui_you_can_now_configure_two_models_separately) +
                        uiContext.getString(R.string.ui_and_one_that_takes_over_once_you),
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.dismissPlanningPromo()
                    viewModel.container.pendingSettingsScroll.value = "planning"
                    onOpenSettings()
                }) { Text(uiContext.getString(R.string.ui_configure)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissPlanningPromo() }) { Text(uiContext.getString(R.string.settings_action_close)) }
            },
        )
    }

    if (state.showForkPromo) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissForkPromo() },
            title = { Text(uiContext.getString(R.string.ui_fork_conversation_from_here)) },
            text = {
                Text(
                    uiContext.getString(R.string.ui_forking_branches_this_chat_into_a_new) +
                        uiContext.getString(R.string.ui_the_active_agent_still_retains_all_background),
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.confirmForkFromPromo { newSid -> onNavigateToSession(newSid) }
                }) { Text(uiContext.getString(R.string.ui_fork_chat)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissForkPromo() }) { Text(uiContext.getString(R.string.settings_action_cancel)) }
            },
        )
    }

    if (state.showVoicePromo) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissVoicePromo() },
            title = { Text(uiContext.getString(R.string.ui_voice_speech_input)) },
            text = { Text(uiContext.getString(R.string.settings_voice_promo_body)) },
            confirmButton = {
                // The safe choice comes first: the built-in recognizer needs no
                // account and no key, so someone who only wants to dictate is
                // never pushed into configuring a provider.
                Button(onClick = {
                    viewModel.selectVoiceEngineFromPromo(AppSettings.VOICE_ENGINE_INBUILT)
                }) { Text(uiContext.getString(R.string.settings_voice_promo_device)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    viewModel.dismissVoicePromo()
                    viewModel.container.pendingSettingsScroll.value = "voice"
                    onOpenSettings()
                }) { Text(uiContext.getString(R.string.settings_voice_promo_cloud)) }
            },
        )
    }

    val quoteComposerFocus = com.androidharness.app.ui.LocalComposerFocus.current
    val clipboard = LocalClipboardManager.current
    var actionsMessage by remember { mutableStateOf<ChatMessage?>(null) }
    // True when the pending confirm resends the editor sheet's draft rather than a plain retry.
    var confirmFromDraft by remember { mutableStateOf(false) }
    // Set while the retry choice (same model or another) is open; runs the chosen retry.
    var retryRequest by remember { mutableStateOf<((com.androidharness.app.data.ModelShortcut?) -> Unit)?>(null) }
    // False when the pending retry follows a policy block on the current model.
    var retrySameModelAllowed by remember { mutableStateOf(true) }
    var retryExcludeProviderId by remember { mutableStateOf<String?>(null) }
    var confirmingEdit by remember { mutableStateOf<Pair<ChatMessage, String>?>(null) }
    var confirmingDelete by remember { mutableStateOf<ChatMessage?>(null) }
    var showUndoDialog by remember { mutableStateOf(false) }
    // Chosen checkpoint awaiting confirmation with a per-file preview.
    var confirmRewindTurn by remember { mutableStateOf<String?>(null) }
    var showChatSettings by rememberSaveable(viewModel) { mutableStateOf(false) }
    var showChatAgents by rememberSaveable(viewModel) { mutableStateOf(false) }
    var newAgentId by rememberSaveable(viewModel) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun openHistoryMatch(hit: com.androidharness.app.core.ChatHistoryMatch) {
        scope.launch {
            if (viewModel.container.sessions.session(hit.sessionId) == null) {
                snackbar.showSnackbar(uiContext.getString(R.string.chat_history_unavailable))
            } else onNavigateToMessage(hit.sessionId, hit.messageId)
        }
    }
    var showChatSources by remember(state.sessionId) { mutableStateOf(false) }
    var chatSources by remember(state.sessionId) {
        mutableStateOf<List<com.androidharness.app.core.ChatActivityPresentation.Source>?>(null)
    }

    /** Bookmarks an answer in place, with a snackbar that can take it back. */
    fun toggleSavedAnswer(message: com.androidharness.app.core.ChatMessage) {
        val sessionId = state.sessionId ?: return
        val messageId = message.id ?: return
        val sessions = viewModel.container.sessions
        val wasSaved = messageId in savedAnswerIds
        scope.launch {
            if (wasSaved) sessions.unsaveAnswer(messageId) else sessions.saveAnswer(sessionId, message)
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(
                uiContext.getString(if (wasSaved) R.string.chat_answer_unsaved else R.string.chat_answer_saved),
                actionLabel = uiContext.getString(R.string.ui_undo), duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                if (wasSaved) sessions.saveAnswer(sessionId, message) else sessions.unsaveAnswer(messageId)
            }
        }
    }

    fun chooseChatAgent(agent: com.androidharness.app.data.ChatAgentProfile?) {
        if (agent != null) viewModel.startAgentChat(agent, composerValue.text)
        else viewModel.prepareSectionSwitch(composerValue.text, onNewChat)
    }
    newAgentId?.let { id ->
        val initial = remember(id) { com.androidharness.app.data.ChatAgentProfile(id = id) }
        com.androidharness.app.ui.chat.components.ChatAgentEditor(viewModel.container, initial,
            onDismiss = { newAgentId = null }, onSaved = {
                newAgentId = null
                scope.launch {
                    viewModel.container.settings.settings.first().chatAgents.firstOrNull { it.id == id }?.let(::chooseChatAgent)
                }
            })
    }

    if (showChatAgents) com.androidharness.app.ui.chat.components.ChatAgentsSheet(viewModel.container,
        onDismiss = { showChatAgents = false },
        onStart = { agent -> viewModel.startAgentChat(agent, composerValue.text) { showChatAgents = false } },
        onRegularChat = { viewModel.prepareSectionSwitch(composerValue.text) { showChatAgents = false; onNewChat() } })

    val latestUserTurnId = state.messages.lastOrNull { it.role == Role.USER }?.turnId
    // Follow new content until the reader scrolls away.
    var showJumpToLatest by remember(state.sessionId) { mutableStateOf(false) }
    var unreadWhileAway by remember(state.sessionId) { mutableStateOf(false) }
    var lastAnchoredTurnId by remember(state.sessionId) { mutableStateOf<String?>(null) }
    var searchRevealDone by remember(state.sessionId, searchMessageId) { mutableStateOf(false) }
    var findOpen by remember(state.sessionId) { mutableStateOf(false) }
    var findQuery by remember(state.sessionId) { mutableStateOf("") }
    var findHits by remember(state.sessionId) { mutableStateOf<List<com.androidharness.app.data.MessageHit>>(emptyList()) }
    var findPosition by remember(state.sessionId) { mutableStateOf(0) }
    var findTargetId by remember(state.sessionId) { mutableStateOf<String?>(null) }
    var findRoleFilter by remember(state.sessionId) { mutableStateOf(com.androidharness.app.data.FindRoleFilter.ALL) }
    var findIncludeTools by remember(state.sessionId) { mutableStateOf(false) }
    var findResultsOpen by remember(state.sessionId) { mutableStateOf(false) }
    val activeFindId = if (findOpen) findTargetId else searchMessageId
    // An answer the model pulls back to do more research stays on screen,
    // dimmed, until the new answer starts streaming over it. Without this the
    // reply vanished mid-read and the turn looked cut off.
    var withdrawnDraft by remember(state.sessionId, state.currentTurnId) { mutableStateOf<String?>(null) }
    val lastLiveText = remember(state.sessionId, state.currentTurnId) { arrayOf("") }
    val turnHasFinalAnswer = remember(state.messages, state.currentTurnId, state.conversation.isChat) {
        state.conversation.isChat && state.currentTurnId != null && state.messages.any {
            it.turnId == state.currentTurnId && it.role == Role.ASSISTANT && it.toolCalls.isEmpty() && it.text.isNotBlank()
        }
    }
    val draftBusy by androidx.compose.runtime.rememberUpdatedState(state.busy)
    val draftHasFinal by androidx.compose.runtime.rememberUpdatedState(turnHasFinalAnswer)
    val draftIsChat by androidx.compose.runtime.rememberUpdatedState(state.conversation.isChat)
    LaunchedEffect(state.sessionId, state.currentTurnId) {
        snapshotFlow { streamingTextState.value }.collect { streamed ->
            val liveChatText = if (draftIsChat && draftBusy) streamed.orEmpty() else ""
            if (liveChatText.isNotBlank()) {
                lastLiveText[0] = liveChatText
                if (withdrawnDraft != null) withdrawnDraft = null
            } else if (lastLiveText[0].isNotBlank()) {
                if (draftBusy && !draftHasFinal && lastLiveText[0].length >= KEEP_DRAFT_MIN_CHARS) withdrawnDraft = lastLiveText[0]
                lastLiveText[0] = ""
            }
            if (withdrawnDraft != null && (!draftBusy || draftHasFinal)) withdrawnDraft = null
        }
    }
    // A real drag pauses following until the reader returns to the bottom.
    var pinnedToBottom by remember(state.sessionId) { mutableStateOf(false) }
    // The reader scrolled away on purpose. Only their own return near the
    // bottom or an explicit jump clears this; layout reaching the bottom by
    // itself (a card collapsing, a transient measure) must not re-pin them
    // and then yank them down when content grows again.
    var userAwayFromBottom by remember(state.sessionId) { mutableStateOf(false) }
    var returnToQuestion by remember(state.sessionId) { mutableStateOf(true) }
    var chatWasBusy by remember(state.sessionId) { mutableStateOf(false) }
    val gestureActive = remember { mutableStateOf(false) }
    var mainListDragged by remember(state.sessionId) { mutableStateOf(false) }
    var lastDragTowardBottom by remember(state.sessionId) { mutableStateOf(false) }
    var userReachedBottom by remember(state.sessionId) { mutableStateOf(false) }
    val detailScroll = remember(state.sessionId) { ChatDetailScroll {
        returnToQuestion = false
        pinnedToBottom = false
        mainListDragged = false
        userReachedBottom = false
    } }
    val density = LocalDensity.current
    // Only the unused part of the latest turn is filled, so its question
    // stays anchored during streaming and after a short answer finishes.
    var chatViewportHeight by remember(state.sessionId) { mutableStateOf(0) }
    val chatItemHeights = remember(state.sessionId, latestUserTurnId) { androidx.compose.runtime.mutableStateMapOf<Any, Int>() }
    // Read only inside effects, layout and snapshot flows. It changes with every
    // new line of a streaming answer, and reading it here would recompose the
    // whole screen and restart the scroll effects on each one.
    val chatTrailingSpace = remember(state.sessionId, latestUserTurnId) { androidx.compose.runtime.mutableIntStateOf(0) }
    val isChatList = state.conversation.isChat
    val liveTail = remember(chatTrailingSpace, isChatList) { { if (isChatList) chatTrailingSpace.intValue else 0 } }
    val chatGapPx = with(density) { 12.dp.roundToPx() }
    val chatPaddingPx = with(density) { 48.dp.roundToPx() }
    fun remainingTurnSpace(keys: List<Any>): Int =
        (chatViewportHeight - chatPaddingPx - keys.sumOf { chatItemHeights[it] ?: 0 } - chatGapPx * keys.size).coerceAtLeast(0)
    val previewOffset = with(density) { 64.dp.roundToPx() }
    val hideJumpAt = with(density) { 96.dp.toPx() }
    val userScrollObserver = remember(state.sessionId) {
        UserScrollObserver { deltaY ->
            if (detailScroll.reading) return@UserScrollObserver
            returnToQuestion = false
            pinnedToBottom = false
            // DragInteraction.Start arrives asynchronously; it must not erase
            // the direction already observed on the first pointer movement.
            if (!mainListDragged || deltaY > 0f) userReachedBottom = false
            lastDragTowardBottom = deltaY < 0f
            // Detach in the same input pass, before any layout-driven
            // re-pin can race the drag and resurrect following.
            if (deltaY > 0f && !isAtBottom(listState.layoutInfo, listState.canScrollForward,
                    tolerance = hideJumpAt.toInt(), tail = liveTail())) {
                userAwayFromBottom = true
            }
        }.apply {
            onUserScrollApplied = {
                if (!detailScroll.reading) {
                    if (lastDragTowardBottom &&
                        isAtBottom(listState.layoutInfo, listState.canScrollForward, tolerance = 1, tail = liveTail())) {
                        userReachedBottom = true
                        userAwayFromBottom = false
                    } else if (!lastDragTowardBottom &&
                        !isAtBottom(listState.layoutInfo, listState.canScrollForward,
                            tolerance = hideJumpAt.toInt(), tail = liveTail())) {
                        userAwayFromBottom = true
                    }
                }
            }
        }
    }

    // Filled while the LazyColumn registers its items, so the newest question
    // can be anchored before it has ever been on screen.
    val userItemIndexes = remember(state.sessionId) { HashMap<String, Int>() }
    val searchItemIndex = remember(activeFindId) { mutableStateOf<Int?>(null) }
    val searchTurnId = state.messages.firstOrNull { it.id == activeFindId }?.turnId
    var diffFile by remember { mutableStateOf<Pair<String, String>?>(null) }
    var imagePreview by remember { mutableStateOf<Pair<List<com.androidharness.app.core.ImageRef>, Int>?>(null) }
    diffFile?.let { (turnId, path) ->
        ChatFileDiffSheet(
            path = path,
            loadDiff = { viewModel.fileDiff(turnId, path) },
            onOpenFile = { diffFile = null; onOpenFile(path, null) },
            onDismiss = { diffFile = null },
        )
    }
    imagePreview?.let { (refs, start) ->
        com.androidharness.app.ui.chat.components.ImagePreviewDialog(
            refs = refs,
            startIndex = start,
            dir = viewModel.container.images.imagesDir,
            onDismiss = { imagePreview = null },
        )
    }
    // A preview belongs to the chat it was written in; switching chats closes it.
    LaunchedEffect(state.sessionId) {
        if (state.promptImprovement != null) viewModel.dismissPromptImprovement()
    }
    // A rewrite is preview-only: the sheet hands the text back and the composer
    // decides, so rejecting it leaves the draft untouched.
    state.promptImprovement?.let { preview ->
        com.androidharness.app.ui.chat.components.PromptImprovementSheet(
            preview = preview,
            onAccept = {
                viewModel.acceptPromptImprovement()?.let { improved ->
                    setComposerText(improved)
                    viewModel.saveDraft(improved, immediate = true)
                }
            },
            onRetry = viewModel::retryPromptImprovement,
            onDismiss = viewModel::dismissPromptImprovement,
        )
    }
    LaunchedEffect(showChatSources) {
        if (!showChatSources) return@LaunchedEffect
        chatSources = null
        chatSources = runCatching { viewModel.loadChatSources() }.getOrDefault(emptyList())
    }
    if (showChatSettings) {
        com.androidharness.app.ui.chat.components.ChatSettingsSheet(
            instructions = state.conversation.instructions,
            useGlobalInstructions = state.conversation.useGlobalInstructions,
            globalInstructions = globalSettings.chatInstructions,
            personalization = state.conversation.personalizationEnabled,
            imageFrequency = state.conversation.imageFrequency,
            globalImageFrequency = globalSettings.chatImageFrequency,
            saving = state.conversationSaving,
            saveError = state.chatSettingsError,
            onSave = { text, enabled, frequency, inherit ->
                viewModel.setChatSettings(text, enabled, frequency, inherit, onSaved = { showChatSettings = false })
            },
            onDismiss = { showChatSettings = false },
            onOpenAgents = { showChatSettings = false; showChatAgents = true },
        )
    }
    if (showChatSources) {
        com.androidharness.app.ui.chat.components.ChatSourceLibrarySheet(
            sources = chatSources.orEmpty(),
            loading = chatSources == null,
            onOpen = { url ->
                showChatSources = false
                webPreviewUrl = url
                showWebPreview = true
            },
            onDismiss = { showChatSources = false },
        )
    }
    LaunchedEffect(searchMessageId, state.isLoadingMessages) {
        if (searchMessageId == null || state.isLoadingMessages) return@LaunchedEffect
        if (!viewModel.revealMessage(searchMessageId)) {
            searchRevealDone = true
            lastAnchoredTurnId = state.messages.lastOrNull { it.role == Role.USER }?.turnId
            snackbar.showSnackbar(uiContext.getString(R.string.ui_this_message_is_no_longer_in_the))
            return@LaunchedEffect
        }
        val index = snapshotFlow { searchItemIndex.value }.filterNotNull().first()
        pinnedToBottom = false
        userAwayFromBottom = true
        listState.scrollToItem(index)
        searchRevealDone = true
        // Keep the search result in place; a new message changes the turn id
        // and anchors normally.
        lastAnchoredTurnId = state.messages.lastOrNull { it.role == Role.USER }?.turnId
    }
    LaunchedEffect(findOpen, findQuery, findRoleFilter, findIncludeTools, state.sessionId) {
        if (!findOpen) return@LaunchedEffect
        if (findQuery.isBlank()) {
            findHits = emptyList()
            findPosition = 0
            findTargetId = null
            return@LaunchedEffect
        }
        delay(250)
        val queryAtStart = findQuery
        val toolsAtStart = findIncludeTools
        val roleAtStart = findRoleFilter
        val hits = viewModel.findInConversation(queryAtStart, toolsAtStart, roleAtStart)
        if (findQuery != queryAtStart || findIncludeTools != toolsAtStart || findRoleFilter != roleAtStart) return@LaunchedEffect
        findHits = hits
        findPosition = 0
        findTargetId = hits.firstOrNull()?.messageId
    }
    LaunchedEffect(findOpen, findTargetId, state.isLoadingMessages) {
        if (!findOpen) return@LaunchedEffect
        val target = findTargetId ?: return@LaunchedEffect
        if (state.isLoadingMessages) return@LaunchedEffect
        if (!viewModel.revealMessage(target)) return@LaunchedEffect
        val index = snapshotFlow { searchItemIndex.value }.filterNotNull().first()
        if (index in 0 until listState.layoutInfo.totalItemsCount) {
            pinnedToBottom = false
            returnToQuestion = false
            userAwayFromBottom = true
            listState.animateScrollToItem(index)
        }
    }

    if (showContext) {
        TaskSettingsSheet(state = state, onDismiss = { showContext = false },
            onSave = viewModel::saveTaskControls, onRecoveryChange = viewModel::saveRecoverySettings,
            onResumePrompt = viewModel::saveResumePrompt)
    }
    if (showStallTimeout) {
        com.androidharness.app.ui.settings.StallTimeoutSheet(
            currentSeconds = state.streamStallTimeoutSeconds,
            onPick = { showStallTimeout = false; viewModel.waitLongerAndResume(it) },
            onDismiss = { showStallTimeout = false },
            confirmLabel = androidx.compose.ui.res.stringResource(R.string.stall_timeout_save_resume),
        )
    }
    if (showResumePrompt) {
        val chatPrompt = state.taskControl.resumePrompt
        ResumePromptSheet(
            description = stringResource(R.string.resume_prompt_chat_detail),
            current = com.androidharness.app.agent.RunRecovery.resolvePrompt(chatPrompt, state.resumePrompt),
            fallback = com.androidharness.app.agent.RunRecovery.resolvePrompt(null, state.resumePrompt),
            isCustom = chatPrompt != null,
            resetLabel = stringResource(R.string.resume_prompt_reset_chat),
            onSave = viewModel::saveResumePrompt,
            onDismiss = { showResumePrompt = false },
            onSaveAndResume = if (state.taskControl.resumable && !state.busy) viewModel::resumeWithPrompt else null,
        )
    }
    activeModelPickerTarget?.let { target ->
        val currentProviderId = state.selectedProviderIdFor(target) ?: state.activeProviderId
        val currentModel = state.selectedModelFor(target) ?: state.activeModel
        ModelPickerSheet(
            providers = state.providers,
            activeProviderId = currentProviderId,
            activeModel = currentModel,
            catalogs = state.catalogs,
            onDismiss = { activeModelPickerTarget = null },
            onSelect = { providerId, model ->
                viewModel.selectModelForTarget(target, providerId, model)
            },
            onRefreshCatalog = viewModel::refreshCatalog,
            onAddCustomModel = viewModel::addCustomModel,
            onDeleteCustomModel = viewModel::deleteCustomModel,
            sameModelAcrossChats = state.sameModelAcrossChats.takeIf { state.conversation.agent == null },
            onModelScopeChange = viewModel::setSameModelAcrossChats,
            modelScopeEnabled = state.modelSelectionReady && !state.modelSelectionBusy,
            fallbackSummary = when (state.taskControl.fallbackMode) {
                com.androidharness.app.llm.FallbackMode.OFF -> uiContext.getString(R.string.ui_off_for_this_chat)
                com.androidharness.app.llm.FallbackMode.CUSTOM -> uiContext.getString(R.string.ui_custom_chain_models, (state.taskControl.fallbackOverride?.targets?.size ?: 0).toString())
                com.androidharness.app.llm.FallbackMode.DEFAULT -> if (state.fallbackDefaults.enabled)
                    uiContext.getString(R.string.ui_use_default_models, (state.fallbackDefaults.targets.size).toString()) else uiContext.getString(R.string.ui_use_default_no_chain)
            },
            onEditFallbacks = { fallbackProviderId = currentProviderId; activeModelPickerTarget = null; showFallbacks = true },
            fallbackEditEnabled = !state.busy,
            // Provider management stays in-conversation: a sheet, not a screen.
            onEnableProvider = { id -> scope.launch { viewModel.container.providers.setEnabled(id, true) } },
            onManageProviders = {
                addProviderInitially = false
                activeProviderManagerTarget = target
                activeModelPickerTarget = null
            },
            onAddProvider = {
                addProviderInitially = true
                activeProviderManagerTarget = target
                activeModelPickerTarget = null
            },
            // After user_blocked the picker must not offer the
            // restricted provider back: any model on it re-enters
            // the append/resume gate loop.
            excludeProviderId = PausedReason.restrictedProviderId(
                state.taskControl.reason,
                state.taskControl.provider?.id, state.activeProviderId),
        )
    }
    if (showFallbacks) com.androidharness.app.ui.settings.FallbackEditorSheet(
        container = viewModel.container, defaultPolicy = state.fallbackDefaults,
        chatMode = state.taskControl.fallbackMode, customPolicy = state.taskControl.fallbackOverride,
        selectedProviderId = fallbackProviderId ?: state.activeProviderId,
        onDismiss = { showFallbacks = false }, onSave = viewModel::saveFallbacks,
    )
    if (state.showSkillsSheet) {
        SkillsPickerSheet(
            skills = state.skills,
            onDismiss = viewModel::dismissSkillsSheet,
            onPick = { skill ->
                viewModel.dismissSkillsSheet()
                attachedSkill = skill.name
                setComposerText("")
                slashExpanded = false
            },
        )
    }
    if (state.showEnvSheet) {
        EnvSheet(
            container = viewModel.container,
            onDismiss = viewModel::dismissEnvSheet,
        )
    }
    providerControlRoute?.let { route ->
        com.androidharness.app.ui.settings.ProviderControlsSheet(viewModel.container, route.first) {
            providerControlRoute = null; activeProviderManagerTarget = route.second
        }
    }
    activeProviderManagerTarget?.let { target ->
        ProviderManagerSheet(
            onControls = { config -> activeProviderManagerTarget = null; providerControlRoute = config to target },
            onGlobalProxy = { activeProviderManagerTarget = null; providerControlRoute = null to target },
            providers = state.providers,
            addProviderInitially = addProviderInitially,
            activeProviderId = state.selectedProviderIdFor(target) ?: state.activeProviderId,
            apiKeys = viewModel::providerApiKeys,
            onDismiss = { activeProviderManagerTarget = null },
            onSetActive = { providerId ->
                viewModel.selectProviderForTarget(target, providerId)
            },
            onDelete = { id -> viewModel.container.providers.delete(id) },
            catalogs = state.catalogs,
            onRefreshCatalog = viewModel::refreshCatalog,
            onEnabledChange = { id, enabled -> viewModel.container.providers.setEnabled(id, enabled) },
            onMove = { id, direction, visible -> scope.launch { viewModel.container.providers.move(id, direction, visible) } },
            onSave = viewModel::upsertProvider,
        )
    }
    if (showWebPreview) {
        val fs by viewModel.workspaceFs.collectAsStateWithLifecycle(initialValue = null)
        WebPreviewSheet(
            initialTarget = webPreviewUrl,
            startAtSources = webPreviewUrl == null,
            workspace = fs,
            messages = state.messages,
            // Sheet-open snapshot only. Scanning the whole growing answer
            // every 512 chars kept root work alive while streaming; links
            // from committed messages arrive through messages, and reopening
            // the sheet refreshes this snapshot.
            additionalLinks = remember(showWebPreview) {
                com.androidharness.app.core.WebResourceExtractor.extractUrls(streamingTextState.value.orEmpty())
            },
            browserController = viewModel.container.browser,
            agentActivity = latestBrowserActivity,
            agentRunning = state.busy,
            onStopAgent = viewModel::stop,
            onSendPrompt = { prompt ->
                viewModel.send(prompt)
            },
            onDismiss = {
                showWebPreview = false
                webPreviewUrl = null
            },
        )
    }
    if (state.showCostDialog) {
        CostDialog(state = state, onDismiss = viewModel::dismissCostDialog)
    }
    val liveSession by viewModel.live.collectAsStateWithLifecycle()
    liveSession?.let { session ->
        LiveModeOverlay(session, onClose = viewModel::closeLive)
    }
    // An active goal with no turn and no check running has stopped, for example after the app
    // was closed or crashed or the run was stopped. A short wait skips the gap between a turn and its check.
    val goalChecks by viewModel.goalCheckSessionIds.collectAsStateWithLifecycle()
    val goalIdle = state.taskControl.goal?.status == com.androidharness.app.agent.GoalState.Status.ACTIVE &&
        !state.busy && state.sessionId !in goalChecks
    var goalStalled by remember { mutableStateOf(false) }
    LaunchedEffect(goalIdle, state.sessionId) {
        goalStalled = false
        if (goalIdle) { kotlinx.coroutines.delay(2_500); goalStalled = true }
    }
    state.goalSheetDraft?.let { draft ->
        com.androidharness.app.ui.chat.components.GoalSheet(
            goal = state.taskControl.goal,
            draft = draft,
            limits = state.taskControl.limits,
            running = state.busy,
            stalled = goalStalled,
            onStart = viewModel::startGoal,
            onPause = viewModel::pauseGoal,
            onResume = viewModel::resumeGoal,
            onExtend = viewModel::extendGoal,
            onImprovements = viewModel::setGoalImprovements,
            onClear = viewModel::clearGoal,
            onDismiss = viewModel::dismissGoalSheet,
        )
    }
    val sideThread by viewModel.sideThread.collectAsStateWithLifecycle()
    sideThread?.takeIf { it.visible && it.sessionId == state.sessionId }?.let { thread ->
        com.androidharness.app.ui.chat.components.SideQuestionSheet(
            thread = thread,
            onAsk = { viewModel.askAside(it) },
            onStop = viewModel::stopAside,
            onHide = viewModel::hideAside,
            onClear = viewModel::clearAside,
            onOpenUrl = { url -> webPreviewUrl = url; showWebPreview = true },
        )
    }

    retryRequest?.let { runRetry ->
        com.androidharness.app.ui.chat.components.ChatRetryDialog(
            providers = state.providers,
            activeProviderId = state.activeProviderId,
            activeModel = state.activeModel,
            onRetry = { retryRequest = null; runRetry(null) },
            onRetryWith = { choice -> retryRequest = null; runRetry(choice) },
            onDismiss = { retryRequest = null },
            allowSameModel = retrySameModelAllowed,
            excludeProviderId = retryExcludeProviderId,
        )
    }

    // A brand-new typed/edited message on a policy-blocked history was
    // held back: appending it would resend the filtered prompt to the
    // same model. The draft/edit is kept; compacting or switching
    // model/provider is the way through.
    if (state.showPolicyAppendGate) {
        // A restricted key changes the offer: compacting would contact
        // that provider again, and switching model on it cannot help.
        val userBlocked = PausedReason.isUserBlocked(state.taskControl.reason)
        AlertDialog(
            onDismissRequest = viewModel::dismissPolicyAppendGate,
            title = { Text(uiContext.getString(if (userBlocked)
                R.string.chat_policy_user_blocked_title
            else R.string.chat_policy_append_title)) },
            text = { Text(uiContext.getString(if (userBlocked)
                R.string.chat_policy_user_blocked_hint
            else R.string.chat_policy_append_blocked)) },
            confirmButton = {
                if (userBlocked) Button(onClick = {
                    viewModel.dismissPolicyAppendGate()
                    activeModelPickerTarget = state.modelSelectionTarget
                }) { Text(uiContext.getString(R.string.chat_policy_switch_provider)) }
                else Button(onClick = viewModel::compactFromPolicyGate) {
                    Text(uiContext.getString(R.string.chat_compact_chat))
                }
            },
            dismissButton = {
                Row {
                    if (!userBlocked) TextButton(onClick = {
                        viewModel.dismissPolicyAppendGate()
                        activeModelPickerTarget = state.modelSelectionTarget
                    }) { Text(uiContext.getString(R.string.chat_policy_switch_model)) }
                    TextButton(onClick = viewModel::dismissPolicyAppendGate) {
                        Text(uiContext.getString(R.string.settings_action_cancel))
                    }
                }
            },
        )
    }

    // Message-actions dialog for YOUR messages (ellipsis under the bubble;
    // long-press on the bubble text itself selects text).
    actionsMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { actionsMessage = null },
            title = { Text(uiContext.getString(R.string.ui_your_message)) },
            text = {
                Text(
                    UserMessageContent.visibleText(msg.text).let { if (it.length > 200) it.take(200) + "…" else it },
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        viewModel.beginReply(msg, UserMessageContent.visibleText(msg.text))
                        actionsMessage = null
                    }) { Text(uiContext.getString(R.string.ui_reply)) }
                    TextButton(onClick = {
                        // Your own input copies directly, exact text, no scope/format sheet.
                        clipboard.setText(AnnotatedString(UserMessageContent.visibleText(msg.text)))
                        actionsMessage = null
                    }) { Text(uiContext.getString(R.string.copy_message)) }
                    TextButton(onClick = {
                        val turnMessages = state.messages.filter { it.turnId != null && it.turnId == msg.turnId }.ifEmpty { listOf(msg) }
                        val results = state.messages.filter { it.role == Role.TOOL && !it.toolCallId.isNullOrEmpty() }
                            .associateBy { it.toolCallId!! }
                        com.androidharness.app.ui.common.shareText(uiContext, uiContext.getString(R.string.copy_whole_turn),
                            com.androidharness.app.core.CopyText.turn(turnMessages, results,
                                com.androidharness.app.core.CopyText.Scope.WHOLE_TURN,
                                com.androidharness.app.core.CopyText.Format.MARKDOWN, msg) { UserMessageContent.visibleText(it.text) })
                        actionsMessage = null
                    }) { Text(uiContext.getString(R.string.copy_share_whole_turn)) }
                    TextButton(onClick = {
                        viewModel.beginEdit(msg)
                        actionsMessage = null
                    }) { Text(uiContext.getString(R.string.settings_action_edit)) }
                    TextButton(
                        onClick = {
                            actionsMessage = null
                            confirmFromDraft = false
                            confirmingEdit = msg to msg.text
                        },
                        enabled = !state.busy,
                    ) { Text(uiContext.getString(R.string.ui_retry)) }
                    TextButton(
                        onClick = {
                            actionsMessage = null
                            confirmingDelete = msg
                        },
                        enabled = !state.busy,
                    ) { Text(uiContext.getString(R.string.settings_action_delete),
                        color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = {
                Row {
                    if (msg.turnId in state.turnsWithCheckpoints) TextButton(onClick = {
                        actionsMessage = null
                        confirmRewindTurn = msg.turnId
                    }) { Text(uiContext.getString(R.string.ui_undo_file_changes_165)) }
                    TextButton(onClick = { actionsMessage = null }) { Text(uiContext.getString(R.string.settings_action_close)) }
                }
            },
        )
    }


    // Editor sheet for a sent message: text, photos and files. It steps aside
    // while the confirm dialog is up and comes back if that is cancelled.
    state.editDraft?.takeIf { confirmingEdit == null }?.let { draft ->
        com.androidharness.app.ui.chat.components.EditMessageSheet(
            draft = draft,
            imageDir = viewModel.container.images.imagesDir,
            imageSupport = if (state.conversation.isChat) state.imageInputSupport() else true,
            imagesAsText = state.readImageText,
            canResend = !state.busy && viewModel.editResendRequest() != null,
            onTextChange = viewModel::setEditText,
            onPickImages = { uris -> uris.forEach(viewModel::attachEditImage) },
            onPickFiles = { uris -> uris.forEach(viewModel::attachEditFile) },
            onRemoveImage = viewModel::removeEditImage,
            onRemoveFile = viewModel::removeEditFile,
            onRemoveImport = viewModel::removeEditImport,
            onOpenImage = { refs, index -> imagePreview = refs to index },
            onResend = { viewModel.editResendRequest()?.let { request -> confirmFromDraft = true; confirmingEdit = request } },
            onCancel = viewModel::cancelEdit,
        )
    }

    // Editing a message rewinds files and truncates the chat, warn first.
    confirmingEdit?.let { (msg, newText) ->
        // Same text with changed photos is still an edit, not a retry.
        val retry = newText == msg.text && (!confirmFromDraft || msg.images == state.editDraft?.message?.images)
        AlertDialog(
            onDismissRequest = { confirmingEdit = null },
            title = { Text(if (retry) uiContext.getString(R.string.ui_retry_this_message) else uiContext.getString(R.string.ui_edit_this_message)) },
            text = {
                Text(
                    uiContext.getString(R.string.ui_everything_after_this_message_will_be_deleted) +
                        uiContext.getString(R.string.ui_after_it_will_be_undone_files_are) +
                        uiContext.getString(R.string.ui_point_the_message_is_then_resent_once),
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (confirmFromDraft) viewModel.resendEdit(msg, newText) else viewModel.editAndResend(msg, newText)
                    confirmingEdit = null
                }) { Text(if (retry) uiContext.getString(R.string.ui_retry) else uiContext.getString(R.string.ui_edit_resend)) }
            },
            dismissButton = { TextButton(onClick = { confirmingEdit = null }) { Text(uiContext.getString(R.string.settings_action_cancel)) } },
        )
    }

    confirmingDelete?.let { msg ->
        AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            title = { Text(uiContext.getString(R.string.ui_delete_this_message)) },
            text = { Text(uiContext.getString(R.string.ui_delete_message_body)) },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteFromMessage(msg)
                    confirmingDelete = null
                }) { Text(uiContext.getString(R.string.settings_action_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmingDelete = null }) { Text(uiContext.getString(R.string.settings_action_cancel)) } },
        )
    }

    // Undo file changes: pick a turn to restore the workspace back to.
    if (showUndoDialog) {
        var loadingTurns by remember { mutableStateOf(true) }
        val turns by produceState<List<Pair<String, ChatMessage>>>(emptyList(), state.turnsWithCheckpoints) {
            loadingTurns = true
            try { value = viewModel.undoTurns() }
            finally { loadingTurns = false }
        }
        AlertDialog(
            onDismissRequest = { showUndoDialog = false },
            title = { Text(uiContext.getString(R.string.ui_undo_file_changes_165)) },
            text = {
                if (loadingTurns) {
                    Text(uiContext.getString(R.string.ui_loading_checkpoints))
                } else if (turns.isEmpty()) {
                    Text(uiContext.getString(R.string.ui_no_file_changes_to_undo))
                } else {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            uiContext.getString(R.string.ui_pick_a_checkpoint_files_return_to_their),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        turns.forEach { (tid, msg) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        msg.text.lineSequence().firstOrNull()?.take(64)?.ifBlank { uiContext.getString(R.string.ui_no_text) }
                                            ?: uiContext.getString(R.string.ui_no_text),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        formatRelativeTime(msg.createdAt),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = {
                                    showUndoDialog = false
                                    confirmRewindTurn = tid
                                }) { Text(uiContext.getString(R.string.ui_review)) }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showUndoDialog = false }) { Text(uiContext.getString(R.string.settings_action_close)) }
            },
        )
    }

    // Undo confirmation: what exactly this rewind will revert, per file.
    confirmRewindTurn?.let { tid ->
        val preview by produceState<ChatViewModel.RewindPreview?>(initialValue = null, tid) {
            value = runCatching { viewModel.rewindPreview(tid) }.getOrNull()
        }
        AlertDialog(
            onDismissRequest = { confirmRewindTurn = null },
            title = { Text(uiContext.getString(R.string.ui_undo_to_this_checkpoint)) },
            text = {
                when (val p = preview) {
                    null -> Row(
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    ) { CircularProgressIndicator(Modifier.size(22.dp)) }

                    else -> Column(
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            buildString {
                                append(uiContext.getString(R.string.ui_file_s_revert_to_their_earlier_state, (p.files.size).toString()))
                                if (p.turns > 1) append(uiContext.getString(R.string.ui_this_turn_later, (p.turns - 1).toString()))
                                if (p.messagesDeleted > 0) {
                                    append(uiContext.getString(R.string.ui_message_s_roll_back, (p.messagesDeleted).toString()))
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        if (p.files.isEmpty()) {
                            Text(
                                uiContext.getString(R.string.ui_no_tracked_file_changes_in_this_window),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        p.files.take(12).forEach { stat ->
                            val scheme = MaterialTheme.colorScheme
                            val dotColor = when {
                                stat.willBeDeleted -> scheme.error
                                !stat.existsNow -> com.androidharness.app.ui.theme.LocalStatusColors.current.success
                                else -> com.androidharness.app.ui.theme.LocalStatusColors.current.warning
                            }
                            val note = when {
                                stat.willBeDeleted -> uiContext.getString(R.string.ui_created_by_the_agent_will_be_deleted)
                                !stat.existsNow -> uiContext.getString(R.string.ui_missing_on_disk_will_be_restored)
                                else -> uiContext.getString(R.string.ui_reverts_to_its_earlier_state)
                            }
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .background(dotColor, CircleShape),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            stat.relPath.substringAfterLast('/'),
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val dir = stat.relPath.substringBeforeLast('/', "")
                                        if (dir.isNotBlank()) {
                                            Text(
                                                dir,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = scheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (stat.added > 0 || stat.removed > 0) {
                                        com.androidharness.app.ui.files.DiffStatText(stat.added, stat.removed)
                                    }
                                }
                                Text(
                                    note,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 16.dp),
                                )
                            }
                            HorizontalDivider(
                                color = scheme.outlineVariant.copy(alpha = 0.4f),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        if (p.files.size > 12) {
                            Text(
                                uiContext.getString(R.string.ui_more_file_s, (p.files.size - 12).toString()),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                val ready = preview != null &&
                    (preview!!.files.isNotEmpty() || preview!!.messagesDeleted > 0)
                TextButton(
                    enabled = ready,
                    onClick = {
                        confirmRewindTurn = null
                        scope.launch {
                            val message = viewModel.performRewind(tid)
                            snackbar.showSnackbar(message)
                        }
                    },
                ) { Text(uiContext.getString(R.string.ui_undo), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRewindTurn = null }) { Text(uiContext.getString(R.string.settings_action_cancel)) }
            },
        )
    }

    com.androidharness.app.ui.chat.components.ProviderFailureNotice(
        state.sessionId, state.error, state.busy, snackbar,
        onDismiss = viewModel::dismissError,
        onSwitchProvider = {
            addProviderInitially = false
            activeProviderManagerTarget = state.modelSelectionTarget
        },
        onWaitAndResume = viewModel::resumeAfterRateLimit,
    )

    val selectSection by androidx.compose.runtime.rememberUpdatedState(onSelectSection)
    LaunchedEffect(viewModel) {
        viewModel.navEvents.collect { event ->
            when (event) {
                is NavEvent.NewChat -> onNewChat()
                is NavEvent.OpenSession -> onNavigateToSession(event.id)
                is NavEvent.SelectSection -> viewModel.prepareSectionSwitch(composerValue.text) {
                    sectionFocus.clearFocus(force = true)
                    scheduleKeyboard?.hide()
                    selectSection(event.kind)
                }
            }
        }
    }

    // Chat snaps the sent question to the top and holds it there while the reply
    // grows below. Code keeps following the bottom. An explicit bottom jump or a
    // reader's own scrolling takes precedence for the rest of that turn.
    LaunchedEffect(state.isLoadingMessages, latestUserTurnId, searchMessageId) {
        if (state.isLoadingMessages || (searchMessageId != null && !searchRevealDone)) return@LaunchedEffect
        val turnId = latestUserTurnId ?: return@LaunchedEffect
        if (turnId == lastAnchoredTurnId) return@LaunchedEffect
        lastAnchoredTurnId = turnId
        returnToQuestion = true
        userAwayFromBottom = false
        pinnedToBottom = !state.conversation.isChat
        withFrameNanos { }
        if (pinnedToBottom) listState.scrollToEnd(liveTail()) { pinnedToBottom && !gestureActive.value }
        else if (returnToQuestion && !gestureActive.value) userItemIndexes[turnId]?.let { listState.scrollToItem(it) }
    }
    // Reapply the question anchor once its measured trailing room is available,
    // and again only if the question actually drifted off the top. Snapping on
    // every trailing-room change made the list twitch with each streamed line.
    LaunchedEffect(latestUserTurnId) {
        val turnId = latestUserTurnId ?: return@LaunchedEffect
        snapshotFlow { liveTail() }.filter { it > 0 }.conflate().collect {
            if (!returnToQuestion) return@collect
            withFrameNanos { }
            val index = userItemIndexes[turnId] ?: return@collect
            if (ChatFollowPin.shouldReapplyQuestionAnchor(
                    returnToQuestion, gestureActive.value, detailScroll.reading,
                    listState.isScrollInProgress, listState.firstVisibleItemIndex,
                    index, listState.firstVisibleItemScrollOffset) &&
                latestUserTurnId == turnId) {
                listState.scrollToItem(index)
            }
        }
    }
    LaunchedEffect(state.busy, latestUserTurnId) {
        val finished = chatWasBusy && !state.busy
        chatWasBusy = state.busy
        if (!finished || !state.conversation.isChat || !returnToQuestion || findOpen || searchMessageId != null) return@LaunchedEffect
        val turnId = latestUserTurnId ?: return@LaunchedEffect
        pinnedToBottom = false
        withFrameNanos { }
        // Finishing must not fling a reader of a long answer back
        // to the question top; only layout drift at the anchor snaps.
        val anchor = userItemIndexes[turnId]
        if (anchor != null && latestUserTurnId == turnId &&
            ChatFollowPin.shouldReapplyQuestionAnchor(
                returnToQuestion, gestureActive.value, detailScroll.reading,
                listState.isScrollInProgress, listState.firstVisibleItemIndex,
                anchor, listState.firstVisibleItemScrollOffset)) {
            listState.scrollToItem(anchor)
        }
    }

    // Fling momentum is not a drag: any scroll movement that leaves
    // the question anchor detaches it, preserving the reading anchor.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.firstVisibleItemScrollOffset }
            .collect { (moving, offset) ->
                if (moving && returnToQuestion && offset > 64) {
                    returnToQuestion = false
                    userAwayFromBottom = true
                }
            }
    }

    // Track real finger drags so programmatic scrolls can be told apart.
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    if (detailScroll.reading) return@collect
                    returnToQuestion = false
                    pinnedToBottom = false
                    gestureActive.value = true
                    mainListDragged = true
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> gestureActive.value = false
            }
        }
    }

    // Only a direct drag settling at the bottom may resume following.
    LaunchedEffect(listState) {
        snapshotFlow { Triple(listState.isScrollInProgress, gestureActive.value, mainListDragged to !listState.canScrollForward) }
            .distinctUntilChanged()
            .collect { (inProgress, dragging, position) ->
                val (dragged, atBottom) = position
                // A fling can reach the edge before the next stream update extends it.
                if (dragged && lastDragTowardBottom && atBottom) userReachedBottom = true
                if (inProgress || dragging || !dragged) return@collect
                mainListDragged = false
                if (lastDragTowardBottom && (userReachedBottom || atBottom)) {
                    returnToQuestion = false
                    userAwayFromBottom = false
                    pinnedToBottom = true
                } else if (!lastDragTowardBottom && !atBottom) {
                    userAwayFromBottom = true
                }
                userReachedBottom = false
            }
    }

    // Resting at the true bottom means following, unless the reader scrolled
    // away: a tap on a working-log card or a trip to another app can pause
    // following without moving the list, and Code's logs grow inside their
    // cards, so nothing else would ever resume it. But content shrinking
    // until the bottom reaches a detached reader is not a return, and
    // re-pinning there yanked them down on the next stream update.
    LaunchedEffect(listState) {
        snapshotFlow {
            ChatFollowPin.shouldRepinAtRest(
                pinned = pinnedToBottom,
                userAway = userAwayFromBottom,
                returnToQuestion = returnToQuestion,
                gestureActive = gestureActive.value,
                detailReading = detailScroll.reading,
                scrollInProgress = listState.isScrollInProgress,
                totalItems = listState.layoutInfo.totalItemsCount,
                atBottom = isAtBottom(listState.layoutInfo, listState.canScrollForward, tolerance = 1, tail = liveTail()),
            )
        }.distinctUntilChanged().collect { resting -> if (resting) pinnedToBottom = true }
    }
    // A drag the system cut off while the app left the screen may never report its end.
    var pinnedBeforeStop by remember(state.sessionId) { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) {
        pinnedBeforeStop = pinnedToBottom
        gestureActive.value = false
        mainListDragged = false
        userReachedBottom = false
    }
    // Returning to the app never scrolls. The list state kept the exact
    // index and pixel offset across the switch; re-scrolling to the end
    // here top-aligned a tall last message (scrollToItem offset 0) and
    // snapped a bottom reader to its top. Restoring the pin alone lets
    // the follow effect handle content that grew while away.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_START) {
        gestureActive.value = false
        if (pinnedBeforeStop) {
            userAwayFromBottom = false
            pinnedToBottom = true
        }
    }

    // While pinned, keep the newest content in view with small exact deltas.
    // Every scroll is gated by the pure pin decision: follow only from near
    // the bottom, or when growth from near the bottom pushed the end away.
    // A far position growth cannot explain is the reader having moved away,
    // so following switches off instead of yanking them to the bottom.
    LaunchedEffect(pinnedToBottom, listState) {
        if (!pinnedToBottom) return@LaunchedEffect
        var lastFollowAt = 0L
        var previous = listState.followSnapshot(liveTail())
        var wasNearBottom = previous.isNearBottom(hideJumpAt.toInt())
        snapshotFlow { listState.followSnapshot(liveTail()) }
            .distinctUntilChanged().collect { snapshot ->
                if (gestureActive.value || snapshot.scrollInProgress) return@collect
                val wait = lastFollowAt + FOLLOW_MIN_INTERVAL_MS - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                lastFollowAt = System.currentTimeMillis()
                if (!pinnedToBottom || gestureActive.value || listState.isScrollInProgress) return@collect
                val current = listState.followSnapshot(liveTail())
                if (current.totalItems == 0) return@collect
                val decision = ChatFollowPin.decision(
                    pinned = pinnedToBottom,
                    userAway = userAwayFromBottom,
                    current = current,
                    previous = previous,
                    wasNearBottom = wasNearBottom,
                    nearThresholdPx = hideJumpAt.toInt(),
                )
                previous = current
                wasNearBottom = decision == ChatFollowDecision.FOLLOW ||
                    current.isNearBottom(hideJumpAt.toInt())
                when (decision) {
                    ChatFollowDecision.FOLLOW -> {
                        if (current.lastVisibleIndex != current.totalItems - 1) {
                            listState.scrollToEnd(liveTail()) {
                                pinnedToBottom && !userAwayFromBottom &&
                                    !gestureActive.value && !listState.isScrollInProgress
                            }
                        } else if (current.distanceToBottomPx > 0) {
                            listState.scrollBy(current.distanceToBottomPx.toFloat())
                        }
                    }
                    ChatFollowDecision.UNPIN_AND_HOLD -> {
                        pinnedToBottom = false
                        userAwayFromBottom = true
                    }
                    ChatFollowDecision.HOLD -> Unit
                }
            }
    }

    // The down button always refers to the bottom, regardless of which bubble is visible.
    LaunchedEffect(listState) {
        snapshotFlow {
            (userAwayFromBottom || !pinnedToBottom) &&
                !isAtBottom(listState.layoutInfo, listState.canScrollForward,
                    tolerance = hideJumpAt.toInt(), tail = liveTail())
        }.distinctUntilChanged().collect { away ->
            showJumpToLatest = away
            if (!away) unreadWhileAway = false
        }
    }

    // New content landing while the question is off-screen pulses the button.
    LaunchedEffect(state.messages.lastOrNull()?.id) {
        if (showJumpToLatest) unreadWhileAway = true
    }
    LaunchedEffect(state.sessionId) {
        snapshotFlow { streamingThinkingState.value?.length }.distinctUntilChanged().collect {
            if (showJumpToLatest) unreadWhileAway = true
        }
    }
    LaunchedEffect(state.sessionId) {
        snapshotFlow { streamingTextState.value?.length }.distinctUntilChanged().collect {
            if (showJumpToLatest) unreadWhileAway = true
        }
    }

    // After a run that changed files finishes, offer a one-tap undo.
    var prevBusy by remember { mutableStateOf(false) }
    LaunchedEffect(state.busy) {
        val wasBusy = prevBusy
        prevBusy = state.busy
        if (wasBusy && !state.busy && state.turnsWithCheckpoints.isNotEmpty()) {
            val latestTurn = state.messages.lastOrNull {
                it.role == Role.ASSISTANT && it.turnId in state.turnsWithCheckpoints
            }?.turnId
            if (latestTurn != null) {
                val res = snackbar.showSnackbar(
                    uiContext.getString(R.string.ui_files_changed), actionLabel = uiContext.getString(R.string.ui_undo), duration = SnackbarDuration.Short,
                )
                if (res == SnackbarResult.ActionPerformed) confirmRewindTurn = latestTurn
            }
        }
    }

    // The system photo picker: grid of recent photos, albums and multi-select, no storage permission.
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris: List<Uri> -> uris.forEach { viewModel.attachImage(it) } }

    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> -> uris.forEach { viewModel.attachFile(it) } }

    val voiceController = rememberVoiceInputController(viewModel.container)
    val livePermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.openLive()
        else scope.launch { snackbar.showSnackbar(uiContext.getString(R.string.live_error_permission)) }
    }
    val startLive: (() -> Unit)? = if (!globalSettings.liveMode.enabled) null else fun() {
        voiceController.releaseAll()
        if (androidx.core.content.ContextCompat.checkSelfPermission(toastContext, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) viewModel.openLive()
        else livePermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    var pendingLockedRecord by remember { mutableStateOf(false) }
    var autoSendSuppressed by remember { mutableStateOf(false) }
    fun isPunctuationOnly(s: String): Boolean {
        val t = s.trim()
        return t.isEmpty() || t.all { !it.isLetterOrDigit() }
    }
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
                if (state.voiceEngine != AppSettings.VOICE_ENGINE_INBUILT) {
                        val silenceMs = if (state.voiceAutoSend) state.voiceAutoSendTimeoutMs.toLong() else 0L
                        autoSendSuppressed = false
                        voiceController.startGroqRecording(locked = pendingLockedRecord, autoSilenceTimeoutMs = silenceMs) {
                            val base = composerText
                            // Silence fired in controller: transcribe then auto-send if still enabled.
                            voiceController.stopAndTranscribeGroq(model = state.groqWhisperModel, providerId = state.voiceEngine) { transcribed ->
                                if (transcribed.isBlank() || isPunctuationOnly(transcribed)) {
                                    setComposerText(base)
                                } else if (state.voiceAutoSend && !state.busy && !autoSendSuppressed) {
                                    val autoMsg = if (base.isBlank()) transcribed else "$base $transcribed"
                                    if (!isPunctuationOnly(autoMsg)) {
                                        setComposerText("")
                                        viewModel.send(autoMsg)
                                    } else setComposerText(base)
                                } else setComposerText(if (base.isBlank()) transcribed else "$base $transcribed")
                                autoSendSuppressed = false
                            }
                        }
                } else {
                        val base = composerText
                        val silenceMs = if (state.voiceAutoSend) state.voiceAutoSendTimeoutMs.toLong() else null
                        autoSendSuppressed = false
                        voiceController.startNativeListening({ transcribed, isFinal ->
                                if (isFinal && !transcribed.isNullOrBlank() && !state.busy && state.voiceAutoSend && !autoSendSuppressed) {
                                        val autoMsg = if (base.isBlank()) transcribed else "$base $transcribed"
                                        if (!isPunctuationOnly(autoMsg)) {
                                            setComposerText("")
                                            viewModel.send(autoMsg)
                                        } else {
                                            setComposerText(base)
                                        }
                                } else if (!transcribed.isNullOrBlank()) {
                                        if (isPunctuationOnly(transcribed)) setComposerText(base) else {
                                            val newText = if (base.isBlank()) transcribed else "$base $transcribed"
                                            setComposerText(newText)
                                        }
                                }
                                if (isFinal) autoSendSuppressed = false
                        }, silenceTimeoutMs = silenceMs)
                }
        }
    }

    LaunchedEffect(voiceController.errorMessage) {
        voiceController.errorMessage?.let {
            Toast.makeText(toastContext, it, Toast.LENGTH_SHORT).show()
            // Clear it so the same problem is reported again on the next tap.
            voiceController.consumeError()
        }
    }

    val glassScene = rememberHarnessGlassScene()
    val glassAmbient = LocalHarnessGlassBackdrop.current
    val glassChrome = rememberGlassContentBackdrop(glassAmbient, glassScene,
        if (LocalHarnessGlass.current.mode == HarnessGlassMode.LIQUID) .26f else 1f)
    val floatingGlass = glassScene != null && !desktopLayout
    val historyLinks = remember(state.messages) {
        com.androidharness.app.ui.chat.components.ChatHistoryLinks(
            com.androidharness.app.core.ChatHistoryPresentation.found(state.messages), ::openHistoryMatch)
    }
    CompositionLocalProvider(
        com.androidharness.app.ui.chat.components.LocalChatHistoryLinks provides historyLinks,
        com.androidharness.app.ui.chat.LocalFindHighlightQuery provides if (findOpen) findQuery else "",
        LocalHarnessGlassChromeBackdrop provides glassChrome,
        LocalChatDetailScroll provides detailScroll,
        com.androidharness.app.ui.chat.rich.LocalResponseFileOpen provides (if (state.conversation.isChat) null else onOpenFile),
        com.androidharness.app.ui.chat.rich.LocalResponseContext provides { title, context ->
            attachedConceptJson = null
            attachedResponseJson = ResponseAttachment(title.take(100), context.take(1500)).encode()
        },
    ) {
    Scaffold(
        containerColor = if (com.androidharness.app.ui.theme.LocalHarnessCanvasVisible.current) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        topBar = {
            val currentProvider = state.activeProvider
            val currentModel = state.effectiveModel ?: currentProvider?.model
            val headerModel = com.androidharness.app.core.ChatExperience.modelLabel(currentModel)
            val modelEntry = state.catalogs[currentProvider?.id].orEmpty().firstOrNull { it.id == currentModel }
                ?: com.androidharness.app.llm.ModelEntry(currentModel.orEmpty())
            val reasoningRevision by com.androidharness.app.llm.ModelsDev.revision.collectAsState()
            val thinking = remember(currentModel, currentProvider, modelEntry, state.thinkingLevel, state.maxOutputTokens, reasoningRevision, state.reasoningConfigs, state.customThinkingLevels) {
                currentProvider?.let { com.androidharness.app.llm.RequestOptions(thinking = state.thinkingLevel, maxOutputTokens = state.maxOutputTokens,
                    customReasoning = state.reasoningConfigs, customThinkingLevels = state.customThinkingLevels)
                    .resolveThinking(it.copy(model = currentModel.orEmpty()), modelEntry) }
            }
            val thinkingLevels = thinking?.spec?.levels.orEmpty()
            var editingReasoning by remember { mutableStateOf<com.androidharness.app.llm.ProviderConfig?>(null) }
            var addingReasoning by remember { mutableStateOf(false) }
            editingReasoning?.let { config ->
                val key = com.androidharness.app.agent.CustomReasoning.key(config)
                com.androidharness.app.ui.chat.components.CustomReasoningSheet(
                    config = config, saved = state.reasoningConfigs[key], selectedLevel = state.customThinkingLevels[key],
                    spec = com.androidharness.app.agent.ThinkingSpecs.forProvider(config,
                        state.catalogs[config.id].orEmpty().firstOrNull { it.id == config.model }),
                    onDismiss = { editingReasoning = null },
                    onSave = { viewModel.saveReasoningConfig(config, it); editingReasoning = null },
                    onDetectLevels = { viewModel.detectReasoningLevels(config) },
                    startAdding = addingReasoning,
                )
            }

            Column {
            MainHeader(
                conversation = state.conversation,
                sessionTitle = state.sessionTitle,
                workspaceName = currentProject?.name,
                busy = state.busy,
                pickerLabel = when {
                    !state.modelSelectionReady -> uiContext.getString(R.string.ui_loading_model)
                    currentProvider == null && !state.sameModelAcrossChats -> uiContext.getString(R.string.ui_choose_a_model_for_this_chat)
                    currentProvider == null -> uiContext.getString(R.string.ui_add_a_provider_to_get_started)
                    state.dualPlanning && state.mode == AgentMode.PLAN ->
                        "$headerModel (Plan)"
                    state.dualPlanning && state.mode == AgentMode.ACT ->
                        "$headerModel (Exec)"
                    else -> headerModel ?: currentProvider.name
                },
                modelScopeLabel = if (state.sameModelAcrossChats) null else uiContext.getString(R.string.ui_this_chat),
                searchDepth = state.searchDepth,
                onSetSearchDepth = viewModel::setSearchDepth,
                mode = state.mode,
                dualPlanning = state.dualPlanning,
                thinkingLevel = thinking?.level ?: state.thinkingLevel,
                thinkingResolved = thinking,
                onCustomizeThinking = currentProvider?.let { provider -> {
                    addingReasoning = false; editingReasoning = provider.copy(model = currentModel.orEmpty())
                } },
                onAddThinkingLevel = currentProvider?.let { provider -> {
                    addingReasoning = true; editingReasoning = provider.copy(model = currentModel.orEmpty())
                } },
                onSetCustomThinking = { name -> currentProvider?.let { viewModel.setCustomThinking(it.copy(model = currentModel.orEmpty()), name) } },
                thinkingLevels = thinkingLevels,
                permissionMode = state.permissionMode,
                canUndo = state.turnsWithCheckpoints.isNotEmpty(),
                onOpenDrawer = onOpenDrawer,
                onPickModel = {
                    activeModelPickerTarget = state.modelSelectionTarget
                },
                onOpenTerminal = onOpenTerminal,
                onSetThinking = viewModel::setThinkingLevel,
                onSetPermission = viewModel::setPermissionMode,
                onSetMode = viewModel::setMode,
                onToggleDualPlanning = viewModel::toggleDualPlanning,
                onOpenContext = { showContext = true },
                onOpenChatSettings = { showChatSettings = true },
                onOpenSources = { chatSources = null; showChatSources = true },
                chatPinned = state.sessionId in globalSettings.pinnedSessions,
                chatArchived = state.sessionId in globalSettings.archivedSessions,
                onToggleChatPin = state.sessionId?.takeIf { state.conversation.isChat }?.let { sid -> {
                    scope.launch { viewModel.container.settings.setPinned(sid, sid !in globalSettings.pinnedSessions) }
                    Unit
                } },
                onToggleChatArchive = state.sessionId?.takeIf { state.conversation.isChat }?.let { sid -> {
                    scope.launch {
                        val wasArchived = sid in globalSettings.archivedSessions
                        viewModel.container.settings.setArchived(sid, !wasArchived)
                        val result = snackbar.showSnackbar(
                            uiContext.getString(if (wasArchived) R.string.ui_chat_restored else R.string.ui_chat_archived),
                            actionLabel = uiContext.getString(R.string.ui_undo), duration = SnackbarDuration.Short,
                        )
                        if (result == SnackbarResult.ActionPerformed) viewModel.container.settings.setArchived(sid, wasArchived)
                    }
                    Unit
                } },
                onOpenUndo = { showUndoDialog = true },
                onOpenFiles = onOpenFiles,
                canOpenGitHub = currentProject != null,
                onOpenGitHub = {
                    // Keep the review tied to the workspace selected when opened.
                    currentProject?.let { githubProject = it.id to it.name }
                },
                showWebPreviewShortcut = webPreviewAvailable,
                onOpenWebPreview = { webPreviewUrl = null; showWebPreview = true },
                onFind = {
                    findRoleFilter = com.androidharness.app.data.FindRoleFilter.ALL
                    findIncludeTools = false
                    findResultsOpen = false
                    findOpen = true
                    pinnedToBottom = false
                },
            )
            if (showChatStartControls) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    com.androidharness.app.ui.chat.components.ChatPersonalizationDropdown(
                        personalized = state.conversation.personalizationEnabled,
                        enabled = !state.conversationSaving,
                        modifier = if (state.conversation.agent != null) Modifier.weight(1f) else Modifier.fillMaxWidth(),
                        onSelect = { enabled ->
                            viewModel.setChatSettings(state.conversation.instructions, enabled, state.conversation.imageFrequency)
                        },
                    )
                    state.conversation.agent?.let { agent ->
                        com.androidharness.app.ui.chat.components.ChatAgentDropdown(
                            selected = agent, agents = globalSettings.chatAgents,
                            enabled = !state.busy && !state.conversationSaving,
                            onSelect = ::chooseChatAgent,
                            onCreate = { newAgentId = java.util.UUID.randomUUID().toString() },
                            onManage = { showChatAgents = true }, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (showCodeWorkspacePicker) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    com.androidharness.app.ui.chat.components.CodeWorkspaceDropdown(
                        workspaces = startWorkspaces,
                        selectedId = currentProject?.id,
                        enabled = !state.busy && !state.conversationSaving,
                        describe = viewModel::workspaceDescription,
                        onSelect = viewModel::chooseStartWorkspace,
                        onAdd = { addingStartWorkspace = true },
                    )
                }
            }
            if (findOpen) {
                com.androidharness.app.ui.chat.components.FindInChatBar(
                    query = findQuery,
                    onQueryChange = { findQuery = it },
                    position = findPosition,
                    total = findHits.size,
                    hits = findHits,
                    roleFilter = findRoleFilter,
                    onRoleFilter = { findRoleFilter = it },
                    includeTools = findIncludeTools,
                    onIncludeTools = { findIncludeTools = it },
                    resultsOpen = findResultsOpen,
                    onResultsOpen = { findResultsOpen = it },
                    onSelectHit = { index ->
                        if (index in findHits.indices) {
                            findPosition = index
                            findTargetId = findHits[index].messageId
                            findResultsOpen = false
                        }
                    },
                    // Newest-first: up walks older, down walks newer.
                    onPrevious = {
                        if (findHits.isNotEmpty()) {
                            findPosition = (findPosition + 1) % findHits.size
                            findTargetId = findHits[findPosition].messageId
                        }
                    },
                    onNext = {
                        if (findHits.isNotEmpty()) {
                            findPosition = (findPosition - 1 + findHits.size) % findHits.size
                            findTargetId = findHits[findPosition].messageId
                        }
                    },
                    onClose = {
                        findOpen = false
                        findTargetId = null
                        findResultsOpen = false
                    },
                )
            }
            }
        },
        snackbarHost = {},
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(if (floatingGlass) PaddingValues(bottom = padding.calculateBottomPadding()) else padding)
                // One IME inset owner: imePadding on the chat column
                // below. Manifest is adjustResize, never adjustPan:
                // adjustPan translates the whole window to reveal the
                // focused composer on top of imePadding, double-lifting
                // header, list, and composer off the top. With resize,
                // Compose insets are the only displacement and the
                // LazyColumn anchor is preserved unless pinnedToBottom.
                .consumeWindowInsets(padding)
                .background(if (com.androidharness.app.ui.theme.LocalHarnessCanvasVisible.current) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.TopCenter,
        ) {
            val chatLayout = com.androidharness.app.ui.theme.LocalChatLayout.current
            Column(
                modifier = Modifier
                    .then(if (desktopLayout) Modifier.widthIn(max = 880.dp) else Modifier)
                    .fillMaxSize()
                    .imePadding(),
            ) {
                val toolResults = remember(state.messages, subagentResults) {
                    val map = HashMap<String, ChatMessage>(state.messages.size)
                    for (m in state.messages) {
                        if (m.role == Role.TOOL && !m.toolCallId.isNullOrEmpty()) {
                            map[m.toolCallId] = m
                        }
                    }
                    subagentResults.forEach { (id, outcome) ->
                        if (outcome.first.active) map.remove(id)
                        else map[id] = ChatMessage(role = Role.TOOL, toolCallId = id, toolName = "task",
                            text = outcome.second, isError = outcome.first != com.androidharness.app.agent.SubagentStatus.COMPLETED)
                    }
                    map
                }
                val runningIds = remember(state.runningCalls, subagentResults) {
                    state.runningCalls.map { it.id }.toSet() + subagentResults.filterValues { it.first.active }.keys
                }
                val committedCallIds = remember(state.messages, state.currentTurnId) {
                    state.messages.filter { it.turnId == state.currentTurnId }.flatMap { it.toolCalls }.map { it.id }.toSet()
                }

                // Precompute message lookup maps to eliminate O(N^2) scans in LazyColumn items
                val turnFinalAssistantIds = remember(state.messages) {
                    val map = HashMap<String, String>()
                    for (m in state.messages) {
                        if (m.role == Role.ASSISTANT && m.toolCallId == null && m.turnId != null && m.id != null) {
                            map[m.turnId] = m.id
                        }
                    }
                    map
                }
                val turnFirstUserTimes = remember(state.messages) {
                    val map = HashMap<String, Long>()
                    for (m in state.messages) {
                        if (m.role == Role.USER && m.turnId != null && !map.containsKey(m.turnId)) {
                            map[m.turnId] = m.createdAt
                        }
                    }
                    map
                }
                // Every model that answered in a turn, in order, so a fallback mid-turn shows both.
                val turnModels = remember(state.messages) {
                    state.messages.filter { it.turnId != null && it.role == Role.ASSISTANT }
                        .groupBy { it.turnId!! }
                        .mapValues { (_, messages) -> messages.mapNotNull { m ->
                            m.generation.model?.let { com.androidharness.app.core.ChatExperience.modelLabel(it) ?: it }
                        }.distinct() }
                }
                val turnSpeeds = remember(state.messages) {
                    state.messages.filter { it.turnId != null }
                        .groupBy { it.turnId!! }
                        .mapValues { (_, messages) -> turnTokensPerSecond(messages) }
                }
                val turnActivities = remember(state.messages) {
                    completedTurnActivities(state.messages)
                }
                val visibleSubstantiveIds = remember(state.messages) {
                    visibleSubstantiveAssistantIds(state.messages)
                }
                // Code feed: runs of read-only steps fold into one explore card while a turn works.
                val codePlan = remember(state.messages, state.conversation.isChat) {
                    if (state.conversation.isChat) com.androidharness.app.agent.CodeActivityGroups.Plan.EMPTY
                    else com.androidharness.app.agent.CodeActivityGroups.plan(state.messages)
                }
                val chatTurns = remember(state.messages, state.conversation.isChat) {
                    if (state.conversation.isChat) state.messages.groupBy { it.turnId } else emptyMap()
                }
                // The answer places past chat cards itself with a chats block. When it found chats
                // and placed none, the ones it settled on go under the finished answer, so cards
                // never pop in while it is still searching.
                val turnHistory = remember(state.messages) {
                    state.messages.filter { it.turnId != null }.groupBy { it.turnId!! }
                        .mapValues { (_, messages) ->
                            val answer = messages.lastOrNull { it.role == Role.ASSISTANT && it.text.isNotBlank() }?.text.orEmpty()
                            com.androidharness.app.core.ChatHistoryPresentation.fallback(messages, answer)
                        }
                        .filterValues { it.isNotEmpty() }
                }
                val turnVerification = remember(state.messages) {
                    state.messages.filter { it.turnId != null }.groupBy { it.turnId }
                        .mapValues { (_, messages) -> com.androidharness.app.agent.VerificationEvidence.collect(messages) }
                }
                val skillUsedByMessage = remember(state.messages) {
                    val map = HashMap<String, List<String>>()
                    for (m in state.messages) {
                        if (m.role == Role.ASSISTANT && m.id != null) {
                            val skills = m.toolCalls
                                .filter { it.name == "skill_view" }
                                .mapNotNull { call ->
                                    runCatching {
                                        kotlinx.serialization.json.Json.parseToJsonElement(call.argumentsJson)
                                            .jsonObject["name"]?.jsonPrimitive?.content
                                    }.getOrNull()
                                }
                                .distinct()
                            if (skills.isNotEmpty()) {
                                map[m.id] = skills
                            }
                        }
                    }
                    map
                }

                // "Speak every reply" reads each assistant block as it lands,
                // including progress commentary between tool calls, not just
                // the final answer. Blocks queue so they never cut each other off.
                val appSettings by viewModel.container.settings.settings
                    .collectAsStateWithLifecycle(initialValue = AppSettings())
                val rumblePlayer = rememberRumble(appSettings.rumbleStyle)
                val rumbleInScope by androidx.compose.runtime.rememberUpdatedState(
                    if (state.conversation.isChat) appSettings.rumbleInChat else appSettings.rumbleInCode)
                val rumble = remember(rumblePlayer) { { cue: RumbleCue -> if (rumbleInScope) rumblePlayer(cue) } }
                val rumbleBreath = rememberRumbleFlow(appSettings.rumbleStyle)
                // Chat only: prose streaming in breathes one way, a rich visual being written another.
                val flowing = state.conversation.isChat && state.busy && !state.streamingCommitted && !streamingTextBlank
                var streamingVisual by remember(state.sessionId, state.currentTurnId) { mutableStateOf(false) }
                LaunchedEffect(state.sessionId, state.currentTurnId, flowing) {
                    if (!flowing) return@LaunchedEffect
                    var lastBucket = -1
                    snapshotFlow { streamingTextState.value }.collect { streamed ->
                        val bucket = (streamed?.length ?: 0) / 256
                        if (bucket != lastBucket) {
                            lastBucket = bucket
                            if (!streamingVisual) {
                                val tail = streamed.orEmpty().takeLast(8192)
                                streamingVisual = RichResponse.isBuildingVisual(ChatRichResponse.normalize(tail, true))
                            }
                        }
                    }
                }
                val rumbleFlowPhase = when {
                    !flowing || !appSettings.rumbleFlow || !appSettings.rumbleInChat -> null
                    streamingVisual -> RumbleFlow.VISUAL
                    else -> RumbleFlow.WRITING
                }
                RumbleDirector(busy = state.busy, failed = state.error != null,
                    waitingPrompt = state.pendingApproval ?: state.pendingQuestion,
                    runningCalls = state.runningCalls, codeTools = !state.conversation.isChat, play = rumble,
                    flow = rumbleFlowPhase, breathe = rumbleBreath)
                // Cold-start guard: only assistant messages created
                // after this chat finished loading auto-speak.
                // Restored or paginated history arriving later is
                // seeded silently, never read aloud on open.
                var autoSpeakState by remember {
                    mutableStateOf(TtsAutoSpeakGuard.State())
                }
                LaunchedEffect(
                    state.messages, appSettings.ttsAlwaysSpeak,
                    state.sessionId, state.isLoadingMessages,
                ) {
                    val decision = TtsAutoSpeakGuard.onEmission(
                        previous = autoSpeakState,
                        enabled = appSettings.ttsAlwaysSpeak,
                        sessionId = state.sessionId,
                        isLoadingMessages = state.isLoadingMessages,
                        messages = state.messages,
                    )
                    autoSpeakState = decision.state
                    decision.speakIds.forEach { id ->
                        state.messages.firstOrNull { it.id == id }?.let { message ->
                            viewModel.container.tts.enqueueAuto(id, message.text)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .onSizeChanged { chatViewportHeight = it.height },
                ) {
                    if (state.isLoadingMessages) {
                        ChatLoadingSkeleton(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 14.dp, vertical = 16.dp),
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize()
                                .recordHarnessGlassScene(glassScene,
                                    fadeTop = if (floatingGlass) with(density) { padding.calculateTopPadding().toPx() } else 0f,
                                    fadeBottom = 0f)
                                // Inside the glass recording so the glass shows the same
                                // smear as the list. The list is NOT grown under the
                                // floating composer: content drawn below its layout
                                // bounds is visible through the glass margins but
                                // receives no touches, so long-pressing the bottom
                                // of a long message there did nothing.
                                .motionBlur(listState)
                                .nestedScroll(userScrollObserver),
                            contentPadding = PaddingValues(
                                start = chatLayout.sideMargin.dp, top = 24.dp * chatLayout.density.scale + (if (floatingGlass) padding.calculateTopPadding() else 0.dp),
                                end = chatLayout.sideMargin.dp,
                                // Composer is in-flow below this list, so no
                                // composer-height reserve here: that left a
                                // blank/faded band and made pinned follow
                                // scroll one composer height too far.
                                bottom = 24.dp * chatLayout.density.scale,
                            ),
                            // Top-anchored: a sent question stays put while the
                            // answer grows below; short chats no longer sit at the bottom.
                            verticalArrangement = Arrangement.spacedBy(12.dp * chatLayout.density.scale),
                            // A new conversation has nothing to scroll; its empty state scrolls itself if it must.
                            userScrollEnabled = !(state.messages.isEmpty() && !hasStreamingText && !state.isLoadingOlderMessages),
                        ) {
                            // Indices are recorded while the item scope is built,
                            // so a brand-new question can be anchored before it
                            // has ever been composed on screen.
                            userItemIndexes.clear()
                            var nextItemIndex = 0
                            var latestTurnStarted = false
                            val latestTurnKeys = mutableListOf<Any>()
                            fun indexedItem(
                                key: Any,
                                contentType: ChatListContentType,
                                content: @Composable LazyItemScope.() -> Unit,
                            ) {
                                if (key == "search-target") searchItemIndex.value = nextItemIndex
                                nextItemIndex++
                                val measureTurn = state.conversation.isChat && latestTurnStarted
                                if (measureTurn) latestTurnKeys += key
                                item(key = key, contentType = contentType) {
                                    if (state.conversation.isChat) {
                                        val itemScope = this
                                        Box(Modifier.onSizeChanged {
                                            if (measureTurn) {
                                                chatItemHeights[key] = it.height
                                                chatTrailingSpace.intValue = remainingTurnSpace(latestTurnKeys) + chatGapPx
                                            }
                                        }) { content(itemScope) }
                                    } else content()
                                }
                            }
                            // One composition path keeps the disclosure and its inner scroll
                            // position intact when live activity becomes a saved message.
                            fun chatActivityItem(activityKey: String?, messages: List<ChatMessage>, running: Boolean, committed: Boolean) {
                                indexedItem(key = "chat-turn-$activityKey-activity", contentType = ChatListContentType.Thinking) {
                                    com.androidharness.app.ui.chat.components.ChatActivity(messages, live = running,
                                        showThinkingMetrics = true,
                                        thinkingTiming = state.thinkingTiming.takeIf { running && !committed },
                                        reasoningTokens = state.reasoningTokens.takeIf { running && !committed },
                                        turnStartedAt = state.turnStartedAt.takeIf { running },
                                        autoExpand = !appSettings.chatKeepThinkingCollapsed,
                                        onStep = rumble,
                                        runningCalls = if (running) state.runningCalls else emptyList(),
                                        streamingThinking = if (running && !committed) streamingThinkingState.value.orEmpty() else "",
                                        writing = running && !streamingTextState.value.isNullOrBlank(),
                                        streamId = state.streamingMessageId ?: "live",
                                        stateKey = "chat:${state.sessionId.orEmpty()}:turn:${activityKey.orEmpty()}",
                                        onOpenUrl = { url -> webPreviewUrl = url; showWebPreview = true })
                                }
                            }
                            if (state.hasOlderMessages) {
                                indexedItem(key = "older-messages", contentType = ChatListContentType.History) {
                                    TextButton(onClick = {
                                        viewModel.loadOlderMessages()
                                    }, enabled = !state.isLoadingOlderMessages, modifier = Modifier.fillMaxWidth()) {
                                        Text(if (state.isLoadingOlderMessages) uiContext.getString(R.string.ui_loading_older_messages) else uiContext.getString(R.string.ui_load_older_messages))
                                    }
                                }
                            }
                            if (state.messages.isEmpty() && !hasStreamingText) {
                                indexedItem(key = "empty-state", contentType = ChatListContentType.Empty) {
                                    // Exactly the visible area between the list's top and bottom padding
                                    // (top bar, floating composer), so it centers there and never scrolls.
                                    val emptyHeightPx by remember(listState) { derivedStateOf {
                                        listState.layoutInfo.let { it.viewportSize.height - it.beforeContentPadding - it.afterContentPadding }
                                    } }
                                    EmptyState(
                                        // Fade out under the first message instead of vanishing in one frame.
                                        modifier = (if (emptyHeightPx > 0) Modifier.height(with(density) { emptyHeightPx.toDp() })
                                            else Modifier.fillParentMaxHeight()).animateItem(
                                            fadeInSpec = null, placementSpec = null,
                                            fadeOutSpec = com.androidharness.app.ui.theme.fastEffectsSpec(),
                                        ),
                                        hasProvider = state.activeProvider != null,
                                        chatOnly = state.conversation.isChat,
                                        agent = state.conversation.agent,
                                        agentSetup = {
                                            com.androidharness.app.ui.chat.components.ChatAgentDropdown(
                                                selected = null, agents = globalSettings.chatAgents,
                                                enabled = !state.busy && !state.conversationSaving,
                                                onSelect = ::chooseChatAgent,
                                                onCreate = { newAgentId = java.util.UUID.randomUUID().toString() },
                                                onManage = { showChatAgents = true },
                                                modifier = Modifier.fillMaxWidth(), setupCard = true,
                                            )
                                        },
                                        onSuggestion = { viewModel.send(it) },
                                        onStarter = { prefill ->
                                            setComposerText(prefill)
                                            quoteComposerFocus?.requestFocus()
                                            scheduleKeyboard?.show()
                                        },
                                        startersVisible = composerText.isBlank(),
                                        onAddProvider = { addProviderInitially = true; activeProviderManagerTarget = ModelSelectionTarget.ACTIVE },
                                    )
                                }
                            }

                    val renderedChatActivities = HashSet<String>()
                    val chatStreamCommitted = state.streamingMessageId != null && state.messages.any { it.id == state.streamingMessageId }
                    for ((messageIndex, message) in state.messages.withIndex()) {
                        // Inner subagent turns persist with the parent task's
                        // call id on the assistant row, they render on the
                        // subagent's own page, never in the main list.
                        if (message.role == Role.ASSISTANT && message.toolCallId != null) continue
                        val messageKey = message.id ?: "${message.role.name}-${message.createdAt}-$messageIndex"
                        if (activeFindId != null && message.id == activeFindId) {
                            indexedItem(key = "search-target", contentType = ChatListContentType.SearchTarget) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(uiContext.getString(R.string.ui_search_result), style = MaterialTheme.typography.labelMedium)
                                        if (findOpen && findQuery.isNotBlank()) {
                                            Spacer(Modifier.height(6.dp))
                                            com.androidharness.app.ui.chat.components.HighlightedFindText(
                                                // Snippet from the hit's matched text (stripped
                                                // prose by default), not the raw body, so a
                                                // quoted dump cannot become the snippet.
                                                com.androidharness.app.ui.chat.components.findSnippet(
                                                    findHits.firstOrNull { it.messageId == activeFindId }?.text ?: message.text,
                                                    findQuery),
                                                findQuery, Modifier.fillMaxWidth(), maxLines = 4,
                                            )
                                        }
                                        if (!state.conversation.isChat && (message.role == Role.TOOL || message.role == Role.SYSTEM)) {
                                            Spacer(Modifier.height(8.dp))
                                            MarkdownText(message.text)
                                        }
                                    }
                                }
                            }
                        }
                        message.artifact?.takeIf { message.role != Role.SYSTEM }?.let { artifact ->
                            indexedItem(key = "message-$messageKey-artifact", contentType = ChatListContentType.Artifact) {
                                com.androidharness.app.ui.chat.components.ArtifactCard(
                                    artifact = artifact,
                                    revisions = state.messages.mapNotNull { it.artifact }.filter { it.id == artifact.id },
                                    loadRevisions = { state.sessionId?.let { viewModel.container.sessions.artifacts(it) }.orEmpty() },
                                    onRevise = { selected ->
                                        attachedResponseJson = null
                                        attachedConceptJson = ArtifactAttachment.from(selected).encode()
                                        if (composerText.isBlank()) setComposerText("Revise this concept: ")
                                    },
                                )
                            }
                        }
                        message.generation.settings?.takeIf { message.role == Role.TOOL }?.let { receipt ->
                            indexedItem(key = "message-$messageKey-settings", contentType = ChatListContentType.Artifact) {
                                com.androidharness.app.ui.chat.components.SettingsChangeCard(
                                    receipt = receipt,
                                    settings = globalSettings,
                                    repository = viewModel.container.settings,
                                    onOpen = { page, anchor ->
                                        viewModel.container.pendingSettingsScroll.value = settingsTarget(page, anchor)
                                        onOpenSettings()
                                    },
                                    onOpenSections = onOpenSettings,
                                )
                            }
                        }
                        when (message.role) {
                            Role.USER -> if (com.androidharness.app.agent.LiveTranscript.isTranscript(message)) {
                                indexedItem(key = "message-$messageKey-live", contentType = ChatListContentType.User) {
                                    LiveTranscriptCard(messageKey, message.text)
                                }
                            } else if (com.androidharness.app.agent.GoalJudge.checkpoint(message.text) != null ||
                                com.androidharness.app.agent.GoalJudge.isResume(message.text)) {
                                // Goal-loop turns read as one slim row, so a long goal does not flood the chat.
                                if (message.turnId != null && message.turnId == latestUserTurnId) latestTurnStarted = true
                                indexedItem(key = "message-$messageKey-goal", contentType = ChatListContentType.User) {
                                    com.androidharness.app.ui.chat.components.GoalCheckpointRow(message.text)
                                }
                            } else {
                                if (message.turnId != null && message.turnId == latestUserTurnId) latestTurnStarted = true
                                val userIndex = nextItemIndex
                                indexedItem(key = "message-$messageKey-user", contentType = ChatListContentType.User) {
                                    // A message the user just sent rises out of the composer instead of appearing in place.
                                    val justSent = message.turnId == latestUserTurnId &&
                                        (message.createdAt == 0L || System.currentTimeMillis() - message.createdAt < 2_000)
                                    val rise = remember(messageKey) { androidx.compose.animation.core.Animatable(if (justSent) 0f else 1f) }
                                    LaunchedEffect(messageKey) { rise.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.78f, stiffness = 360f)) }
                                    Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null).graphicsLayer {
                                        val p = rise.value
                                        translationY = (1f - p) * 72.dp.toPx()
                                        scaleX = 0.92f + 0.08f * p
                                        scaleY = 0.92f + 0.08f * p
                                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)
                                        alpha = (0.3f + 0.7f * p).coerceIn(0f, 1f)
                                    }) {
                                        Column(horizontalAlignment = Alignment.End) {
                                            val goalText = remember(message.text) { com.androidharness.app.agent.GoalJudge.kickoffGoal(message.text) }
                                            val (visibleText, fileChips) = FileAttachments.splitForDisplay(
                                                goalText ?: slashSkillInstruction(UserMessageContent.visibleText(message.text))
                                                    ?.ifBlank { "/${slashInvokedSkillName(UserMessageContent.visibleText(message.text))}" }
                                                    ?: UserMessageContent.visibleText(message.text),
                                            )
                                            if (goalText != null) com.androidharness.app.ui.chat.components.GoalBadge()
                                            slashInvokedSkillName(UserMessageContent.visibleText(message.text))?.let { skillName ->
                                                SkillUsedBadge(skillName)
                                            }
                                            ArtifactAttachment.fromPrompt(message.text)?.let { SkillUsedBadge(uiContext.getString(R.string.ui_concept, (it.title))) }
                                            ResponseAttachment.fromPrompt(message.text)?.let { SkillUsedBadge(uiContext.getString(R.string.ui_response, (it.title))) }
                                            UserBubble(
                                                visibleText,
                                                message.images,
                                                fileChips,
                                                imageDir = viewModel.container.images.imagesDir,
                                                onOpenImage = { index -> imagePreview = message.images to index },
                                                onLongPress = { actionsMessage = message },
                                            )
                                            // The latest question gets a visible edit button; the bubble's ellipsis opens every action.
                                            AnimatedVisibility(state.conversation.isChat && message.turnId == latestUserTurnId && !state.busy,
                                                enter = fadeIn(fastEffectsSpec()) + scaleIn(initialScale = 0.8f, animationSpec = fastEffectsSpec()),
                                                exit = fadeOut(fastEffectsSpec())) {
                                                com.androidharness.app.ui.common.FilledTonalIconButton(onClick = { viewModel.beginEdit(message) },
                                                    modifier = Modifier.padding(top = 4.dp).size(34.dp),
                                                    colors = androidx.compose.material3.IconButtonDefaults.filledTonalIconButtonColors(
                                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
                                                    Icon(Icons.Outlined.Edit, uiContext.getString(R.string.settings_action_edit), Modifier.size(16.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                                message.turnId?.let { userItemIndexes[it] = userIndex }
                            }
                            Role.ASSISTANT -> {
                                val canRewind = message.turnId != null &&
                                    message.turnId in state.turnsWithCheckpoints
                                val isTurnFinal = message.id == turnFinalAssistantIds[message.turnId]
                                val isVisibleSubstantive = message.id in visibleSubstantiveIds
                                val isTurnRunning = state.busy && (message.turnId == state.currentTurnId ||
                                    (state.currentTurnId == null && message.turnId == state.messages.lastOrNull { it.turnId != null }?.turnId))
                                if (state.conversation.isChat) {
                                    val conversationTurn = message.turnId?.let { tid ->
                                        chatTurns[tid] ?: state.messages.filter { it.turnId == tid }
                                    }.orEmpty().ifEmpty { listOf(message) }
                                    val activityKey = message.turnId ?: messageKey
                                    if (renderedChatActivities.add(activityKey)) {
                                        chatActivityItem(activityKey, conversationTurn, isTurnRunning, chatStreamCommitted)
                                    }
                                    // Progress prose stays in the chronological disclosure; only the answer renders here.
                                    val answerItemIndex = nextItemIndex
                                    if (message.text.isNotBlank() && message.toolCalls.isEmpty() && (isTurnFinal || isVisibleSubstantive || message.turnId == null)) indexedItem(key = "chat-$messageKey-answer", contentType = ChatListContentType.AssistantText) {
                                        val headingAnchors = remember(message.text) { com.androidharness.app.ui.chat.components.HeadingAnchors() }
                                        Column(Modifier.onGloballyPositioned { headingAnchors.root = it }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            val replyText = remember(message.text) { com.androidharness.app.core.response.ChatRichResponse.normalize(message.text) }
                                            if (!isTurnRunning) com.androidharness.app.ui.chat.components.AnswerOutlineButton(headingAnchors) { y ->
                                                pinnedToBottom = false
                                                returnToQuestion = false
                                                userAwayFromBottom = true
                                                scope.launch { listState.animateScrollToItem(answerItemIndex, (y - 12 * density.density).toInt().coerceAtLeast(0)) }
                                            }
                                            com.androidharness.app.ui.chat.components.QuoteReplySelection(onQuote = { selected ->
                                                attachedConceptJson = null
                                                attachedResponseJson = ResponseAttachment(uiContext.getString(R.string.chat_quoted_text), selected.take(1500)).encode()
                                                if (selected.length > 1500) scope.launch { snackbar.showSnackbar(uiContext.getString(R.string.chat_quote_shortened)) }
                                                quoteComposerFocus?.requestFocus()
                                                scheduleKeyboard?.show()
                                                pinnedToBottom = false
                                            }) {
                                                CompositionLocalProvider(
                                                    com.androidharness.app.ui.chat.components.LocalChatImageSources provides imageSources,
                                                    com.androidharness.app.ui.chat.components.LocalChatImageOpen provides { url -> viewerImageUrl = url },
                                                    LocalChatImagesEnabled provides (effectiveImageFrequency != com.androidharness.app.data.ImageFrequency.NONE),
                                                    com.androidharness.app.ui.chat.components.LocalHeadingAnchors provides headingAnchors,
                                                ) {
                                                    AssistantText(replyText, showPreviewChip = false, chatImages = responseImages,
                                                        onFollowUp = { action ->
                                                            attachedConceptJson = null
                                                            attachedResponseJson = ResponseAttachment(action.title, action.context).encode()
                                                            setComposerText(listOf(composerText.trim(), action.prompt).filter(String::isNotBlank).joinToString("\n\n"))
                                                        }, onOpenUrl = { url -> webPreviewUrl = url; showWebPreview = true })
                                                }
                                            }
                                            if (isTurnFinal && message.toolCalls.isEmpty() && !isTurnRunning) {
                                                if (message.turnId == latestUserTurnId) {
                                                    val followUps = message.generation.followUps
                                                    val searched = conversationTurn.any { turnMessage -> turnMessage.toolCalls.any { it.name == "web_search" } }
                                                    val digDeeper: (() -> Unit)? = if (searched && !state.busy) ({ viewModel.digDeeper() }) else null
                                                    if (followUps.isNotEmpty() || digDeeper != null) {
                                                        com.androidharness.app.ui.chat.components.FollowUpChips(followUps, digDeeper) { suggestion ->
                                                            attachedConceptJson = null
                                                            attachedResponseJson = null
                                                            setComposerText(suggestion)
                                                            quoteComposerFocus?.requestFocus()
                                                            scheduleKeyboard?.show()
                                                        }
                                                    }
                                                }
                                                com.androidharness.app.ui.chat.components.ChatSources(conversationTurn) { url -> webPreviewUrl = url; showWebPreview = true }
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    CopyIconButton(replyText)
                                                    message.id?.let { id ->
                                                        com.androidharness.app.ui.chat.components.SaveAnswerIconButton(
                                                            saved = id in savedAnswerIds, onToggle = { toggleSavedAnswer(message) })
                                                    }
                                                    message.id?.let { id -> SpeakIconButton(
                                                        active = ttsState.messageId == id,
                                                        preparing = ttsState.messageId == id && ttsState.phase == TtsPhase.PREPARING,
                                                        onClick = { viewModel.container.tts.toggle(id, replyText) }) }
                                                    if (message.turnId != null && message.turnId == latestUserTurnId) {
                                                        IconButton(
                                                            onClick = { retrySameModelAllowed = !PausedReason.policyResendBlocked(state.taskControl.reason, state.activeProviderId, state.activeModel, state.taskControl.provider?.id ?: state.activeProviderId, state.taskControl.provider?.model ?: state.activeModel); retryExcludeProviderId = if (PausedReason.isUserBlocked(state.taskControl.reason)) state.taskControl.provider?.id ?: state.activeProviderId else null; retryRequest = { model -> viewModel.regenerate(message, model) } },
                                                            enabled = !state.busy && !state.conversationSaving,
                                                        ) {
                                                            Icon(Icons.Outlined.Refresh, uiContext.getString(R.string.ui_regenerate),
                                                                Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                                        }
                                                    }
                                                    ResponseActions(
                                                        onReply = { viewModel.beginReply(message, message.text) },
                                                        onFork = { viewModel.requestFork(message) { onNavigateToSession(it) } },
                                                        onUndo = null,
                                                        onRegenerate = if (!state.busy && com.androidharness.app.core.ChatTurnActions.userMessageFor(state.messages, message.turnId) != null)
                                                            ({ retrySameModelAllowed = !PausedReason.policyResendBlocked(state.taskControl.reason, state.activeProviderId, state.activeModel, state.taskControl.provider?.id ?: state.activeProviderId, state.taskControl.provider?.model ?: state.activeModel); retryExcludeProviderId = if (PausedReason.isUserBlocked(state.taskControl.reason)) state.taskControl.provider?.id ?: state.activeProviderId else null; retryRequest = { model -> viewModel.regenerate(message, model) } }) else null,
                                                        onDelete = if (!state.busy) ({ confirmingDelete = message }) else null,
                                                        copyText = replyText,
                                                        turnMessages = conversationTurn,
                                                        toolResults = toolResults,
                                                        message = message,
                                                        details = {
                                                            message.generation.model?.let { model ->
                                                                Text(
                                                                    uiContext.getString(
                                                                        R.string.chat_answered_by,
                                                                        com.androidharness.app.core.ChatExperience.modelLabel(model) ?: model,
                                                                    ),
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                                )
                                                            }
                                                        },
                                                    )
                                                }
                                                state.sessionId?.let { sid ->
                                                    com.androidharness.app.ui.chat.components.ChatAnswerVersions(
                                                        sid, state.messages, viewModel.container.sessions,
                                                        turnId = message.turnId, readOnly = message.turnId != latestUserTurnId,
                                                        onOpenUrl = { url -> webPreviewUrl = url; showWebPreview = true },
                                                        enabled = message.turnId != latestUserTurnId || (!state.busy && !state.conversationSaving),
                                                        onSelect = viewModel::selectAnswerVersion)
                                                }
                                                if (com.androidharness.app.core.ChatActivityPresentation.savedMemory(conversationTurn)) {
                                                    com.androidharness.app.ui.chat.components.ChatMemoryReceipt(conversationTurn, viewModel.container, state.busy)
                                                }
                                                message.turnId?.let { turnHistory[it] }?.let { matches ->
                                                    com.androidharness.app.ui.chat.components.ChatHistoryCards(matches, ::openHistoryMatch)
                                                }
                                            }
                                        }
                                    }
                                    continue
                                }
                                val activity = turnActivities[message.turnId].orEmpty()
                                val isSearchTurn = activeFindId != null && message.turnId == searchTurnId
                                val hasFinishedActivity = !isTurnRunning && !isSearchTurn && activity.isNotEmpty()
                                if (hasFinishedActivity && !isTurnFinal && !isVisibleSubstantive) continue
                                if (!hasFinishedActivity && message.id !in codePlan.foldedThinking && (message.thinking.isNotBlank() || (message.generation.reasoningTokens ?: 0) > 0)) {
                                    indexedItem(key = "message-$messageKey-thinking", contentType = ChatListContentType.Thinking) {
                                        Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                            ThinkingBlock(message.thinking, thinkingMs = message.thinkingMs, reasoningTokens = message.generation.reasoningTokens, format = message.generation.state?.format, activityCalls = message.toolCalls, autoExpand = !appSettings.chatKeepThinkingCollapsed,
                                                stateKey = "chat:${state.sessionId.orEmpty()}:message:$messageKey:thinking")
                                        }
                                    }
                                }
                                if (message.text.isNotBlank() || hasFinishedActivity) {
                                    indexedItem(key = "message-$messageKey-text", contentType = ChatListContentType.AssistantText) {
                                        Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                            Column {
                                                val used = skillUsedByMessage[message.id].orEmpty()
                                                if (used.isNotEmpty()) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                        modifier = Modifier.padding(bottom = 4.dp),
                                                    ) {
                                                        used.forEach { SkillUsedBadge(it) }
                                                    }
                                                }
                                                if (message.text.isNotBlank()) {
                                                    Text("ANDROIDHARNESS", style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                                                }
                                                AssistantText(
                                                    message.text,
                                                    showPreviewChip = isTurnFinal && !isTurnRunning,
                                                    onFollowUp = { action ->
                                                        attachedConceptJson = null
                                                        attachedResponseJson = ResponseAttachment(action.title, action.context).encode()
                                                        setComposerText(listOf(composerText.trim(), action.prompt).filter { it.isNotBlank() }.joinToString("\n\n"))
                                                    },
                                                    onOpenUrl = { url ->
                                                        webPreviewUrl = url
                                                        showWebPreview = true
                                                    },
                                                )
                                                if (state.conversation.sourceChatId != null &&
                                                    com.androidharness.app.data.isCodeHandoffGreeting(message.text)) {
                                                    com.androidharness.app.ui.chat.components.ChatFromChatBadge(
                                                        onClick = { state.conversation.sourceChatId?.let(onNavigateToSession) },
                                                        modifier = Modifier.padding(top = 8.dp),
                                                    )
                                                }
                                                val edits = state.fileEditsByTurn[message.turnId].orEmpty()
                                                if (isTurnFinal && !isTurnRunning && edits.isNotEmpty()) {
                                                    FileEditsCard(
                                                        edits = edits,
                                                        onOpenFile = onOpenFile,
                                                        onReviewFile = { path -> message.turnId?.let { diffFile = it to path } },
                                                        modifier = Modifier.padding(top = 8.dp),
                                                    )
                                                }
                                                if (hasFinishedActivity && isTurnFinal) {
                                                    val userAt = turnFirstUserTimes[message.turnId]
                                                    Box(Modifier.padding(top = 18.dp)) {
                                                        TurnActivityCard(
                                                            calls = activity.flatMap { it.toolCalls }, results = toolResults,
                                                            fileEdits = edits,
                                                            workedLabel = userAt?.let { formatDuration((message.createdAt - it).coerceAtLeast(0)) }.orEmpty(),
                                                            activity = activity, onOpenFile = onOpenFile, showLiveCode = state.showLiveCode,
                                                            onWatchBrowser = ::watchBrowser, browserTargets = browserTargets,
                                                            autoExpand = !appSettings.chatKeepThinkingCollapsed,
                                                            stateKeyPrefix = "chat:${state.sessionId.orEmpty()}:turn:${message.turnId.orEmpty()}",
                                                        )
                                                    }
                                                }
                                                if (isTurnFinal && !isTurnRunning &&
                                                    (edits.isNotEmpty() || turnVerification[message.turnId].orEmpty().isNotEmpty())) {
                                                    com.androidharness.app.ui.chat.components.VerificationCard(turnVerification[message.turnId].orEmpty())
                                                }
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    CopyIconButton(message.text)
                                                    message.id?.let { messageId ->
                                                        val isThisMessage = ttsState.messageId == messageId
                                                        SpeakIconButton(
                                                            active = isThisMessage,
                                                            preparing = isThisMessage && ttsState.phase == TtsPhase.PREPARING,
                                                            onClick = {
                                                                viewModel.container.tts.toggle(messageId, message.text)
                                                            },
                                                        )
                                                    }
                                                    ResponseActions(
                                                        onReply = { viewModel.beginReply(message, message.text) },
                                                        onFork = { viewModel.requestFork(message) { onNavigateToSession(it) } },
                                                        onUndo = if (canRewind) ({ message.turnId?.let { confirmRewindTurn = it } }) else null,
                                                        onRegenerate = if (!state.busy && com.androidharness.app.core.ChatTurnActions.userMessageFor(state.messages, message.turnId) != null)
                                                            ({ retrySameModelAllowed = !PausedReason.policyResendBlocked(state.taskControl.reason, state.activeProviderId, state.activeModel, state.taskControl.provider?.id ?: state.activeProviderId, state.taskControl.provider?.model ?: state.activeModel); retryExcludeProviderId = if (PausedReason.isUserBlocked(state.taskControl.reason)) state.taskControl.provider?.id ?: state.activeProviderId else null; retryRequest = { model -> viewModel.regenerate(message, model) } }) else null,
                                                        onDelete = if (!state.busy) ({ confirmingDelete = message }) else null,
                                                        copyText = message.text,
                                                        turnMessages = state.messages.filter { it.turnId != null && it.turnId == message.turnId }.ifEmpty { listOf(message) },
                                                        toolResults = toolResults,
                                                        message = message,
                                                        details = {
                                                            Column {
                                                                message.generation.model?.let { model ->
                                                                    Text(
                                                                        uiContext.getString(
                                                                            R.string.chat_answered_by,
                                                                            com.androidharness.app.core.ChatExperience.modelLabel(model) ?: model,
                                                                        ),
                                                                        style = MaterialTheme.typography.labelSmall,
                                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                                    )
                                                                }
                                                                val duration = turnFirstUserTimes[message.turnId]?.let { message.createdAt - it }
                                                                Text(turnPerformanceLabel(duration, turnSpeeds[message.turnId]),
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                                                            }
                                                        },
                                                    )
                                                    if (isTurnFinal && !isTurnRunning) {
                                                        val duration = turnFirstUserTimes[message.turnId]?.let {
                                                            message.createdAt - it
                                                        }
                                                        val timestamp = message.createdAt.takeIf { it > 0 }?.let {
                                                            android.text.format.DateFormat.getTimeFormat(toastContext)
                                                                .format(java.util.Date(it))
                                                        }
                                                        val models = turnModels[message.turnId].orEmpty()
                                                        val label = listOfNotNull(
                                                            duration?.let { formatDuration(it.coerceAtLeast(0)) },
                                                            timestamp,
                                                        ).joinToString(" · ")
                                                        if (label.isNotBlank() || models.isNotEmpty()) {
                                                            Spacer(Modifier.weight(1f))
                                                            // The model sits on its own quieter line, so a long id never squeezes the time.
                                                            Column(Modifier.weight(1f, fill = false), horizontalAlignment = Alignment.End) {
                                                                if (label.isNotBlank()) Text(
                                                                    label,
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                )
                                                                if (models.isNotEmpty()) Text(
                                                                    models.joinToString(", "),
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.MiddleEllipsis,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                                if (isTurnFinal && !isTurnRunning) {
                                                    CacheUsageFooter(state.turnCacheUsage[message.turnId].orEmpty(),
                                                        speed = turnSpeeds[message.turnId])
                                                }
                                            }
                                        }
                                    }
                                }
                                if (isTurnFinal && !isTurnRunning) message.turnId?.let { turnHistory[it] }?.let { matches ->
                                    indexedItem(key = "message-$messageKey-history", contentType = ChatListContentType.History) {
                                        com.androidharness.app.ui.chat.components.ChatHistoryCards(matches, ::openHistoryMatch)
                                    }
                                }
                                if (isTurnFinal && !isTurnRunning && !state.conversation.isChat) message.turnId?.let { finishedSubagentsByTurn[it] }?.let { runs ->
                                    indexedItem(key = "message-$messageKey-subagent-tree", contentType = ChatListContentType.Subagents) {
                                        Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                            com.androidharness.app.ui.chat.components.SubagentTreeCard(runs, onOpenSubagent)
                                        }
                                    }
                                }
                                if (isTurnRunning || isSearchTurn) {
                                    val taskCalls = message.toolCalls.filter { it.name == "task" && (isSearchTurn || it.id !in subagentResults) }
                                    val otherCalls = message.toolCalls.filter { it.name != "task" }
                                    if (taskCalls.size >= 2) {
                                        indexedItem(key = "message-$messageKey-subagents", contentType = ChatListContentType.Subagents) {
                                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                                SubagentPagerCard(
                                                    calls = taskCalls,
                                                    results = toolResults,
                                                    runningIds = runningIds,
                                                    subagentSteps = state.subagentSteps,
                                                    onOpen = onOpenSubagent,
                                                )
                                            }
                                        }
                                    } else if (taskCalls.size == 1) {
                                        val call = taskCalls[0]
                                        indexedItem(key = "message-$messageKey-subagent-${call.id}", contentType = ChatListContentType.Subagent) {
                                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                                SubagentCard(
                                                    call = call,
                                                    steps = state.subagentSteps[call.id].orEmpty(),
                                                    result = toolResults[call.id],
                                                    running = call.id in runningIds,
                                                    onOpenFile = onOpenFile,
                                                    onOpenFull = { onOpenSubagent(call.id) },
                                                )
                                            }
                                        }
                                    }
                                    val slots = message.id?.let { codePlan.slots[it] }
                                    if (slots != null) {
                                        for (slot in slots) when (slot) {
                                            is com.androidharness.app.agent.CodeActivityGroups.Slot.Explore ->
                                                indexedItem(key = "message-${slot.group.key}", contentType = ChatListContentType.Tools) {
                                                    Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                                        com.androidharness.app.ui.chat.components.ExploreGroupCard(
                                                            group = slot.group,
                                                            results = toolResults,
                                                            runningIds = runningIds,
                                                            live = isTurnRunning,
                                                            onOpenFile = onOpenFile,
                                                            awaitingApprovalId = state.pendingApproval?.call?.id.takeIf { isTurnRunning },
                                                            onWatchBrowser = ::watchBrowser,
                                                            browserTargets = browserTargets,
                                                            autoExpand = !appSettings.chatKeepThinkingCollapsed,
                                                            stateKeyPrefix = "chat:${state.sessionId.orEmpty()}",
                                                        )
                                                    }
                                                }
                                            is com.androidharness.app.agent.CodeActivityGroups.Slot.Single -> {
                                                val call = slot.call
                                                indexedItem(key = "message-$messageKey-tool-${call.id}", contentType = ChatListContentType.Tool) {
                                                    Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                                        ToolCallCard(
                                                            call = call,
                                                            result = toolResults[call.id],
                                                            running = call.id in runningIds,
                                                            onOpenFile = onOpenFile,
                                                            showLiveCode = state.showLiveCode,
                                                            codeDraft = if (isTurnRunning) state.codeDrafts[call.id] else null,
                                                            awaitingApproval = isTurnRunning && state.pendingApproval?.call?.id == call.id,
                                                            onWatchBrowser = ::watchBrowser,
                                                            browserTarget = browserTargets[call.id],
                                                            packageProgress = state.packageProgress[call.id],
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    } else if (otherCalls.size >= 3 && otherCalls.none { BrowserToolActivity.isBrowserTool(it.name) || it.name == "pkg_install" || it.name == "android_sdk_install" || it.name == "github_create_pull_request" } && !(state.showLiveCode && otherCalls.any {
                                            it.name in com.androidharness.app.agent.LiveCodePreview.tools })) {
                                        indexedItem(key = "message-$messageKey-tools", contentType = ChatListContentType.Tools) {
                                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                                ToolGroupCard(
                                                    calls = otherCalls,
                                                    results = toolResults,
                                                    runningIds = runningIds,
                                                    onOpenFile = onOpenFile,
                                                    subagentSteps = state.subagentSteps,
                                                    showLiveCode = state.showLiveCode,
                                                    onWatchBrowser = ::watchBrowser,
                                                    browserTargets = browserTargets,
                                                    packageProgress = state.packageProgress,
                                                )
                                            }
                                        }
                                    } else {
                                        for ((callIndex, call) in otherCalls.withIndex()) {
                                            indexedItem(key = "message-$messageKey-tool-$callIndex-${call.id}", contentType = ChatListContentType.Tool) {
                                                Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                                    ToolCallCard(
                                                        call = call,
                                                        result = toolResults[call.id],
                                                        running = call.id in runningIds,
                                                        onOpenFile = onOpenFile,
                                                        showLiveCode = state.showLiveCode,
                                                        codeDraft = if (isTurnRunning) state.codeDrafts[call.id] else null,
                                                        awaitingApproval = isTurnRunning && state.pendingApproval?.call?.id == call.id,
                                                        onWatchBrowser = ::watchBrowser,
                                                        browserTarget = browserTargets[call.id],
                                                        packageProgress = state.packageProgress[call.id],
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Role.TOOL -> if (message.generation.storageAccess != null) {
                                val receipt = message.generation.storageAccess
                                indexedItem(key = "message-$messageKey-storage", contentType = ChatListContentType.History) {
                                    Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                        com.androidharness.app.ui.chat.components.StorageAccessCard(receipt)
                                    }
                                }
                            }
                            Role.SYSTEM -> {
                                if (state.conversation.isChat) continue
                                if (message.text.startsWith("Compaction failed:") || message.text.startsWith("Compaction stopped.") ||
                                    message.text.startsWith("Chat compacted, but")) {
                                    indexedItem(key = "message-$messageKey-system", contentType = ChatListContentType.System) {
                                        CompactionResultCard(message.text,
                                            showRetry = state.messages.lastOrNull { m ->
                                                m.role == Role.SYSTEM && (m.text.startsWith("Compaction failed:") || m.text.startsWith("Compaction stopped.") ||
                                                    m.text.startsWith(com.androidharness.app.agent.ContextHygiene.COMPACTION_NOTICE_PREFIX))
                                            }?.id == message.id,
                                            busy = state.busy, onRetry = { viewModel.send("/compact") })
                                    }
                                } else if (message.text.startsWith(com.androidharness.app.agent.ContextHygiene.COMPACTION_NOTICE_PREFIX) &&
                                    !com.androidharness.app.agent.ContextHygiene.isDuplicateCompactionNotice(
                                        state.messages.getOrNull(messageIndex - 1)?.text, message.text)) {
                                    indexedItem(key = "message-$messageKey-system", contentType = ChatListContentType.System) {
                                        Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                            CompactionNoticeLine()
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (state.conversation.isChat && !state.busy && state.taskControl.resumable) {
                        indexedItem(key = "chat-recovery", contentType = ChatListContentType.AssistantText) {
                            com.androidharness.app.ui.chat.components.ChatRecovery(
                                state.taskControl.reason,
                                onContinue = viewModel::resumeInterruptedTask,
                                onRetry = {
                                    // After a policy block the dialog must
                                    // not offer the model that filtered
                                    // this history (unless already switched).
                                    retrySameModelAllowed = !PausedReason.policyResendBlocked(
                                        state.taskControl.reason,
                                        state.activeProviderId, state.activeModel,
                                        state.taskControl.provider?.id ?: state.activeProviderId,
                                        state.taskControl.provider?.model ?: state.activeModel)
                                    retryExcludeProviderId =
                                        if (PausedReason.isUserBlocked(state.taskControl.reason))
                                            state.taskControl.provider?.id ?: state.activeProviderId
                                        else null
                                    retryRequest = { model -> viewModel.retryLatestResponse(model) }
                                },
                                provider = state.taskControl.provider,
                                onEditPrompt = { showResumePrompt = true },
                                onResetPrompt = state.taskControl.resumePrompt?.let { { viewModel.saveResumePrompt(null) } },
                                customPrompt = state.taskControl.resumePrompt != null || state.resumePrompt.isNotBlank(),
                                onCompact = viewModel::compactChat,
                                targetProviderId = state.activeProviderId,
                                targetModelId = state.activeModel,
                                blockedProviderId = state.taskControl.provider?.id,
                                blockedModelId = state.taskControl.provider?.model)
                            state.sessionId?.let { sid ->
                                com.androidharness.app.ui.chat.components.ChatAnswerVersions(
                                    sid, state.messages, viewModel.container.sessions, enabled = true,
                                    onSelect = viewModel::selectAnswerVersion)
                            }
                        }
                    }

                    if (!state.conversation.isChat && shouldShowTaskProgress(state.taskControl, state.busy)) {
                        indexedItem(key = "task-progress", contentType = ChatListContentType.Approval) {
                            TaskProgressCard(
                                record = state.taskControl, busy = state.busy,
                                onResume = viewModel::resumeInterruptedTask,
                                onSettings = { showContext = true },
                                onEditPrompt = { showResumePrompt = true },
                                onResetPrompt = state.taskControl.resumePrompt?.let { { viewModel.saveResumePrompt(null) } },
                                customPrompt = state.taskControl.resumePrompt != null || state.resumePrompt.isNotBlank(),
                                onDismiss = viewModel::dismissPausedTask,
                                onWaitLonger = { showStallTimeout = true },
                                onCompact = { viewModel.send("/compact") },
                                onDropLastToolResult =
                                    if (com.androidharness.app.data.lastDroppableToolResult(state.messages) != null)
                                        viewModel::dropLastToolResultAndResume else null,
                                onSwitchModel = {
                                    activeModelPickerTarget = state.modelSelectionTarget
                                },
                                targetProviderId = state.activeProviderId,
                                targetModelId = state.activeModel,
                                blockedProviderId = state.taskControl.provider?.id,
                                blockedModelId = state.taskControl.provider?.model,
                            )
                        }
                    }

                    // Live streaming items are rendered only while not yet in the committed list.
                    val streamAlreadyCommitted = state.streamingMessageId != null &&
                        state.messages.any { it.id == state.streamingMessageId }
                    val liveTurn = state.currentTurnId?.let { chatTurns[it] }.orEmpty()
                    if (state.conversation.isChat && state.busy && state.currentTurnId !in renderedChatActivities) {
                        chatActivityItem(state.currentTurnId, liveTurn, running = true, committed = streamAlreadyCommitted)
                    }

                    if (!streamAlreadyCommitted) {
                        val streamKey = state.streamingMessageId ?: state.currentTurnId ?: "idle"
                        if (!state.conversation.isChat && hasStreamingThinking) {
                            indexedItem(key = "message-$streamKey-thinking", contentType = ChatListContentType.Thinking) {
                                    Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                        ThinkingBlock(streamingThinkingState.value.orEmpty(),
                                            live = !state.streamingCommitted && state.thinkingTiming.startedAt != null,
                                            timing = state.thinkingTiming, reasoningTokens = state.reasoningTokens,
                                            autoExpand = !appSettings.chatKeepThinkingCollapsed,
                                            stateKey = "chat:${state.sessionId.orEmpty()}:message:$streamKey:thinking")
                                    }
                                }
                        }
                        if (hasStreamingText) {
                            // In chat the live disclosure above already shows
                            // progress; a blank dots bubble under it is noise.
                            // Text itself is read inside the item below, so a
                            // flush recomposes only this bubble.
                            if (!streamingTextBlank || (!state.conversation.isChat && state.compactionNote == null)) {
                                // Preserve the item identity and scroll offset when the same response is saved.
                                val answerKey = if (state.conversation.isChat) "chat-$streamKey-answer" else "message-$streamKey-text"
                                indexedItem(key = answerKey, contentType = ChatListContentType.AssistantText) {
                                    // Pace bursty chunks in both modes: unpaced Code
                                    // streaming recomposed and reparsed the markdown
                                    // tail on every token chunk.
                                    val shownText = rememberPacedText(streamingTextState.value.orEmpty(), live = !state.streamingCommitted)
                                    Column(if (state.conversation.isChat) Modifier.keepLiveHeight(!state.streamingCommitted, shownText.length) else Modifier) {
                                    AssistantText(
                                        chatImages = responseImages,
                                        text = if (state.conversation.isChat) com.androidharness.app.core.response.ChatRichResponse.normalize(shownText, !state.streamingCommitted) else shownText,
                                        streaming = !state.streamingCommitted,
                                        onOpenUrl = { url ->
                                            webPreviewUrl = url
                                            showWebPreview = true
                                        },
                                    )
                                    // The sites the answer is built from, hopping in one by one under the live text.
                                    if (state.conversation.isChat && !state.streamingCommitted) {
                                        val liveSources = remember(liveTurn) { com.androidharness.app.core.ChatActivityPresentation.sources(liveTurn) }
                                        com.androidharness.app.ui.chat.components.LiveSourceChips(liveSources, state.currentTurnId,
                                            onOpenUrl = { url -> webPreviewUrl = url; showWebPreview = true },
                                            modifier = Modifier.padding(top = 6.dp))
                                    }
                                    }
                                }
                            }
                        }
                    }

                    withdrawnDraft?.takeIf { streamingTextBlank }?.let { draft ->
                        indexedItem(key = "chat-${state.currentTurnId}-draft", contentType = ChatListContentType.AssistantText) {
                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = fastEffectsSpec())) {
                                com.androidharness.app.ui.chat.components.WithdrawnDraft(
                                    remember(draft) { com.androidharness.app.core.response.ChatRichResponse.normalize(draft) })
                            }
                        }
                    }

                    if (!state.conversation.isChat && state.showLiveCode) {
                        state.codeDrafts.values.filter { it.id !in committedCallIds }.forEach { draft ->
                            indexedItem(key = "draft-code-${state.currentTurnId}-${draft.id}", contentType = ChatListContentType.Tool) {
                                com.androidharness.app.ui.chat.components.LiveCodeCard(
                                    draft = draft,
                                    awaitingApproval = state.pendingApproval?.call?.id == draft.id,
                                    onOpenFile = onOpenFile,
                                )
                            }
                        }
                    }

                    state.pendingApproval?.let { approval ->
                        indexedItem(key = "approval", contentType = ChatListContentType.Approval) {
                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                ApprovalCard(
                                    approval = approval,
                                    onApprove = viewModel::approve,
                                    onDeny = viewModel::deny,
                                )
                            }
                        }
                    }

                    (state.pendingEnvironment ?: state.installingEnvironment)?.takeUnless { state.conversation.isChat }?.let { request ->
                        indexedItem(key = "env-install", contentType = ChatListContentType.Environment) {
                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                EnvironmentInstallCard(
                                    request = request,
                                    envState = state.envState,
                                    onInstall = viewModel::approveEnvironmentInstall,
                                    onSkip = viewModel::denyEnvironmentInstall,
                                    installStarted = state.installingEnvironment != null,
                                )
                            }
                        }
                    }

                    state.pendingQuestion?.let { question ->
                        indexedItem(key = "question", contentType = ChatListContentType.Question) {
                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                QuestionCard(
                                    question = question,
                                    onAnswer = viewModel::answerQuestion,
                                    autoContinueAt = state.questionAutoAt,
                                )
                            }
                        }
                    }

                    state.pendingPlan?.let { plan ->
                        indexedItem(key = "plan", contentType = ChatListContentType.Plan) {
                            Box(Modifier.animateItem(fadeInSpec = fastEffectsSpec(), placementSpec = null, fadeOutSpec = null)) {
                                PlanApprovalCard(
                                    plan = plan,
                                    onApprove = viewModel::executePendingPlan,
                                    onDiscard = viewModel::discardPendingPlan,
                                )
                            }
                        }
                    }
                    if (!state.busy && codeHandoff != null) {
                        indexedItem(key = "chat-code-handoff-${state.sessionId}", contentType = ChatListContentType.Handoff) {
                            com.androidharness.app.ui.chat.components.ChatCodeHandoffCard(
                                offer = codeHandoff, enabled = !state.conversationSaving,
                                onClick = { showCodeHandoff = true }, modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                    if (state.conversation.isChat && latestTurnStarted) {
                        item(key = "chat-turn-space", contentType = ChatListContentType.Empty) {
                            val space = remainingTurnSpace(latestTurnKeys)
                            androidx.compose.runtime.SideEffect { chatTrailingSpace.intValue = space + chatGapPx }
                            Spacer(Modifier.fillMaxWidth().height(with(density) { space.toDp() }))
                        }
                    }
                }
            }

                // Floating jump-to-latest button while detached from the
                // bottom; pulses when new content lands while away.
                // @-mention file picker: a trailing @path token opens the
                // workspace file list; picking rewrites the token in place.
                val mention = remember(composerText) { MentionToken.parse(composerText) }
                if (!state.conversation.isChat && mention != null && attachedSkill == null) {
                    LaunchedEffect(mention != null) { viewModel.loadMentionFiles() }
                    MentionSuggestions(
                        files = state.mentionFiles,
                        query = mention.second,
                        loading = state.mentionFiles.isEmpty(),
                        onPick = { path ->
                            setComposerText(composerText.substring(0, mention.first) + "@$path ")
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp),
                    )
                } else if (!state.conversation.isChat) {
                    SlashSuggestions(
                        state = state,
                        menu = slashMenu,
                        expanded = slashExpanded && attachedSkill == null,
                        onPick = { entry ->
                            // Words typed before or after the "/" word go with the command.
                            val rest = (slashMenu as? SlashCommands.MenuQuery.Typing)
                                ?.let { SlashCommands.textAround(composerText, it.start, it.end) }.orEmpty()
                            when (val action = SlashCommands.pick(entry.command, rest, entry.kind)) {
                                is SlashCommands.Pick.AttachSkill -> {
                                    attachedSkill = action.name
                                    setComposerText(action.leftover)
                                    slashExpanded = false
                                }
                                is SlashCommands.Pick.Insert -> {
                                    setComposerText(action.text)
                                    slashExpanded = true
                                }
                                is SlashCommands.Pick.Send -> {
                                    viewModel.send(action.text)
                                    setComposerText(action.keep)
                                    attachedSkill = null
                                    slashExpanded = false
                                }
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 3.dp),
                    )
                }
                val fabBottomPadding by animateDpAsState(
                    targetValue = if (snackbar.currentSnackbarData != null) 68.dp else 10.dp,
                    label = "fab-bottom-pad",
                )
                // Lines of reply that landed since the reader scrolled away, shown on the button.
                val latestAssistant = remember(state.messages) {
                    state.messages.lastOrNull { it.role == Role.ASSISTANT && it.toolCallId == null }
                }
                val latestReplyId = state.streamingMessageId ?: latestAssistant?.id
                var awayFrom by remember { mutableStateOf<Pair<String?, Int>?>(null) }
                var newLines by remember { mutableStateOf(0) }
                // Only scan for the away-from-bottom badge, and only while it
                // is visible. snapshotFlow keeps the full reply text out of
                // root composition while streaming.
                LaunchedEffect(showJumpToLatest, latestReplyId, latestAssistant?.id) {
                    if (!showJumpToLatest) {
                        awayFrom = null
                        newLines = 0
                        return@LaunchedEffect
                    }
                    val startText = streamingTextState.value ?: latestAssistant?.text.orEmpty()
                    val start = latestReplyId to startText.length
                    awayFrom = start
                    snapshotFlow { streamingTextState.value }.collect { streamed ->
                        val latestReply = streamed ?: latestAssistant?.text.orEmpty()
                        newLines = (if (start.first == latestReplyId) latestReply.drop(start.second) else latestReply)
                            .lines().count { it.isNotBlank() }
                    }
                }
                ScrollToBottomFab(
                    visible = showJumpToLatest,
                    unread = unreadWhileAway,
                    newLines = newLines,
                    onJump = {
                        showJumpToLatest = false
                        unreadWhileAway = false
                        returnToQuestion = false
                        userAwayFromBottom = false
                        pinnedToBottom = true
                        lastAnchoredTurnId = latestUserTurnId
                        scope.launch { listState.scrollToEnd(liveTail()) { pinnedToBottom && !gestureActive.value } }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = if (!state.conversation.isChat && subagentResults.isNotEmpty()) 80.dp else 16.dp,
                            bottom = fabBottomPadding),
                )
                SwipeDismissibleSnackbarHost(
                    hostState = snackbar,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    snackbar = { data ->
                        Snackbar(
                            snackbarData = data,
                            shape = RoundedCornerShape(14.dp),
                            containerColor = MaterialTheme.colorScheme.inverseSurface,
                            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                            actionColor = MaterialTheme.colorScheme.inversePrimary,
                        )
                    },
                )
                }

                if (!state.conversation.isChat) com.androidharness.app.ui.chat.components.FloatingSubagentDock(
                    state.sessionId, viewModel.container.runManager, onOpenSubagent,
                    composerText = composerText)

                if (!state.conversation.isChat && state.showTodoList) {
                    com.androidharness.app.ui.chat.components.FloatingTaskDock(state.sessionId, state.todos, busy = state.busy)
                }

                // While the "/" or "@" menu is open it sits right on the composer; the strip
                // of run details below the chat steps aside instead of showing between them.
                val suggestionsOpen = !state.conversation.isChat && attachedSkill == null &&
                    ((slashExpanded && slashMenu != null) || MentionToken.parse(composerText) != null)
                if (!state.conversation.isChat && state.busy && !suggestionsOpen) {
                    Box(Modifier.padding(horizontal = 12.dp)) {
                        CacheUsageFooter(state.turnCacheUsage[state.currentTurnId].orEmpty(), running = true)
                    }
                }
                if (!suggestionsOpen) RunTipHost(
                    busy = state.busy,
                    isChat = state.conversation.isChat,
                    settings = globalSettings,
                    onShown = { cursor -> scope.launch { viewModel.container.settings.setRunTipCursor(cursor) } },
                    onOpen = { tip ->
                        tip.page?.let { viewModel.container.pendingSettingsScroll.value = settingsTarget(it, tip.anchor) }
                        onOpenSettings()
                    },
                    onTurnOff = { scope.launch { viewModel.container.settings.setRunTipsEnabled(false) } },
                )
                state.taskControl.goal?.takeIf { !suggestionsOpen }?.let { goal ->
                    com.androidharness.app.ui.chat.components.GoalProgressPill(goal, running = state.busy,
                        onClick = { viewModel.openGoalSheet() }, stalled = goalStalled, onResume = { viewModel.resumeGoal() })
                }
                // The queue card stays mounted while the "/" or "@" menu is
                // open: hiding it made the composer jump and took edit /
                // move / send-now away mid-draft. The menu overlays the
                // chat above it, so the two never overlap.
                MessageQueueCard(
                    queue = state.taskControl.queue,
                    onEdit = viewModel::editQueued, onMove = viewModel::moveQueued,
                    onSendNow = viewModel::sendQueuedNow,
                    busy = state.busy,
                    defaultSteering = globalSettings.steeringMode,
                )

                if (desktopLayout) {
                    attachedResponse?.let { ref -> com.androidharness.app.ui.chat.rich.ResponseContextChip(ref.title) { attachedResponseJson = null } }
                    attachedConcept?.let { concept ->
                        com.androidharness.app.ui.chat.components.ConceptAttachmentChip(concept) { attachedConceptJson = null }
                    }
                }

                state.compactionNote?.let { note ->
                    CompactionBanner(note, Modifier.padding(bottom = 6.dp))
                }

                LiveAgentStatusBar(
                    state = state,
                    hasStreamingThinking = hasStreamingThinking,
                    streamingTextBlank = streamingTextBlank,
                    hasStreamingText = hasStreamingText,
                    runActivityState = runActivityState,
                    currentActionState = currentActionState,
                    onLoopBreakerAction = viewModel::loopBreakerAction,
                )
                com.androidharness.app.ui.automation.ScheduledMessageRow(chatSchedules, scheduleConnection, scheduleNow) {
                    if (chatSchedules.size == 1) scheduleDraft = chatSchedules.first() else showScheduledList = true
                }
                val sendComposer: (SteeringMode?) -> Unit = { steering ->
                    val payload = ResponseAttachment.attach(ArtifactAttachment.attach(SlashCommands.composeSend(attachedSkill,
                        composerText.ifBlank { if (attachedConcept != null) "Revise this concept." else if (attachedResponse != null) "Help me with this response." else "" }), attachedConcept), attachedResponse)
                    if (payload.isNotBlank() || state.fileAttachments.isNotEmpty() || state.attachments.isNotEmpty() || state.replyQuote != null) {
                        // Keep the draft when a selection is still loading/saving or unavailable.
                        if (viewModel.send(payload, steering)) {
                            setComposerText("")
                            viewModel.saveDraft("", immediate = true)
                            attachedSkill = null
                            attachedConceptJson = null
                            attachedResponseJson = null
                            slashExpanded = false
                        }
                    }
                }
                MessageComposer(
                    contextRing = com.androidharness.app.ui.chat.components.rememberContextRing(
                        state = state,
                        onOpenLimits = { showContext = true },
                        // Chat mode has no /compact slash command: the
                        // literal text would append as a plain message
                        // (resending a policy-blocked history as-is).
                        onCompact = {
                            when (PausedReason.compactRoute(state.conversation.isChat)) {
                                PausedReason.CompactRoute.CHAT -> viewModel.compactChat()
                                PausedReason.CompactRoute.SLASH -> viewModel.send("/compact")
                            }
                        },
                    ),
                    permissionControl = if (state.conversation.isChat) null else {
                        {
                            com.androidharness.app.ui.chat.components.PermissionModeButton(
                                mode = state.permissionMode,
                                onSetMode = viewModel::setPermissionMode,
                            )
                        }
                    },
                    chatOnly = state.conversation.isChat,
                    sendAllowed = viewModel.attachmentBlockReason() == null,
                    sendBlockedReason = viewModel.attachmentBlockReason(),
                    defaultSteering = if (state.conversation.isChat) null else globalSettings.steeringMode,
                    attachments = {
                        if (!state.conversation.isChat && (state.mode == AgentMode.PLAN || state.dualPlanning)) {
                            androidx.compose.material3.InputChip(
                                selected = true,
                                onClick = { viewModel.setMode(AgentMode.ACT) },
                                label = {
                                    Text(
                                        uiContext.getString(
                                            if (state.dualPlanning) R.string.ui_dual_planning else R.string.ui_plan_mode),
                                        maxLines = 1,
                                    )
                                },
                                trailingIcon = {
                                    Icon(
                                        Icons.Filled.Close,
                                        uiContext.getString(R.string.settings_action_cancel),
                                        Modifier.size(14.dp),
                                    )
                                },
                                modifier = Modifier.padding(horizontal = 10.dp)
                                    .testTag("composer-plan-chip"),
                            )
                        }
                        state.replyQuote?.let { quote ->
                            androidx.compose.material3.InputChip(
                                selected = false,
                                onClick = viewModel::clearReply,
                                label = {
                                    Text(
                                        uiContext.getString(R.string.ui_reply) + " " + quote.chipLabel,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingIcon = {
                                    Icon(
                                        Icons.Filled.Close,
                                        uiContext.getString(R.string.settings_action_cancel),
                                        Modifier.size(14.dp),
                                    )
                                },
                                modifier = Modifier.padding(horizontal = 10.dp).widthIn(max = 340.dp),
                            )
                        }
                        attachedResponse?.let { ref -> com.androidharness.app.ui.chat.rich.ResponseContextChip(ref.title) { attachedResponseJson = null } }
                        attachedConcept?.let { concept ->
                            com.androidharness.app.ui.chat.components.ConceptAttachmentChip(concept) { attachedConceptJson = null }
                        }
                        com.androidharness.app.ui.chat.components.ComposerAttachmentTray(
                            images = state.attachments,
                            files = state.fileAttachments,
                            imports = state.attachmentImports,
                            imageDir = viewModel.container.images.imagesDir,
                            // Code models fall back gracefully, so only Chat warns about image support.
                            imageSupport = if (state.conversation.isChat) state.imageInputSupport() else true,
                            imagesAsText = state.readImageText,
                            onRemoveImage = viewModel::removeAttachment,
                            onRemoveFile = viewModel::removeFileAttachment,
                            onRemoveImport = viewModel::removeAttachmentImport,
                            onOpenImage = { refs, index -> imagePreview = refs to index },
                        )

                    },
                    busy = state.busy,
                    value = composerValue,
                    attachedSkill = attachedSkill,
                    onValueChange = { input ->
                        composerValue = input
                        slashExpanded = !state.conversation.isChat && attachedSkill == null
                    },
                    onClearSkill = { attachedSkill = null },
                    onSend = { sendComposer(null) },
                    onSendSteered = if (state.conversation.isChat) null else { mode -> sendComposer(mode) },
                    onSchedule = if (state.conversation.isChat) null else fun() {
                        currentProject?.let { project ->
                            scheduleDraft = com.androidharness.app.automation.AutomationTask(
                                title = composerText.trim().lineSequence().first().take(64), prompt = composerText.trim(),
                                projectId = project.id, projectName = project.name, targetSessionId = state.sessionId,
                                providerId = state.activeProvider?.id, model = state.effectiveModel,
                                schedule = com.androidharness.app.automation.AutomationSchedule.ONCE,
                                unmeteredOnly = toastContext.getSharedPreferences("schedule_preferences", android.content.Context.MODE_PRIVATE).getBoolean("unmetered", false))
                            scheduledComposerText = composerText
                            scheduleKeyboard?.hide()
                        }
                    },
                    scheduleUnavailableReason = when {
                        composerText.isBlank() -> uiContext.getString(R.string.ui_write_a_message_first)
                        attachedConcept != null -> uiContext.getString(R.string.ui_remove_the_concept_attachment_to_schedule_a)
                        attachedResponse != null -> uiContext.getString(R.string.ui_remove_the_response_context_to_schedule_a)
                        attachedSkill != null || state.attachments.isNotEmpty() || state.fileAttachments.isNotEmpty() || state.attachmentImports.isNotEmpty() -> uiContext.getString(R.string.ui_schedule_a_text_message_without_attachments)
                        currentProject == null -> uiContext.getString(R.string.ui_choose_a_workspace_first)
                        else -> null
                    },
                    onStop = {
                        // If the user is dictating voice and presses Stop/Interrupt,
                        // don't auto-send the result — only fill the field.
                        if (voiceController.isListeningInbuilt || voiceController.isListening) {
                            autoSendSuppressed = true
                        }
                        viewModel.stop()
                    },
                    // Typed while the agent works: ask it aside instead of queueing.
                    onAskAside = if (attachedSkill == null && attachedConcept == null && attachedResponse == null) fun() {
                        val asked = if (SlashCommands.isSideQuestion(composerText)) viewModel.send(composerText) else viewModel.askAside(composerText)
                        if (asked) {
                            setComposerText("")
                            viewModel.saveDraft("", immediate = true)
                            slashExpanded = false
                        }
                    } else null,
                    onPasteImages = { uris -> uris.forEach { viewModel.attachImage(it) } },
                    onAttachImage = { galleryLauncher.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    onAttachFile = { fileLauncher.launch("*/*") },
                    onLiveMode = startLive,
                    onImprovePrompt = if (state.promptImprovement == null && globalSettings.promptImproveEnabled) {
                        { viewModel.improvePrompt(composerText) }
                    } else null,
                    voiceEngine = state.voiceEngine,
                    groqRecordState = voiceController.groqRecordState,
                    recordingDurationMs = voiceController.recordingDurationMs,
                    levels = voiceController.levels,
                    cancelArmed = voiceController.cancelArmed,
                    onCancelArmedChange = { voiceController.cancelArmed = it },
                    onToggleInbuiltVoice = {
                        if (!state.voicePromoSeen) {
                            viewModel.promptVoicePromo()
                        } else if (voiceController.isListeningInbuilt) {
                            voiceController.stopNativeListening()
                        } else {
                            if (androidx.core.content.ContextCompat.checkSelfPermission(
                                    toastContext,
                                    android.Manifest.permission.RECORD_AUDIO,
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                            ) {
                                val base = composerText
                                val silenceMs = if (state.voiceAutoSend) state.voiceAutoSendTimeoutMs.toLong() else null
                                autoSendSuppressed = false
                                voiceController.startNativeListening({ transcribed, isFinal ->
                                    if (isFinal && !transcribed.isNullOrBlank() && !state.busy && state.voiceAutoSend && !autoSendSuppressed) {
                                        val autoMsg = if (base.isBlank()) transcribed else "$base $transcribed"
                                        if (!isPunctuationOnly(autoMsg)) {
                                            setComposerText("")
                                            viewModel.send(autoMsg)
                                        } else {
                                            setComposerText(base)
                                        }
                                    } else if (!transcribed.isNullOrBlank()) {
                                        if (isPunctuationOnly(transcribed)) {
                                            setComposerText(base)
                                        } else {
                                            val newText = if (base.isBlank()) transcribed else "$base $transcribed"
                                            setComposerText(newText)
                                        }
                                    }
                                    // One-shot: after the dictation settles, re-arm auto-send.
                                    if (isFinal) autoSendSuppressed = false
                                }, silenceTimeoutMs = silenceMs)
                            } else {
                                audioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    },
                    isInbuiltListening = voiceController.isListeningInbuilt,
                    onStartGroqRecord = { locked ->
                        if (!state.voicePromoSeen) {
                            viewModel.promptVoicePromo()
                        } else if (androidx.core.content.ContextCompat.checkSelfPermission(
                                toastContext,
                                android.Manifest.permission.RECORD_AUDIO,
                            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        ) {
                            val silenceMs = if (state.voiceAutoSend) state.voiceAutoSendTimeoutMs.toLong() else 0L
                            autoSendSuppressed = false
                            voiceController.startGroqRecording(locked = locked, autoSilenceTimeoutMs = silenceMs) {
                                val base = composerText
                                voiceController.stopAndTranscribe(
                                    model = state.groqWhisperModel,
                                    providerId = state.voiceEngine,
                                ) { transcribed ->
                                    if (transcribed.isBlank() || isPunctuationOnly(transcribed)) {
                                        setComposerText(base)
                                    } else if (state.voiceAutoSend && !state.busy && !autoSendSuppressed) {
                                        val autoMsg = if (base.isBlank()) transcribed else "$base $transcribed"
                                        if (!isPunctuationOnly(autoMsg)) {
                                            setComposerText("")
                                            viewModel.send(autoMsg)
                                        } else setComposerText(base)
                                    } else setComposerText(if (base.isBlank()) transcribed else "$base $transcribed")
                                    autoSendSuppressed = false
                                }
                            }
                        } else {
                            pendingLockedRecord = locked
                            audioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    onLockGroqRecord = voiceController::lockGroqRecording,
                    onCancelGroqRecord = voiceController::cancelGroqRecording,
                    onStopAndTranscribeGroq = {
                        voiceController.stopAndTranscribeGroq(
                            model = state.groqWhisperModel,
                            providerId = state.voiceEngine,
                        ) { transcribed ->
                            if (transcribed.isBlank() || isPunctuationOnly(transcribed)) {
                                setComposerText(composerText)
                            } else if (state.voiceAutoSend && !state.busy && !autoSendSuppressed) {
                                val base = composerText
                                val autoMsg = if (base.isBlank()) transcribed else "$base $transcribed"
                                if (!isPunctuationOnly(autoMsg)) {
                                    setComposerText("")
                                    viewModel.send(autoMsg)
                                } else {
                                    setComposerText(base)
                                }
                            } else {
                                val base = composerText
                                val newText = if (base.isBlank()) transcribed else "$base $transcribed"
                                setComposerText(newText)
                            }
                            autoSendSuppressed = false
                        }
                    },
                    hasAttachments = state.fileAttachments.isNotEmpty() || state.attachments.isNotEmpty() || attachedConcept != null || attachedResponse != null,
                    autoSendEnabled = state.voiceAutoSend,
                    autoSendShowInPlus = state.voiceAutoSendShowInPlus,
                    autoSendTimeoutMs = state.voiceAutoSendTimeoutMs,
                    onSilenceDetected = {
                        voiceController.stopAndTranscribe(
                            model = state.groqWhisperModel,
                            providerId = state.voiceEngine,
                        ) { transcribed ->
                            if (transcribed.isBlank() || isPunctuationOnly(transcribed)) {
                                setComposerText(composerText)
                                return@stopAndTranscribe
                            }
                            val base = composerText
                            val autoMsg = if (base.isBlank()) transcribed else "$base $transcribed"
                            if (state.voiceAutoSend && !state.busy && !autoSendSuppressed) {
                                if (!isPunctuationOnly(autoMsg)) {
                                    setComposerText("")
                                    viewModel.send(autoMsg)
                                } else {
                                    setComposerText(base)
                                }
                            } else {
                                setComposerText(autoMsg)
                            }
                            autoSendSuppressed = false
                        }
                    },
                    onToggleAutoSend = { viewModel.toggleVoiceAutoSend() },
                )
            }

        }
    }
    }
}

// ---------------------------------------------------------------------------
// Helpers

/** Small copy icon with a brief check confirmation, ChatGPT-style action rows. */
@Composable
internal fun CopyIconButton(text: String) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    // No size override: IconButton's own 48dp touch target is what makes these
    // reachable with a thumb. The glyph stays small, the row just gets taller.
    IconButton(onClick = {
        clipboard.setText(AnnotatedString(com.androidharness.app.core.CopyText.plainMarkdown(com.androidharness.app.core.response.RichResponse.plainText(text))))
        copied = true
    }) {
        Icon(
            painterResource(if (copied) R.drawable.ic_chat_check_check else R.drawable.ic_chat_copy),
            contentDescription = uiContext.getString(R.string.ui_copy),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(17.dp),
        )
    }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
}

/** Read-aloud control: speaker, spinner while a Groq voice is generated, stop while playing. */
@Composable
internal fun SpeakIconButton(active: Boolean, preparing: Boolean, onClick: () -> Unit) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    IconButton(onClick = onClick) {
        when {
            active && preparing -> CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
            active -> Icon(
                Icons.Outlined.StopCircle,
                contentDescription = uiContext.getString(R.string.settings_tts_stop_reading),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            else -> Icon(
                Icons.AutoMirrored.Outlined.VolumeUp,
                contentDescription = uiContext.getString(R.string.settings_tts_read_aloud),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
internal fun ResponseActions(
    onReply: (() -> Unit)? = null,
    onFork: () -> Unit,
    onUndo: (() -> Unit)?,
    onRegenerate: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    copyText: String? = null,
    turnMessages: List<ChatMessage> = emptyList(),
    toolResults: Map<String, ChatMessage?> = emptyMap(),
    message: ChatMessage? = null,
    details: @Composable () -> Unit = {},
) {
    var showCopySheet by remember { mutableStateOf(false) }
    var copySheetXml by remember { mutableStateOf(false) }
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(painterResource(R.drawable.ic_chat_ellipsis), uiContext.getString(R.string.ui_more_response_actions), Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        com.androidharness.app.ui.common.ExpressiveDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (onReply != null) com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(
                text = { Text(uiContext.getString(R.string.ui_reply)) },
                onClick = { expanded = false; onReply() })
            com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(text = { Text(uiContext.getString(R.string.ui_fork_from_this_message)) },
                onClick = { expanded = false; onFork() })
            if (onUndo != null) com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(text = { Text(uiContext.getString(R.string.ui_undo_file_changes_from_this_turn)) },
                onClick = { expanded = false; onUndo() })
            if (onRegenerate != null) com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(text = { Text(uiContext.getString(R.string.ui_regenerate)) },
                onClick = { expanded = false; onRegenerate() })
            if (onDelete != null) com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(
                text = { Text(uiContext.getString(R.string.settings_action_delete), color = MaterialTheme.colorScheme.error) },
                onClick = { expanded = false; onDelete() })
            if (!copyText.isNullOrBlank() || turnMessages.isNotEmpty()) {
                HorizontalDivider()
                com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(
                    text = { Text(uiContext.getString(R.string.copy_message)) },
                    onClick = { expanded = false; copySheetXml = false; showCopySheet = true })
                com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(
                    text = { Text(uiContext.getString(R.string.copy_share_whole_turn)) },
                    onClick = {
                        expanded = false
                        com.androidharness.app.ui.common.shareText(uiContext, uiContext.getString(R.string.copy_whole_turn),
                            com.androidharness.app.core.CopyText.turn(turnMessages.ifEmpty { listOfNotNull(message) }, toolResults,
                                com.androidharness.app.core.CopyText.Scope.WHOLE_TURN,
                                com.androidharness.app.core.CopyText.Format.MARKDOWN, message) { UserMessageContent.visibleText(it.text) })
                    })
                if (!copyText.isNullOrBlank()) {
                    com.androidharness.app.ui.common.CopyOptionsMenuItems(
                        listOf(
                            com.androidharness.app.ui.common.CopyOption(R.string.copy_plain_text,
                                text = { com.androidharness.app.core.CopyText.plainMarkdown(
                                    com.androidharness.app.core.response.RichResponse.plainText(copyText)) }),
                            com.androidharness.app.ui.common.CopyOption(R.string.copy_markdown, text = { copyText }),
                            com.androidharness.app.ui.common.CopyOption(R.string.copy_share, share = true, text = { copyText }),
                        ),
                        title = uiContext.getString(R.string.ui_copy),
                        onDone = { expanded = false },
                    )
                    // XML source is the whole turn, thoughts and tools included, never this message only.
                    com.androidharness.app.ui.common.ExpressiveDropdownMenuItem(
                        text = { Text(uiContext.getString(R.string.copy_xml_source)) },
                        onClick = { expanded = false; copySheetXml = true; showCopySheet = true })
                }
            }
            HorizontalDivider()
            details()
        }
        if (showCopySheet) {
            com.androidharness.app.ui.common.CopyMessageSheet(
                payload = { scope, format ->
                com.androidharness.app.core.CopyText.turn(
                    turnMessages.ifEmpty { listOfNotNull(message) }, toolResults, scope, format, message,
                ) { UserMessageContent.visibleText(it.text) }
                },
                onDismiss = { showCopySheet = false },
                initialScope = com.androidharness.app.core.CopyText.Scope.WHOLE_TURN,
                initialFormat = if (copySheetXml) com.androidharness.app.core.CopyText.Format.XML
                    else com.androidharness.app.core.CopyText.Format.MARKDOWN,
            )
        }
    }
}

/**
 * Collapsible "Edited files" summary for a finished turn: the header carries
 * the total "+N −M", expanding lists every edited file (merged across all
 * edits in the turn) vertically, each row tapping through to the editor.
 */
@Composable
private fun FileEditsCard(
    edits: List<com.androidharness.app.data.db.FileEditEntity>,
    onOpenFile: (path: String, line: Int?) -> Unit,
    onReviewFile: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val merged = remember(edits) {
        edits.groupBy { it.relPath }.map { (path, group) ->
            path to Pair(group.sumOf { it.added }, group.sumOf { it.removed })
        }
    }
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    com.androidharness.app.ui.chat.components.CodeCard(
        onClick = { expanded = !expanded }, expanded = expanded, modifier = modifier,
    ) {
        com.androidharness.app.ui.chat.components.CodeCardHeader(
            badge = {
                com.androidharness.app.ui.chat.components.MorphingStatusBadge(
                    com.androidharness.app.ui.chat.components.WorkState.Done,
                    painterResource(R.drawable.ic_chat_file_code_2), showOutcome = false,
                )
            },
            title = if (merged.size == 1) merged.first().first.substringAfterLast('/') else uiContext.getString(R.string.ui_edited_files, (merged.size).toString()),
            subtitle = if (merged.size == 1) merged.first().first.substringBeforeLast('/', "").takeIf { it.isNotBlank() } else null,
            subtitleMono = true,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.background(scheme.surfaceContainerHighest, CircleShape).padding(horizontal = 9.dp, vertical = 3.dp)) {
                        DiffStatText(merged.sumOf { it.second.first }, merged.sumOf { it.second.second })
                    }
                    com.androidharness.app.ui.chat.components.ExpandChevron(expanded,
                        if (expanded) uiContext.getString(R.string.ui_collapse_edited_files) else uiContext.getString(R.string.ui_expand_edited_files))
                }
            },
        )
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(fastEffectsSpec()) + expandVertically(com.androidharness.app.ui.chat.components.bouncySpec()),
            exit = fadeOut(fastEffectsSpec()) + shrinkVertically(fastEffectsSpec()),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
            ) {
                merged.forEachIndexed { index, (path, counts) ->
                    val (added, removed) = counts
                    val top = if (index == 0) 18.dp else 6.dp
                    val bottom = if (index == merged.lastIndex) 18.dp else 6.dp
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom))
                            .background(scheme.surfaceContainerLowest)
                            .clickable { onReviewFile(path) }
                            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                path.substringAfterLast('/'),
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = HarnessMono,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val parent = path.substringBeforeLast('/')
                            if (parent != path) {
                                Text(
                                    parent,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        DiffStatText(added, removed)
                        TextButton(onClick = { onOpenFile(path, null) }) { Text(uiContext.getString(R.string.ui_open)) }
                    }
                }
            }
        }
    }
}

/**
 * True when the last item's bottom edge sits within [tolerance]px of the
 * viewport bottom. [tail] is unused room below the latest turn and
 * does not count as content.
 */
private fun isAtBottom(info: LazyListLayoutInfo, canScrollForward: Boolean, tolerance: Int = 64, tail: Int = 0): Boolean {
    val last = info.visibleItemsInfo.lastOrNull()
    return ChatFollowPin.isAtBottomPx(
        canScrollForward = canScrollForward,
        totalItems = info.totalItemsCount,
        lastVisibleIndex = last?.index ?: -1,
        distanceToBottomPx = if (last == null) Int.MAX_VALUE
            else last.offset + last.size + info.afterContentPadding - tail - info.viewportEndOffset,
        tolerancePx = tolerance,
    )
}

/** Reads the tail layout the pure follow decision consumes. */
private fun LazyListState.followSnapshot(tail: Int): ChatFollowSnapshot {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull()
    return ChatFollowSnapshot(
        totalItems = info.totalItemsCount,
        firstVisibleIndex = firstVisibleItemIndex,
        firstVisibleScrollOffset = firstVisibleItemScrollOffset,
        lastVisibleIndex = last?.index ?: -1,
        lastVisibleOffset = last?.offset ?: 0,
        lastVisibleSize = last?.size ?: 0,
        afterContentPadding = info.afterContentPadding,
        tail = tail,
        viewportEndOffset = info.viewportEndOffset,
        viewportHeight = info.viewportSize.height,
        scrollInProgress = isScrollInProgress,
    )
}

/**
 * Reaches the true bottom after pending item updates. A normal scroll mutation
 * respects the user's drag/fling; a pending requestScrollToItem would cancel it
 * on the next measure even after following was switched off, and top-aligns
 * a tall last item. So when the end is already composed this scrolls by the
 * exact remaining delta only; the jump is reserved for an uncomposed end
 * and its snap waits for the jump's own layout, never a stale pre-jump
 * reading. [tail] is the extra bottom padding that must stay below the fold.
 */
private suspend fun LazyListState.scrollToEnd(tail: Int = 0, shouldScroll: () -> Boolean) {
    withFrameNanos { }
    if (!shouldScroll()) return
    when (val action = ChatFollowPin.endScroll(followSnapshot(tail))) {
        ChatEndScroll.Hold -> Unit
        is ChatEndScroll.By -> scrollBy(action.deltaPx.toFloat())
        is ChatEndScroll.JumpThenSnap -> {
            scrollToItem(action.index)
            // The jump case starts with the last item uncomposed, so only
            // the jump's own measure can make it the last visible item.
            // Re-check shouldScroll() each frame so a user grab mid-wait
            // exits early instead of holding for up to 30 frames; the
            // snap guards below still gate the actual snap.
            var frames = 0
            while (frames < 30 && shouldScroll() &&
                layoutInfo.visibleItemsInfo.lastOrNull()?.index != action.index) {
                withFrameNanos { }
                frames++
            }
            if (shouldScroll()) snapToEndIfDrifted(tail)
            // Markdown can measure taller a frame after the jump lands.
            withFrameNanos { }
            if (shouldScroll()) snapToEndIfDrifted(tail)
        }
    }
}

/** Cheap exact snap to the true bottom; a no-op unless the end is composed. */
private suspend fun LazyListState.snapToEndIfDrifted(tail: Int = 0) {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return
    if (last.index != info.totalItemsCount - 1) return
    val delta = last.offset + last.size + info.afterContentPadding - tail - info.viewportEndOffset
    if (delta > 0 || (tail > 0 && delta < 0)) scrollBy(delta.toFloat())
}

// Follow-scroll coalescing: during a stream the list follows the newest
// content with small scrollBy deltas at most this often (ms between scrolls).
private const val FOLLOW_MIN_INTERVAL_MS = 16L

/** Shorter pulled-back text is a "let me check" note that already lives in the working log. */
private const val KEEP_DRAFT_MIN_CHARS = 200

/** Floating jump-to-latest button; pulses when content landed while away. */
@Composable
private fun ScrollToBottomFab(
    visible: Boolean,
    unread: Boolean,
    newLines: Int = 0,
    onJump: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(fastEffectsSpec()) + scaleIn(initialScale = 0.85f, animationSpec = fastEffectsSpec()),
        exit = fadeOut(fastEffectsSpec()) + scaleOut(targetScale = 0.85f, animationSpec = fastEffectsSpec()),
        modifier = modifier,
    ) {
        // Static emphasis instead of an infinite pulse: the badge state
        // already signals unread, and the tween redrew at display rate.
        val pulse = if (unread) 1.12f else 1f
        HarnessGlassSurface(
            onClick = onJump,
            chrome = true,
            shape = CircleShape,
            color = if (LocalHarnessGlass.current.mode != HarnessGlassMode.OFF) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
            border = if (LocalHarnessGlass.current.mode != HarnessGlassMode.OFF) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.size(48.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                // The pulse scales the drawing only, so the tap target stays 48dp
                // even while the button is animating.
                modifier = Modifier.graphicsLayer {
                    scaleX = pulse
                    scaleY = pulse
                },
            ) {
                Icon(
                    Icons.Filled.KeyboardArrowDown,
                    contentDescription = uiContext.getString(R.string.ui_scroll_to_latest),
                    tint = if (unread) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        // A small count of new lines rides on the button's corner and rolls as it grows.
        AnimatedVisibility(newLines > 0, enter = scaleIn(fastEffectsSpec()) + fadeIn(fastEffectsSpec()),
            exit = scaleOut(fastEffectsSpec()) + fadeOut(fastEffectsSpec()),
            modifier = Modifier.offset(x = 30.dp, y = (-6).dp)) {
            androidx.compose.material3.Badge(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                androidx.compose.animation.AnimatedContent(newLines.coerceAtMost(99), transitionSpec = {
                    (androidx.compose.animation.slideInVertically(tween(160)) { it / 2 } + fadeIn(tween(160))) togetherWith
                        (androidx.compose.animation.slideOutVertically(tween(120)) { -it / 2 } + fadeOut(tween(120)))
                }, label = "new lines") { count ->
                    Text(if (count >= 99) "99+" else "+$count", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Cost dialog

@Composable
private fun CostDialog(
    state: ChatUiState,
    onDismiss: () -> Unit,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    // Known-price subtotal plus an unpriced-model count: an unknown
    // model must not silently contribute $0 to an exact-looking total.
    val modelEstimates: List<Double?> = if (state.sessionModelUsage.isNotEmpty()) {
        state.sessionModelUsage.map { row ->
            val pKey = com.androidharness.app.llm.ModelsDev.resolveAttribution(
                row.providerId, row.providerKey, row.providerName, state.providers).providerKey
            // Plan usage is subscription, not API billing: unpriced.
            if (com.androidharness.app.llm.ModelsDev.isPlanUsage(row.providerId, row.providerName)) null
            else com.androidharness.app.llm.ModelPrices.estimateSplit(
                model = row.model,
                totalInputTokens = row.inputTokens,
                outputTokens = row.outputTokens,
                cachedTokens = row.reportedCachedTokens,
                cacheWriteTokens = row.reportedCacheWriteTokens,
                peakInputTokens = row.peakInputTokens,
                peakOutputTokens = row.peakOutputTokens,
                peakCachedTokens = row.peakCachedTokens,
                peakCacheWriteTokens = row.peakCacheWriteTokens,
                providerKey = pKey,
                unreportedInputTokens = (row.inputTokens - row.reportedInputTokens).coerceAtLeast(0),
                longContextInputTokens = row.longContextInputTokens,
                longContextOutputTokens = row.longContextOutputTokens,
                longContextCachedTokens = row.longContextCachedTokens,
                longContextCacheWriteTokens = row.longContextCacheWriteTokens,
            )
        } + if (com.androidharness.app.llm.ModelPrices.unattributedRemainderTokens(
                state.usage.totalInput, state.usage.totalOutput,
                state.sessionModelUsage.sumOf { it.inputTokens },
                state.sessionModelUsage.sumOf { it.outputTokens }) > 0) {
            // Legacy remainder: session-total tokens no usage row
            // accounts for have no stored model/provider, so they are
            // an unpriced share (null, disclosed below), never priced
            // at the currently selected model.
            listOf<Double?>(null)
        } else emptyList()
    } else {
        // Legacy session totals, no per-request rows: the totals
        // store no model/provider and the current selection proves
        // nothing about who served them, so attribution is unknown
        // (null, counted in unpricedModels below) instead of pricing
        // at the currently selected model/provider. Zero tokens is
        // the one provable case and costs exactly zero.
        listOf(com.androidharness.app.llm.ModelPrices.estimateLegacySessionTotals(
            attributedModel = null,
            attributedProviderKey = null,
            totalInputTokens = state.usage.totalInput,
            outputTokens = state.usage.totalOutput,
            cachedTokens = state.usage.costCachedTokens,
            cacheWriteTokens = state.usage.costCacheWriteTokens,
            requests = state.usage.requests,
            unreportedInputTokens = state.usage.unreportedInputTokens,
        ))
    }
    val cost: Double? = modelEstimates.filterNotNull()
        .takeIf { it.isNotEmpty() }?.sum()
    val unpricedModels = modelEstimates.count { it == null }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text(uiContext.getString(R.string.settings_action_close)) } },
        title = { Text(uiContext.getString(R.string.ui_session_cost)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(uiContext.getString(R.string.ui_input, (formatTokenCount(state.usage.totalInput))))
                Text(uiContext.getString(R.string.ui_output, (formatTokenCount(state.usage.totalOutput))))
                val hitRateStr = when {
                    state.usage.requests == 0L && state.busy -> uiContext.getString(R.string.ui_calculating)
                    state.usage.avgCacheHitRate != null -> "${"%.1f".format(state.usage.avgCacheHitRate!! * 100)}%"
                    state.usage.totalInput > 0 -> uiContext.getString(R.string.ui_unknown)
                    else -> "0.0%"
                }
                Text(uiContext.getString(R.string.ui_overall_cache_hit_rate_640, (hitRateStr)))
                Text(
                    uiContext.getString(R.string.ui_hit_rate_updates_after_each_completed_turn),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.usage.costCacheWriteTokens > 0) {
                    Text(
                        uiContext.getString(R.string.ui_cache_writes, (formatTokenCount(state.usage.costCacheWriteTokens))),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (cost != null) {
                    Text(uiContext.getString(R.string.ui_estimated_cost_extra72, ("%.4f".format(cost))))
                    if (unpricedModels > 0) Text(
                        uiContext.getString(R.string.ui_cost_includes_models_with_known_list_prices),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(uiContext.getString(R.string.ui_cost_estimate_unknown_for_this_model), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    )
}

@Composable
private fun ChatLoadingSkeleton(modifier: Modifier = Modifier) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    // Static skeleton brush. The shimmer tween kept redrawing even when
    // the skeleton was only briefly visible.

    val scheme = MaterialTheme.colorScheme
    val shimmerColors = listOf(
        scheme.surfaceContainerHigh.copy(alpha = 0.6f),
        scheme.surfaceContainerHighest.copy(alpha = 0.9f),
        scheme.surfaceContainerHigh.copy(alpha = 0.6f),
    )
    val shimmerBrush = androidx.compose.ui.graphics.Brush.linearGradient(
        colors = shimmerColors,
        start = androidx.compose.ui.geometry.Offset(0f, 0f),
        end = androidx.compose.ui.geometry.Offset(300f, 300f),
    )

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Centered loading badge
        Box(
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
                color = scheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.4f)),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                        color = scheme.primary,
                    )
                    Text(
                        uiContext.getString(R.string.ui_loading_chat),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurface,
                    )
                }
            }
        }

        // Skeleton assistant bubble (left)
        Row(
            modifier = Modifier.fillMaxWidth(0.85f),
            horizontalArrangement = Arrangement.Start,
        ) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp),
                color = scheme.surfaceContainerLow,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.9f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.65f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.4f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                }
            }
        }

        // Skeleton user bubble (right)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                color = scheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth(0.7f),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.5f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                }
            }
        }

        // Skeleton assistant response block (left)
        Row(
            modifier = Modifier.fillMaxWidth(0.92f),
            horizontalArrangement = Arrangement.Start,
        ) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp),
                color = scheme.surfaceContainerLow,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.95f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.85f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.55f)
                            .height(14.dp)
                            .background(shimmerBrush, androidx.compose.foundation.shape.RoundedCornerShape(7.dp)),
                    )
                }
            }
        }
    }
}
