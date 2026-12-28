package com.androidharness.app.ui.chat.components

import androidx.compose.runtime.CompositionLocalProvider
import com.androidharness.app.ui.theme.LocalHarnessGlassBackdrop
import com.androidharness.app.ui.theme.LocalHarnessGlassChromeBackdrop
import com.androidharness.app.ui.theme.harnessGlassChrome
import com.androidharness.app.ui.theme.harnessGlass
import com.androidharness.app.data.SteeringMode
import com.androidharness.app.ui.theme.LocalHarnessGlass
import com.androidharness.app.ui.theme.HarnessGlassMode
import com.androidharness.app.ui.common.ExpressiveDropdownMenu as DropdownMenu
import com.androidharness.app.ui.common.ExpressiveDropdownMenuItem as DropdownMenuItem

import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent

import androidx.compose.ui.input.key.type

import androidx.compose.ui.input.key.key

import androidx.compose.ui.input.key.isCtrlPressed

import androidx.compose.ui.input.key.KeyEventType

import androidx.compose.ui.input.key.Key

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.requiredSizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import com.androidharness.app.ui.theme.HarnessGlassSurface as Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import com.androidharness.app.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.androidharness.app.data.AppSettings
import com.androidharness.app.ui.chat.GroqRecordState
import com.androidharness.app.ui.theme.defaultEffectsSpec
import com.androidharness.app.ui.theme.fastSpatialSpec
import com.androidharness.app.ui.common.ExpressiveIconButton
import com.androidharness.app.ui.common.composerExpandSlotWidthDp
import com.androidharness.app.ui.common.composerFieldMinHeightDp
import com.androidharness.app.ui.common.composerHitSizeDp
import com.androidharness.app.ui.theme.expressiveEffectsSpec
import com.androidharness.app.ui.theme.expressiveSpatialSpec
import kotlin.math.abs

/** How far left the finger travels before releasing cancels the take. */
private val CancelDistance = 92.dp

/** How far up the finger travels before the recording keeps itself open. */
private val LockDistance = 68.dp

/**
 * The message composer with a floating mobile pill that gently opens on focus:
 * - Theme-colored Send, separate voice and attachment controls
 * - Soft-square leading button for attachments & skills
 * - Morphing send/mic action button
 * - Compact waveform capsule and gesture guidance for Groq Whisper
 * - Inbuilt audio fallback
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun MessageComposer(
    busy: Boolean,
    value: TextFieldValue,
    attachedSkill: String?,
    onValueChange: (TextFieldValue) -> Unit,
    onClearSkill: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onAttachImage: () -> Unit,
    onAttachFile: () -> Unit,
    voiceEngine: String = AppSettings.VOICE_ENGINE_INBUILT,
    groqRecordState: GroqRecordState = GroqRecordState.IDLE,
    recordingDurationMs: Long = 0L,
    levels: List<Float> = emptyList(),
    cancelArmed: Boolean = false,
    onCancelArmedChange: (Boolean) -> Unit = {},
    onToggleInbuiltVoice: () -> Unit = {},
    isInbuiltListening: Boolean = false,
    onStartGroqRecord: (locked: Boolean) -> Unit = {},
    onLockGroqRecord: () -> Unit = {},
    onCancelGroqRecord: () -> Unit = {},
    onStopAndTranscribeGroq: () -> Unit = {},
    hasAttachments: Boolean = false,
    sendAllowed: Boolean = true,
    onSchedule: (() -> Unit)? = null,
    scheduleUnavailableReason: String? = null,
    chatOnly: Boolean = false,
    /** Shown beside the queue button while busy: ask the typed text as a /btw side question. */
    onAskAside: (() -> Unit)? = null,
    /** Opens hands-free Live Mode; null while the experiment is switched off. */
    onLiveMode: (() -> Unit)? = null,
    /** Rewrites the typed draft for review; null hides the button beside the field. */
    onImprovePrompt: (() -> Unit)? = null,
    /** When true, send `onSilenceDetected` to auto-transcribe an idle locked recording. */
    autoSendEnabled: Boolean = false,
    /** Silence before auto-send in milliseconds (1000..5000, 100ms steps). */
    autoSendTimeoutMs: Int = 2000,
    onSilenceDetected: () -> Unit = {},
    /** Toggle for auto-send, shown in the + menu. */
    onToggleAutoSend: (() -> Unit)? = null,
    /** Whether to show the Auto Send item in the + menu. */
    autoSendShowInPlus: Boolean = true,
    /** Coding-only context ring drawn around the + button; long-press opens its details. */
    contextRing: ContextRing? = null,
    /** Coding-only permission mode control, anchored immediately to the left of the text field. */
    permissionControl: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    attachments: @Composable () -> Unit = {},
    /** Images pasted or inserted from the keyboard; null leaves image paste off. */
    onPasteImages: ((List<android.net.Uri>) -> Unit)? = null,
    /** Coding-only: holding send while the agent works picks when this one message is read. */
    onSendSteered: ((SteeringMode) -> Unit)? = null,
    /** Settings steering mode a plain queue tap follows; null in chat mode. */
    defaultSteering: SteeringMode? = null,
    /** Why send is blocked (attachment still resolving); spoken on the disabled button. */
    sendBlockedReason: String? = null,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val desktop = com.androidharness.app.ui.LocalDesktopLayout.current
    val desktopInput = com.androidharness.app.ui.LocalDesktopInput.current
    val inputFocus = com.androidharness.app.ui.LocalComposerFocus.current
    val focusManager = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    var focused by remember { mutableStateOf(false) }
    var editorExpanded by remember { mutableStateOf(false) }
    // No rich-content acceptance at all under Yandex Keyboard. Its saved-clip
    // shortcuts are suggestion-strip items: typing the shortcut should offer
    // the phrase in the strip, and tapping it commits plain text. Advertising
    // that this field accepts any content type, with no pre-filtering,
    // made Yandex put an Image chip in the strip where suggestions belong
    // (#127) and never offer the shortcut phrase, while dictionary
    // suggestions still showed. Presenting a plain text editor, like other
    // chat apps, lets Yandex offer and commit the clip as text. Tradeoff is
    // narrow: image paste from the Yandex keyboard itself is off, the attach
    // button still works, other keyboards keep image paste through the
    // commitContent wrapper below. Re-read on focus change so switching
    // keyboards takes effect.
    // Live IME id, not remember(focused): switching keyboards while the
    // composer stays focused (globe key, IME picker) never changes focused,
    // so a focus-keyed read stayed stale and rich acceptance stayed on
    // for the whole Yandex session, which is how 4.1-53 could still fail.
    // A content observer on the secure setting catches in-place switches;
    // focus gain re-reads too, in case the setting changed while away.
    var currentImeId by remember { mutableStateOf(readDefaultImeId(uiContext)) }
    DisposableEffect(uiContext) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                currentImeId = readDefaultImeId(uiContext)
            }
        }
        val uri = Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD)
        runCatching { uiContext.contentResolver.registerContentObserver(uri, false, observer) }
        onDispose { runCatching { uiContext.contentResolver.unregisterContentObserver(observer) } }
    }
    LaunchedEffect(focused) {
        if (focused) currentImeId = readDefaultImeId(uiContext)
    }
    val yandexIme = isYandexIme(currentImeId)
    // If the IME flips to or from Yandex mid-session, the running session
    // still carries the old EditorInfo (including any rich contentMimeTypes
    // rich acceptance advertised). Restart input so the new keyboard rebuilds
    // it. Only on an actual flip while focused, never on first composition
    // or per keystroke.
    val composerView = LocalView.current
    var lastYandexIme by remember { mutableStateOf(yandexIme) }
    LaunchedEffect(yandexIme, focused) {
        if (focused && yandexIme != lastYandexIme) {
            runCatching {
                val imm = uiContext.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? InputMethodManager
                imm?.restartInput(composerView)
            }
        }
        lastYandexIme = yandexIme
    }
    val richContentEnabled = composerRichContentEnabled(yandexIme, onPasteImages != null)
    val latestRichContentEnabled = rememberUpdatedState(richContentEnabled)
    val latestOnPasteImages = rememberUpdatedState(onPasteImages)
    // Belt and braces at the EditorInfo itself: whatever stood when the
    // session started, a Yandex session gets a plain text editor (no
    // rich-content MIME types, suggestions and autocorrect on, no
    // personalized-learning or force-ASCII flags). Other keyboards get the
    // same any-content rich advertisement the old receiver made,
    // with committed images routed to attachments by the wrapper in
    // composerTextInputInterceptor, so Gboard/Samsung image paste keeps
    // working on the legacy field, which cannot be a content receiver.
    val plainTextInterceptor = remember(uiContext) {
        composerTextInputInterceptor(
            uiContext,
            richContentEnabled = { latestRichContentEnabled.value },
            onPasteImages = { latestOnPasteImages.value },
        )
    }
    var inputLineCount by remember { mutableIntStateOf(1) }
    // A draft that wraps moves above the buttons, so a narrow phone keeps more than two
    // words per line. It moves back only once the text clearly fits beside them again.
    var stacked by remember { mutableStateOf(false) }
    var besideButtonsWidth by remember { mutableFloatStateOf(0f) }
    val inputAlignment = if (inputLineCount > 1) Alignment.Bottom else Alignment.CenterVertically

    // Legacy value/onValueChange field, the same TextFieldValue path the
    // Edit message field uses. On device Yandex saved-clip shortcuts work
    // there and return empty in the TextFieldState session even with an
    // identical EditorInfo, gates, and prefix, so the composer and the
    // expanded editor both run on this path. The field keeps a local
    // TextFieldValue mirrored to the caller's in both directions through
    // ComposerValueSync, exactly as the state-based field was mirrored:
    // composition-only changes update the local value the IME sees and
    // stay out of the caller, text and selection flow out, and only a
    // genuine external caller edit is pushed back in.
    var fieldValue by remember { mutableStateOf(value) }
    // The improve button waits until typing pauses and hides again on the next keystroke,
    // so it never pops up under the thumb mid-sentence. Its slot stays, so text never reflows.
    // Paused means the text still matches what it was when the last pause ended, so the
    // very first keystroke hides the button in the same frame instead of after a flash.
    val liveText = fieldValue.text
    var settledText by remember { mutableStateOf(liveText) }
    LaunchedEffect(liveText) {
        kotlinx.coroutines.delay(IMPROVE_BUTTON_PAUSE_MS)
        settledText = liveText
    }
    val typingPaused = settledText == liveText
    // Pops in with a little spin and bounce, slips away quickly when typing resumes.
    val improveShown by animateFloatAsState(
        if (typingPaused) 1f else 0f,
        if (typingPaused) androidx.compose.animation.core.spring(dampingRatio = 0.5f,
            stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow) else tween(120),
        label = "improveShown",
    )
    val sync = remember { ComposerValueSync(value) }
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    SideEffect {
        // Only a value the caller set itself (clear after send, voice, slash pick) is
        // pushed in. A stale caller value seen during a recomposition that lands
        // between an IME commit (suggestion, space, clipboard shortcut) and the
        // caller mirror must never be mistaken for an external edit: replacing
        // the whole buffer there would destroy the composing region.
        // ComposerValueSync tells stale, echo, and external apart.
        if (sync.onCallerValue(value)) fieldValue = value
    }
    val onFieldValueChange: (TextFieldValue) -> Unit = { rawNext ->
        val next = sanitizeComposerValue(rawNext)
        // The local value always takes the field's value verbatim, composing
        // region included, so the legacy field and the IME agree on the
        // buffer. Composition-only changes stay with the IME; the caller
        // only needs text and selection, and echoing composition back in
        // would fight the keyboard for its own composing region.
        fieldValue = next
        if (sync.onFieldValue(next)) latestOnValueChange(next)
    }

    // Image paste the legacy field cannot take through a content receiver,
    // preserved on the platform paths: keyboard-committed images through
    // the interceptor wrapper above, long-press clipboard paste through a
    // text toolbar that also routes clipboard images to attachments, and
    // dragged images through a drop target. All three are gated off under
    // Yandex, where paste stays plain text. Stable identities for the life
    // of the field; the state refs keep them reading current values.
    val defaultTextToolbar = LocalTextToolbar.current
    val composerTextToolbar = remember(defaultTextToolbar, uiContext) {
        composerPasteTextToolbar(
            defaultTextToolbar,
            uiContext,
            richContentEnabled = { latestRichContentEnabled.value },
            onPasteImages = { latestOnPasteImages.value },
        )
    }
    val imageDropTarget = remember(uiContext) {
        composerImageDropTarget(
            uiContext,
            richContentEnabled = { latestRichContentEnabled.value },
            onPasteImages = { latestOnPasteImages.value },
        )
    }

    val isGroq = voiceEngine != AppSettings.VOICE_ENGINE_INBUILT
    val isGroqActive = isGroq && groqRecordState != GroqRecordState.IDLE
    val isGroqLocked = groqRecordState == GroqRecordState.LOCKED
    val isGroqTranscribing = groqRecordState == GroqRecordState.TRANSCRIBING

    var dragX by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }

    val density = LocalDensity.current
    val cancelDistancePx = with(density) { CancelDistance.toPx() }
    val lockDistancePx = with(density) { LockDistance.toPx() }

    val cancelProgress = (-dragX / cancelDistancePx).coerceIn(0f, 1f)
    val lockProgress = (-dragY / lockDistancePx).coerceIn(0f, 1f)

    val canSend = value.text.isNotBlank() || !attachedSkill.isNullOrBlank() || hasAttachments
    val showQueueSend = busy && canSend
    val showStopOnly = busy && !canSend

    val ringAlpha by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = defaultEffectsSpec(),
        label = "composerRing",
    )

    val buttonColor by animateColorAsState(
        targetValue = when {
            showStopOnly -> MaterialTheme.colorScheme.error
            canSend || isGroqLocked -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.surfaceContainerHighest
        },
        animationSpec = expressiveEffectsSpec(),
        label = "sendColor",
    )
    val iconColor by animateColorAsState(
        targetValue = when {
            showStopOnly -> MaterialTheme.colorScheme.onError
            canSend || isGroqLocked -> MaterialTheme.colorScheme.onPrimary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = expressiveEffectsSpec(),
        label = "sendIconColor",
    )
    val corner by animateDpAsState(
        targetValue = if (canSend || isGroqLocked || showStopOnly) 26.dp else 17.dp,
        animationSpec = expressiveSpatialSpec(),
        label = "sendCorner",
    )

    // Auto-send: detect silence in a locked Groq recording.
    // Only fires AFTER the user actually spoke (avoids sending "." for silence).
    var silenceSamples by remember { mutableIntStateOf(0) }
    var hasSpoken by remember { mutableStateOf(false) }
    LaunchedEffect(autoSendEnabled, autoSendTimeoutMs, isGroqLocked, levels) {
        if (!autoSendEnabled || !isGroqLocked) {
            silenceSamples = 0
            hasSpoken = false
        } else {
            val last = levels.lastOrNull() ?: 0f
            // Lower thresholds than before: 0.03 speech, 0.02 silence floor.
            if (last > 0.03f) {
                hasSpoken = true
                if (silenceSamples >= 0) silenceSamples = 0
            } else if (hasSpoken && last <= 0.02f) {
                silenceSamples += 1
                val threshold = (autoSendTimeoutMs / 60).coerceAtLeast(1)
                if (silenceSamples >= threshold) {
                    silenceSamples = -Int.MAX_VALUE / 2 // fire only once per recording
                    onSilenceDetected()
                }
            }
        }
    }

    val actionSize = if (desktopInput) 36.dp else if (desktop) 52.dp else 44.dp
    val leading: @Composable () -> Unit = {
        // Leading button: discard recording when locked, otherwise attachments/skills
        if (isGroqActive) {
            DiscardRecordingButton(
                transcribing = isGroqTranscribing,
                size = actionSize,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onCancelGroqRecord()
                },
            )
        } else {
            ComposerLeadingButton(
                onPickImage = onAttachImage,
                onPickFile = onAttachFile,
                onSchedule = onSchedule,
                scheduleUnavailableReason = scheduleUnavailableReason,
                onLiveMode = onLiveMode,
                autoSendEnabled = autoSendEnabled,
                autoSendShowInPlus = autoSendShowInPlus,
                onToggleAutoSend = onToggleAutoSend,
                size = actionSize,
                contextRing = if (chatOnly) null else contextRing,
            )
        }

    }
    val field: @Composable () -> Unit = {
        if (isGroqActive) {
            VoiceRecorderCapsule(groqRecordState, recordingDurationMs, levels, cancelArmed, Modifier.fillMaxWidth())
        } else {
            // Floating text pill with soft ring on focus
            InterceptPlatformTextInput(interceptor = plainTextInterceptor) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(Color.Transparent),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = if (!desktop || desktopInput) 8.dp else 16.dp),
                ) {
                    if (!attachedSkill.isNullOrBlank()) {
                        // Painted chip keeps its size; a centred overlay
                        // gives it a 48dp hit box overflowing the field row
                        // instead of growing it. The overlay speaks the
                        // skill name with a remove click label, as the
                        // clickable chip merged both before.
                        val skillInteractions = remember { MutableInteractionSource() }
                        val skillPressed by skillInteractions.collectIsPressedAsState()
                        Box(Modifier.graphicsLayer {
                            val chipScale = if (skillPressed) .94f else 1f
                            scaleX = chipScale; scaleY = chipScale
                        }) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                ) {
                                    Text(
                                        attachedSkill,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 110.dp),
                                    )
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                            Box(
                                Modifier.align(Alignment.Center)
                                    .matchParentSize()
                                    .requiredSizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clickable(
                                        interactionSource = skillInteractions,
                                        indication = null,
                                        onClickLabel = uiContext.getString(R.string.ui_remove_skill),
                                        role = androidx.compose.ui.semantics.Role.Button,
                                        onClick = onClearSkill,
                                    )
                                    .semantics { contentDescription = attachedSkill }
                                    .testTag("composer-skill-chip"),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                    }

                    val inputTextStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
                    )
                    val inputPadding = if (desktop && !desktopInput) 12.dp else 10.dp
                    val heightLimit = if (desktopInput || !desktop) 140.dp else 180.dp
                    var measuredLineHeight by remember(density, inputTextStyle) { mutableStateOf<Dp?>(null) }
                    val lineHeight = measuredLineHeight ?: with(density) { inputTextStyle.lineHeight.toDp() }
                    val visibleLines = ((heightLimit - inputPadding * 2) / lineHeight).toInt().coerceIn(1, 6)
                    CompositionLocalProvider(LocalTextToolbar provides composerTextToolbar) {
                    LegacyComposerTextField(
                        value = fieldValue,
                        onValueChange = onFieldValueChange,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(max = lineHeight * visibleLines + inputPadding * 2)
                            .then(inputFocus?.let { Modifier.focusRequester(it) } ?: Modifier)
                            .semantics { contentDescription = uiContext.getString(R.string.ui_message_input) }
                            .onFocusChanged { focused = it.isFocused }
                            // Dragged images become attachments. Keyboard-committed
                            // and long-press pasted images take the interceptor and
                            // toolbar paths above; any text in the same clip still
                            // pastes as text. Under Yandex all rich paths are gated
                            // off: see the plain-editor note where yandexIme is computed.
                            .dragAndDropTarget(
                                shouldStartDragAndDrop = { event ->
                                    latestRichContentEnabled.value &&
                                        event.mimeTypes().any(::isComposerImageMime)
                                },
                                target = imageDropTarget,
                            )
                            .onPreviewKeyEvent { event ->
                                if (desktopInput && !event.isCtrlPressed && event.key == Key.Tab) {
                                    if (event.type == KeyEventType.KeyDown) focusManager.moveFocus(
                                        if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                                    true
                                } else if (desktop && event.isCtrlPressed && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                                    if (event.type == KeyEventType.KeyUp && canSend && sendAllowed) onSend()
                                    true
                                } else false
                            },
                        textStyle = inputTextStyle,
                        onTextLayout = { result ->
                            inputLineCount = result.lineCount
                            if (!stacked) besideButtonsWidth = result.size.width.toFloat()
                            stacked = !desktop && if (!stacked) result.lineCount > 1 else
                                !(result.lineCount == 1 && result.getLineRight(0) < besideButtonsWidth * 0.85f)
                            if (result.lineCount > 0) measuredLineHeight =
                                with(density) { (result.getLineBottom(0) - result.getLineTop(0)).toDp() }
                        },
                        minLines = 1,
                        maxLines = visibleLines,
                        // Explicit Text + autoCorrect as belt-and-suspenders
                        // hardening for IME suggestion strips (#127). The edit
                        // field works without these, so they are not the fix.
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            autoCorrectEnabled = true,
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Default,
                        ),
                        decorationBox = { innerTextField ->
                            // Placeholder, glyphs and cursor share one padded viewport.
                            // BasicTextField owns scrolling, selection and IME composition.
                            Box(
                                Modifier.fillMaxWidth()
                                    .heightIn(min = composerFieldMinHeightDp(desktop && !desktopInput).dp)
                                    .padding(vertical = inputPadding),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (fieldValue.text.isEmpty()) Text(
                                    text = when {
                                        isInbuiltListening -> uiContext.getString(R.string.ui_listening)
                                        !attachedSkill.isNullOrBlank() -> uiContext.getString(R.string.ui_add_a_note_or_send)
                                        busy && defaultSteering == SteeringMode.AH_AUTO ->
                                            uiContext.getString(R.string.steering_send_steer)
                                        busy && defaultSteering == SteeringMode.AFTER_TASK ->
                                            uiContext.getString(R.string.steering_send_after)
                                        busy -> uiContext.getString(R.string.ui_queue_message)
                                        desktop && !chatOnly -> uiContext.getString(R.string.ui_describe_a_task)
                                        else -> uiContext.getString(R.string.ui_message)
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = inputTextStyle,
                                    color = if (isInbuiltListening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                innerTextField()
                            }
                        },
                    )
                    }
                }
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .border(
                            width = 1.dp,
                            color = if (desktop || !isGroqActive) Color.Transparent else if (ringAlpha > 0f) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.55f * ringAlpha)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                            },
                            shape = RoundedCornerShape(26.dp),
                        ),
                )
            }
            }
        }

    }
    val voice: @Composable () -> Unit = {
        when {
            isGroq -> {
                // Groq Whisper mode: Hold to talk, swipe up to lock, swipe left to cancel
                Box(Modifier.size(actionSize), contentAlignment = Alignment.Center) {
                    LockRail(
                        visible = isGroqActive && !isGroqTranscribing && !cancelArmed && !isGroqLocked,
                        progress = lockProgress,
                    )
                    HuliaMicButton(
                        size = actionSize,
                        recording = isGroqActive,
                        cancelArmed = cancelArmed,
                        available = true,
                        level = levels.lastOrNull() ?: 0f,
                        dragX = dragX,
                        dragY = dragY,
                        onStart = { onStartGroqRecord(false) },
                        onTapLock = { onStartGroqRecord(true) },
                        onFinish = onStopAndTranscribeGroq,
                        onCancel = onCancelGroqRecord,
                        onLock = onLockGroqRecord,
                        onCancelArmedChange = onCancelArmedChange,
                        onDrag = { x, y ->
                            dragX = x
                            dragY = y
                        },
                    )
                }
            }

            else -> {
                // Inbuilt voice mode: Simple tap toggle without gesture overlays
                ExpressiveIconButton(
                    onClick = onToggleInbuiltVoice,
                    glassDecoration = false,
                    visualSize = actionSize,
                    modifier = Modifier
                        .semantics { contentDescription = if (isInbuiltListening) uiContext.getString(R.string.ui_stop_voice_input) else uiContext.getString(R.string.settings_page_voice_title) },
                    shape = RoundedCornerShape(corner),
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = if (isInbuiltListening) MaterialTheme.colorScheme.primary else Color.Transparent,
                        contentColor = if (isInbuiltListening) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                ) {
                    Icon(painterResource(R.drawable.ic_chat_mic), null, Modifier.size(18.dp))
                }
            }
        }
    }
    val trailing: @Composable () -> Unit = {
        // Action button on the right.
        //
        // Native press feedback changes the painted shape, keeping actionSize
        // and the clickable area steady while the input grows or shrinks.
        when {
            isGroqActive && isGroqLocked -> {
                ExpressiveIconButton(preserveFill = true,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        onStopAndTranscribeGroq()
                    },
                    visualSize = actionSize,
                    modifier = Modifier
                        .semantics { contentDescription = uiContext.getString(R.string.ui_transcribe_voice_message) },
                    shape = CircleShape,
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    StopGlyph(color = MaterialTheme.colorScheme.onPrimary)
                }
            }

            isGroqActive -> voice()

            showQueueSend && onSendSteered != null -> QueueSendButton(
                size = actionSize,
                enabled = sendAllowed,
                defaultSteering = defaultSteering,
                sendBlockedReason = sendBlockedReason,
                onSend = onSend,
                onSendSteered = onSendSteered,
            )

            showQueueSend -> {
                ExpressiveIconButton(preserveFill = true,
                    onClick = { if (sendAllowed) { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onSend() } },
                    enabled = sendAllowed,
                    visualSize = actionSize,
                    modifier = Modifier
                        .semantics {
                            contentDescription = uiContext.getString(R.string.ui_queue_message)
                            if (!sendAllowed && sendBlockedReason != null) stateDescription = sendBlockedReason
                        },
                    shape = RoundedCornerShape(corner),
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Icon(painterResource(R.drawable.ic_chat_arrow_up), null, Modifier.size(20.dp))
                }
            }


            showStopOnly -> {
                ExpressiveIconButton(preserveFill = true,
                    onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onStop() },
                    visualSize = actionSize,
                    modifier = Modifier
                        .semantics { contentDescription = uiContext.getString(R.string.settings_action_stop) },
                    shape = RoundedCornerShape(corner),
                    colors = IconButtonDefaults.iconButtonColors(containerColor = buttonColor, contentColor = iconColor),
                ) {
                    StopGlyph(color = iconColor)
                }
            }

            canSend -> {
                ExpressiveIconButton(preserveFill = true,
                    onClick = { if (sendAllowed) { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onSend() } },
                    enabled = sendAllowed,
                    visualSize = actionSize,
                    modifier = Modifier
                        .semantics {
                            contentDescription = uiContext.getString(R.string.ui_send_message)
                            if (!sendAllowed && sendBlockedReason != null) stateDescription = sendBlockedReason
                        },
                    shape = RoundedCornerShape(corner),
                    colors = IconButtonDefaults.iconButtonColors(containerColor = buttonColor, contentColor = iconColor),
                ) {
                    Icon(painterResource(R.drawable.ic_chat_arrow_up), null, Modifier.size(20.dp))
                }
            }

            else -> voice()
        }
    }
    // Every action slot is a full hit-size tile in both axes, so centred
    // 48dp hit boxes tile edge to edge instead of overflowing into (and
    // losing strips to) neighbouring controls or the field. Painted faces
    // keep actionSize; only the reserved slot grows where it was smaller.
    val slotSize = actionSize.coerceAtLeast(48.dp)
    val voiceSlot = updateTransition(isGroqLocked || isGroqTranscribing, label = "voice slot")
    val voiceSlotWidth by voiceSlot.animateDp(
        transitionSpec = { expressiveSpatialSpec() }, label = "voiceSlotWidth",
    ) { collapsed -> if (collapsed) 0.dp else slotSize }
    val recorderContent: @Composable () -> Unit = {
        CompositionLocalProvider(LocalHarnessGlassBackdrop provides (LocalHarnessGlassChromeBackdrop.current ?: LocalHarnessGlassBackdrop.current)) {
        // animateContentSize clips drawing outside its bounds, including the hold-to-lock rail.
        Column(if (isGroqActive) Modifier else Modifier.animateContentSize(
            animationSpec = expressiveSpatialSpec(), alignment = Alignment.BottomCenter,
        )) {
            if (!isGroqActive) attachments()
            // One layout for both shapes: the field keeps its place in the tree, so focus and
            // the keyboard survive the switch between one row and text-above-buttons.
            ComposerInputLayout(
                stacked = stacked && !isGroqActive && !desktop,
                bottomAligned = !isGroqActive && inputAlignment == Alignment.Bottom,
                modifier = Modifier.fillMaxWidth().heightIn(min = if (isGroqActive) 64.dp else 0.dp).padding(horizontal = 4.dp,
                    vertical = if (isGroqActive || focused && !desktop && LocalHarnessGlass.current.mode == HarnessGlassMode.OFF) 8.dp else 4.dp),
            ) {
                Box(Modifier.layoutId(ComposerSlot.LEADING).size(slotSize), contentAlignment = Alignment.Center) { leading() }
                if (!chatOnly && !isGroqActive) permissionControl?.let { control ->
                    Box(Modifier.layoutId(ComposerSlot.PERMISSION).size(48.dp, slotSize), contentAlignment = Alignment.Center) { control() }
                }
                Box(Modifier.layoutId(ComposerSlot.FIELD)) { field() }
                if (!isGroqActive && showQueueSend) {
                    Box(Modifier.layoutId(ComposerSlot.EXPAND).size(48.dp, slotSize), contentAlignment = Alignment.Center) {
                        ExpressiveIconButton(preserveFill = true,
                            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onStop() },
                            visualSize = 40.dp,
                            modifier = Modifier.testTag("composer-stop-while-queueing")
                                .semantics { contentDescription = uiContext.getString(R.string.settings_action_stop) },
                            shape = CircleShape,
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ),
                        ) {
                            StopGlyph(color = MaterialTheme.colorScheme.onErrorContainer, size = 18.dp)
                        }
                    }
                } else if (!isGroqActive) {
                    Box(Modifier.layoutId(ComposerSlot.EXPAND).size(composerExpandSlotWidthDp().dp, slotSize), contentAlignment = Alignment.Center) {
                        ExpressiveIconButton(
                            onClick = { editorExpanded = true },
                            glassDecoration = false,
                            visualSize = 36.dp,
                            modifier = Modifier.testTag("composer-expand")
                                .semantics { contentDescription = uiContext.getString(R.string.ui_expand) },
                            shape = CircleShape,
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = Color.Transparent,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        ) {
                            Icon(Icons.Outlined.Fullscreen, null, Modifier.size(18.dp))
                        }
                    }
                }
                if (onImprovePrompt != null && !isGroqActive && value.text.isNotBlank() && !busy &&
                    !value.text.trimStart().startsWith("/")) {
                    Box(Modifier.layoutId(ComposerSlot.IMPROVE).size(48.dp, slotSize), contentAlignment = Alignment.Center) {
                        if (improveShown > 0f) ImprovePromptButton(
                            modifier = Modifier.graphicsLayer {
                                alpha = improveShown.coerceIn(0f, 1f)
                                scaleX = .4f + .6f * improveShown
                                scaleY = .4f + .6f * improveShown
                                rotationZ = (1f - improveShown) * -90f
                            },
                            onClick = { if (typingPaused) onImprovePrompt() },
                        )
                    }
                }
                // The held mic retains its node and position until release or lock.
                Box(Modifier.layoutId(ComposerSlot.VOICE).size(voiceSlotWidth.coerceAtLeast(0.dp), slotSize), contentAlignment = Alignment.Center) {
                    // Expose a touch target only after the slot has fully reopened.
                    if (!voiceSlot.currentState && !voiceSlot.targetState) {
                        if (showQueueSend && !isGroqActive && onAskAside != null) AskAsideButton(actionSize, onAskAside) else voice()
                    }
                }
                Box(Modifier.layoutId(ComposerSlot.SEND).size(slotSize), contentAlignment = Alignment.Center) {
                    when {
                        isGroqLocked -> trailing()
                        isGroqActive -> Spacer(Modifier.size(actionSize))
                        canSend || showStopOnly -> trailing()
                        onLiveMode != null -> ExpressiveIconButton(preserveFill = true,
                            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onLiveMode() },
                            visualSize = actionSize,
                            modifier = Modifier.semantics { contentDescription = uiContext.getString(R.string.live_start) },
                            shape = CircleShape,
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary)) {
                            LiveGlyph(color = MaterialTheme.colorScheme.onPrimary)
                        }
                        else -> ExpressiveIconButton(preserveFill = true, onClick = {}, enabled = false,
                            visualSize = actionSize,
                            modifier = Modifier.semantics { contentDescription = uiContext.getString(R.string.ui_send_message) },
                            shape = CircleShape,
                            colors = IconButtonDefaults.iconButtonColors(
                                disabledContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .38f),
                                disabledContentColor = if (com.androidharness.app.ui.theme.LocalHarnessGlass.current.mode != com.androidharness.app.ui.theme.HarnessGlassMode.OFF) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onPrimary)) {
                            Icon(painterResource(R.drawable.ic_chat_arrow_up), null, Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
        }
    }
    if (editorExpanded) {
        ExpandedComposerEditor(
            value = value,
            busy = busy,
            canSend = canSend,
            sendAllowed = sendAllowed,
            attachments = attachments,
            onValueChange = latestOnValueChange,
            yandexIme = yandexIme,
            onPasteImages = onPasteImages,
            onSend = {
                editorExpanded = false
                onSend()
            },
            onStop = onStop,
            sendBlockedReason = sendBlockedReason,
            defaultSteering = defaultSteering,
            onDismiss = { editorExpanded = false },
        )
    }
    val scheme = MaterialTheme.colorScheme
    val glass = LocalHarnessGlass.current.mode != HarnessGlassMode.OFF
    if (!desktop) {
        val expanded = focused && !isGroqActive
        val inset by animateDpAsState(if (glass) 16.dp else if (expanded) 10.dp else 16.dp,
            expressiveSpatialSpec(), label = "composerInset")
        val pillCorner by animateDpAsState(if (glass || isGroqActive) 32.dp else if (expanded) 30.dp else 28.dp,
            expressiveSpatialSpec(), label = "composerCorner")
        val elevation by animateDpAsState(if (expanded && !glass) 2.dp else 0.dp,
            expressiveSpatialSpec(), label = "composerElevation")
        val outline by animateColorAsState(when {
            glass -> if (expanded) scheme.primary.copy(alpha = .18f) else Color.Transparent
            isGroqActive -> Color.Transparent
            expanded -> scheme.primary.copy(alpha = .55f)
            else -> scheme.outlineVariant.copy(alpha = .55f)
        }, expressiveEffectsSpec(), label = "composerOutline")
        Column(modifier.fillMaxWidth().padding(horizontal = inset, vertical = 8.dp * com.androidharness.app.ui.theme.LocalChatLayout.current.density.scale)
            .testTag("message-composer")
            .shadow(elevation, RoundedCornerShape(pillCorner), clip = false)
            .harnessGlassChrome(if (glass) Color.Transparent else if (isGroqActive) scheme.surfaceContainer else scheme.surfaceContainerHigh,
                RoundedCornerShape(pillCorner), centerOpacityFloor = if (glass) .32f else 0f)
            .border(1.dp, outline, RoundedCornerShape(pillCorner))) { recorderContent() }
    } else {
        Column(modifier.fillMaxWidth()
            .padding(horizontal = if (desktopInput) 12.dp else 20.dp, vertical = if (desktopInput) 6.dp else 12.dp)
            .harnessGlassChrome(if (glass) Color.Transparent else scheme.surfaceContainerHigh, RoundedCornerShape(if (glass || isGroqActive) 24.dp else 14.dp),
                centerOpacityFloor = if (glass) .32f else 0f)
            .border(1.dp, if (isGroqActive) Color.Transparent else if (focused) scheme.primary else scheme.outlineVariant,
                RoundedCornerShape(if (isGroqActive) 24.dp else 14.dp))) { recorderContent() }
    }

}

/**
 * The legacy value/onValueChange BasicTextField both composer fields run
 * on, the same TextFieldValue path the Edit message field uses. The
 * TextFieldState overload is deprecated in the other direction, so this
 * call carries the deprecation suppression in one place. Cursor color
 * follows the theme primary, as both fields had it.
 */
@Suppress("DEPRECATION")
@Composable
private fun LegacyComposerTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    textStyle: TextStyle,
    keyboardOptions: KeyboardOptions,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    onTextLayout: (TextLayoutResult) -> Unit = {},
    decorationBox: @Composable (@Composable () -> Unit) -> Unit = { innerTextField -> innerTextField() },
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        textStyle = textStyle,
        keyboardOptions = keyboardOptions,
        minLines = minLines,
        maxLines = maxLines,
        onTextLayout = onTextLayout,
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = decorationBox,
    )
}

/**
 * Fullscreen editor for a long draft. It edits through the same caller value
 * as the composer, so draft, cursor, selection, attachments, and queue state
 * are the composer's own and survive collapse untouched.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun ExpandedComposerEditor(
    value: TextFieldValue,
    busy: Boolean,
    canSend: Boolean,
    sendAllowed: Boolean,
    attachments: @Composable () -> Unit,
    onValueChange: (TextFieldValue) -> Unit,
    yandexIme: Boolean,
    onPasteImages: ((List<Uri>) -> Unit)?,
    onSend: () -> Unit,
    onStop: () -> Unit = {},
    sendBlockedReason: String? = null,
    /** Settings steering mode a busy send follows; null in chat mode. */
    defaultSteering: SteeringMode? = null,
    onDismiss: () -> Unit,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    // Same legacy value/onValueChange path as the main composer, with a
    // local value the IME sees verbatim. Composition-only changes stay
    // with the IME, exactly as in the main composer: echoing them to the
    // caller makes the main field treat them as external edits and push
    // its buffer back, fighting the keyboard for its composing region
    // while a shortcut is typed.
    var editorValue by remember { mutableStateOf(value) }
    var lastSent by remember { mutableStateOf(value) }
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val richContentEnabled = composerRichContentEnabled(yandexIme, onPasteImages != null)
    val latestRichContentEnabled = rememberUpdatedState(richContentEnabled)
    val latestOnPasteImages = rememberUpdatedState(onPasteImages)
    val defaultTextToolbar = LocalTextToolbar.current
    val editorTextToolbar = remember(defaultTextToolbar, uiContext) {
        composerPasteTextToolbar(
            defaultTextToolbar,
            uiContext,
            richContentEnabled = { latestRichContentEnabled.value },
            onPasteImages = { latestOnPasteImages.value },
        )
    }
    val imageDropTarget = remember(uiContext) {
        composerImageDropTarget(
            uiContext,
            richContentEnabled = { latestRichContentEnabled.value },
            onPasteImages = { latestOnPasteImages.value },
        )
    }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboard?.show()
    }
    // A keyboard flip while the editor is open rebuilds the session, so a
    // switch to Yandex drops rich acceptance and a switch away restores
    // image paste, exactly as in the main composer.
    val editorView = LocalView.current
    var lastYandexIme by remember { mutableStateOf(yandexIme) }
    LaunchedEffect(yandexIme) {
        if (yandexIme != lastYandexIme) {
            runCatching {
                val imm = uiContext.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? InputMethodManager
                imm?.restartInput(editorView)
            }
        }
        lastYandexIme = yandexIme
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Column(
                Modifier.fillMaxSize()
                    .statusBarsPadding()
                    // IME inset already spans the navigation-bar region;
                    // stacking navigationBarsPadding double-counts it.
                    .imePadding(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("composer-collapse")
                            .semantics { contentDescription = uiContext.getString(R.string.ui_collapse) },
                    ) {
                        Icon(Icons.Outlined.FullscreenExit, null, Modifier.size(20.dp))
                    }
                    Text(
                        uiContext.getString(R.string.ui_message_input),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (busy) ExpressiveIconButton(preserveFill = true,
                        onClick = onStop,
                        visualSize = 48.dp,
                        modifier = Modifier.testTag("composer-expanded-stop")
                            .semantics { contentDescription = uiContext.getString(R.string.settings_action_stop) },
                        shape = CircleShape,
                        colors = IconButtonDefaults.iconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        StopGlyph(color = MaterialTheme.colorScheme.onErrorContainer, size = 18.dp)
                    }
                    ExpressiveIconButton(preserveFill = true,
                        onClick = { if (canSend && sendAllowed) onSend() },
                        enabled = canSend && sendAllowed,
                        visualSize = 48.dp,
                        modifier = Modifier.testTag("composer-expanded-send")
                            .semantics {
                                // Name the timing like the main queue button,
                                // not only "Queue message" for both timings.
                                contentDescription = uiContext.getString(when {
                                    !busy -> R.string.ui_send_message
                                    defaultSteering == SteeringMode.AH_AUTO ->
                                        R.string.steering_send_steer
                                    defaultSteering == SteeringMode.AFTER_TASK ->
                                        R.string.steering_send_after
                                    else -> R.string.ui_queue_message
                                })
                                if (canSend && !sendAllowed && sendBlockedReason != null)
                                    stateDescription = sendBlockedReason
                            },
                        shape = CircleShape,
                        colors = IconButtonDefaults.iconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .38f),
                            disabledContentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Icon(painterResource(R.drawable.ic_chat_arrow_up), null, Modifier.size(20.dp))
                    }
                }
                attachments()
                InterceptPlatformTextInput(
                    interceptor = remember(uiContext) {
                        composerTextInputInterceptor(
                            uiContext,
                            richContentEnabled = { latestRichContentEnabled.value },
                            onPasteImages = { latestOnPasteImages.value },
                        )
                    },
                ) {
                CompositionLocalProvider(LocalTextToolbar provides editorTextToolbar) {
                LegacyComposerTextField(
                    value = editorValue,
                    onValueChange = { next ->
                        editorValue = next
                        if (editorValueChanged(lastSent, next)) {
                            lastSent = next
                            latestOnValueChange(next)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .focusRequester(focusRequester)
                        .semantics { contentDescription = uiContext.getString(R.string.ui_message_input) }
                        .dragAndDropTarget(
                            shouldStartDragAndDrop = { event ->
                                latestRichContentEnabled.value &&
                                    event.mimeTypes().any(::isComposerImageMime)
                            },
                            target = imageDropTarget,
                        )
                        .testTag("composer-expanded-editor"),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        autoCorrectEnabled = true,
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Default,
                    ),
                )
                }
                }
            }
        }
    }
}

/**
 * Small tap target at the end of the field: rewrites the draft for review.
 * It never sends or edits by itself; the preview decides.
 */
@Composable
private fun ImprovePromptButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val haptics = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    // Pinned to the painted 36dp face (plus its 2dp start padding) so the
    // 48dp hit box overflows without growing the row. The hit box is offset
    // 1dp to the start so it tiles its 48dp slot instead of overlapping the
    // voice slot; the face stays exactly where it painted before.
    Box(
        modifier = modifier
            .padding(start = 2.dp)
            .size(36.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.align(Alignment.Center)
                .offset(x = (-1).dp)
                .requiredSize(48.dp)
                .clickable(
                    interactionSource = interactions,
                    indication = null,
                    onClickLabel = uiContext.getString(R.string.prompt_improve_action),
                    role = androidx.compose.ui.semantics.Role.Button,
                ) {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    onClick()
                }
                .semantics { contentDescription = uiContext.getString(R.string.prompt_improve_action) }
                .testTag("composer-improve-prompt"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.offset(x = 1.dp)
                    .size(36.dp)
                    .graphicsLayer {
                        val faceScale = if (pressed) .9f else 1f
                        scaleX = faceScale; scaleY = faceScale
                    }
                    .clip(CircleShape)
                    .indication(interactions, ripple(color = MaterialTheme.colorScheme.primary)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** Tonal twin of the queue button; the answer opens in the /btw sheet and never joins the chat. */
@Composable
private fun AskAsideButton(size: Dp, onClick: () -> Unit) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val haptics = LocalHapticFeedback.current
    ExpressiveIconButton(preserveFill = true,
        onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onClick() },
        visualSize = size,
        modifier = Modifier.testTag("composer-ask-aside")
            .semantics { contentDescription = uiContext.getString(R.string.btw_composer_action) },
        shape = RoundedCornerShape(size / 2),
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Icon(painterResource(R.drawable.ic_chat_btw), null, Modifier.size(19.dp))
    }
}

// ---------------------------------------------------------------------------
// Lock Rail
// ---------------------------------------------------------------------------

@Composable
private fun LockRail(
    visible: Boolean,
    progress: Float,
) {
    val appear by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = defaultEffectsSpec(),
        label = "lockRailAppear",
    )
    if (appear <= 0.01f) return

    val fill = progress * progress * (3f - 2f * progress)

    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val filled = MaterialTheme.colorScheme.primary
    val glyphColor = if (progress > 0.72f) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val chevron by animateFloatAsState(-4f * progress, fastSpatialSpec(), label = "lockRailChevron")

    Box(
        modifier = Modifier
            .offset(y = (-84).dp)
            .graphicsLayer {
                alpha = appear
                translationY = (1f - appear) * 24.dp.toPx()
                scaleX = 0.9f + 0.1f * appear + 0.08f * progress
                scaleY = scaleX
            }
            .requiredSize(width = 42.dp, height = 76.dp)
            .shadow(3.dp, RoundedCornerShape(21.dp), clip = false)
            .clip(RoundedCornerShape(21.dp))
            .background(track),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(fraction = fill.coerceIn(0f, 1f))
                .background(filled),
        )
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            LockGlyph(color = glyphColor, size = 18.dp, open = 1f - progress)
            UpGlyph(
                color = glyphColor.copy(alpha = 0.55f + 0.45f * progress),
                size = 16.dp,
                modifier = Modifier.graphicsLayer { translationY = chevron * (1f - progress) },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Mic Button with Gestures
// ---------------------------------------------------------------------------

@Composable
private fun HuliaMicButton(
    recording: Boolean,
    cancelArmed: Boolean,
    available: Boolean,
    level: Float,
    dragX: Float,
    dragY: Float,
    onStart: () -> Unit,
    onTapLock: () -> Unit = {},
    onFinish: () -> Unit,
    onCancel: () -> Unit,
    onLock: () -> Unit,
    onCancelArmedChange: (Boolean) -> Unit,
    onDrag: (Float, Float) -> Unit,
    size: Dp = 52.dp,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val haptics = LocalHapticFeedback.current

    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    var windowPosition by remember { mutableStateOf(Offset.Zero) }
    val start by rememberUpdatedState(onStart)
    val tapLock by rememberUpdatedState(onTapLock)
    val finish by rememberUpdatedState(onFinish)
    val cancel by rememberUpdatedState(onCancel)
    val lock by rememberUpdatedState(onLock)
    val armCancel by rememberUpdatedState(onCancelArmedChange)
    val drag by rememberUpdatedState(onDrag)

    val background by animateColorAsState(
        targetValue = when {
            cancelArmed -> MaterialTheme.colorScheme.error
            recording -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.surfaceContainerHighest
        },
        animationSpec = expressiveEffectsSpec(),
        label = "micColor",
    )
    val glyphColor by animateColorAsState(
        targetValue = when {
            cancelArmed -> MaterialTheme.colorScheme.onError
            recording -> MaterialTheme.colorScheme.onPrimary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = expressiveEffectsSpec(),
        label = "micGlyphColor",
    )
    val corner by animateDpAsState(
        targetValue = if (LocalHarnessGlass.current.mode != HarnessGlassMode.OFF) size / 2 else if (recording) 26.dp else 17.dp,
        animationSpec = expressiveSpatialSpec(),
        label = "micCorner",
    )
    val buttonScale by animateFloatAsState(
        targetValue = if (pressed || recording) 1.03f else 1f,
        animationSpec = expressiveSpatialSpec(),
        label = "micScale",
    )

    val density = LocalDensity.current
    val cancelDistancePx = with(density) { CancelDistance.toPx() }
    val lockDistancePx = with(density) { LockDistance.toPx() }

    // Pinned to the painted size; the gesture/semantics box below is a
    // centred 48dp hit target overflowing it, face and drag maths unchanged.
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .requiredSize(composerHitSizeDp(size.value.toInt()).dp)
                // Track window coordinates because opening the recording panel
                // changes the input height while this gesture is still in progress.
                .onGloballyPositioned { val next = it.positionInWindow(); if (next != windowPosition) windowPosition = next }
                .pointerInput(available) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)

                        if (!available) return@awaitEachGesture
                        val press = PressInteraction.Press(down.position)
                        interactions.tryEmit(press)
                        val origin = down.position + windowPosition
                        val deadline = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                        var armed = false
                        var locked = false
                        var started = false
                        try {
                            while (true) {
                                val event = if (started) awaitPointerEvent() else withTimeoutOrNull(
                                    (deadline - android.os.SystemClock.uptimeMillis()).coerceAtLeast(1L)
                                ) { awaitPointerEvent() }
                                if (event == null) {
                                    started = true
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    start()
                                    continue
                                }
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val delta = change.position + windowPosition - origin
                                if (!started && delta.getDistance() > viewConfiguration.touchSlop) {
                                    started = true
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    start()
                                }
                                if (!started) continue
                                change.consume()
                                drag(delta.x, delta.y)
                                val vertical = -delta.y > abs(delta.x)
                                if (vertical && -delta.y >= lockDistancePx) {
                                    locked = true
                                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                    lock()
                                    break
                                }
                                val away = !vertical && delta.x <= -cancelDistancePx
                                if (away != armed) {
                                    armed = away
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    armCancel(away)
                                }
                            }
                            if (!started) {
                                down.consume()
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                tapLock()
                            } else if (!locked) {
                                if (armed) cancel() else finish()
                            }
                        } finally {
                            interactions.tryEmit(PressInteraction.Release(press))
                            drag(0f, 0f)
                            armCancel(false)
                        }
                    }
                }
                .semantics {
                    role = androidx.compose.ui.semantics.Role.Button
                    onClick {
                        if (available && !recording) onTapLock()
                        available && !recording
                    }
                    contentDescription = if (recording) {
                        uiContext.getString(R.string.ui_recording_release_to_send_slide_left_to)
                    } else {
                        uiContext.getString(R.string.ui_tap_to_lock_recording_hold_to_record)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(size)
                    .graphicsLayer {
                        scaleX = buttonScale
                        scaleY = buttonScale
                        translationX = dragX.coerceIn(-cancelDistancePx * 1.15f, 0f)
                        translationY = dragY.coerceIn(-lockDistancePx, 0f)
                    }
                    .clip(RoundedCornerShape(corner))
                    .then(if (LocalHarnessGlass.current.mode != HarnessGlassMode.OFF && !recording && !cancelArmed) Modifier
                        else Modifier.harnessGlassChrome(background, RoundedCornerShape(corner)))
                    .indication(interactions, ripple(color = glyphColor)),
                contentAlignment = Alignment.Center,
            ) {
                Crossfade(targetState = cancelArmed, animationSpec = expressiveEffectsSpec(), label = "micCancelGlyph") { cancelling ->
                    if (cancelling) TrashGlyph(color = glyphColor) else MicGlyph(color = glyphColor)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Leading Attachment Button
// ---------------------------------------------------------------------------

@Composable
private fun ComposerLeadingButton(
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onSchedule: (() -> Unit)?,
    scheduleUnavailableReason: String?,
    onLiveMode: (() -> Unit)?,
    autoSendEnabled: Boolean = false,
    autoSendShowInPlus: Boolean = true,
    onToggleAutoSend: (() -> Unit)? = null,
    size: Dp = 52.dp,
    contextRing: ContextRing? = null,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val haptics = LocalHapticFeedback.current
    var expanded by remember { mutableStateOf(false) }
    var contextOpen by remember { mutableStateOf(false) }

    Box {
        if (contextRing != null) ContextRingPlusButton(
            meter = contextRing.meter,
            active = expanded || contextOpen,
            size = size,
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); expanded = true },
            onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); contextOpen = true },
        ) else ExpressiveIconButton(
            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); expanded = true },
            glassDecoration = false,
            visualSize = size,
            modifier = Modifier
                .semantics {
                    contentDescription = uiContext.getString(R.string.ui_message_actions)
                    stateDescription = uiContext.getString(
                        if (expanded) R.string.ui_expanded else R.string.ui_collapsed)
                },
            shape = if (LocalHarnessGlass.current.mode != HarnessGlassMode.OFF) CircleShape else RoundedCornerShape(17.dp),
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = if (expanded) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                contentColor = if (expanded) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) {
            Icon(painterResource(R.drawable.ic_chat_plus), null, Modifier.size(18.dp))
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            if (contextRing != null) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(uiContext.getString(R.string.ui_context_and_usage))
                            Text(contextRing.meter.summary, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { ContextRingGlyph(contextRing.meter) },
                    onClick = { expanded = false; contextOpen = true },
                    modifier = Modifier.testTag("composer-context-item"),
                )
                androidx.compose.material3.HorizontalDivider()
            }
            DropdownMenuItem(
                text = { Text(uiContext.getString(R.string.ui_photo_or_image)) },
                leadingIcon = { ImageGlyph(color = MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp) },
                onClick = {
                    expanded = false
                    onPickImage()
                },
            )
            DropdownMenuItem(
                text = { Text(uiContext.getString(R.string.ui_any_file)) },
                leadingIcon = { Icon(Icons.Outlined.Description, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
                onClick = {
                    expanded = false
                    onPickFile()
                },
            )
            if (onToggleAutoSend != null && autoSendShowInPlus) {
                androidx.compose.material3.HorizontalDivider()
                DropdownMenuItem(
                    text = {
                        androidx.compose.foundation.layout.Column {
                            Text(uiContext.getString(R.string.settings_voice_auto_send))
                            Text(uiContext.getString(R.string.settings_voice_auto_send_desc), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp)) },
                    trailingIcon = { Text(if (autoSendEnabled) "ON" else "OFF", style = MaterialTheme.typography.labelSmall, color = if (autoSendEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
                    onClick = { expanded = false; onToggleAutoSend() },
                )
            }
            if (onLiveMode != null) {
                androidx.compose.material3.HorizontalDivider()
                DropdownMenuItem(
                    text = {
                        androidx.compose.foundation.layout.Column {
                            Text(uiContext.getString(R.string.live_title))
                            Text(uiContext.getString(R.string.live_experimental), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary)
                        }
                    },
                    leadingIcon = { LiveGlyph(color = MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp) },
                    onClick = { expanded = false; onLiveMode() },
                )
            }
            if (onSchedule != null) {
                androidx.compose.material3.HorizontalDivider()
                DropdownMenuItem(
                    text = {
                        androidx.compose.foundation.layout.Column {
                            Text(uiContext.getString(R.string.ui_schedule_message))
                            scheduleUnavailableReason?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                        }
                    },
                    leadingIcon = { Icon(androidx.compose.material.icons.Icons.Outlined.Schedule, null) },
                    enabled = scheduleUnavailableReason == null,
                    onClick = { expanded = false; onSchedule() },
                )
            }
        }
        contextRing?.popover?.invoke(contextOpen) { contextOpen = false }
    }
}

/**
 * The + button for coding conversations: the context window fills a ring around it.
 * Tap opens the + menu, long-press jumps straight to context and usage.
 */
@Composable
private fun ContextRingPlusButton(
    meter: ContextMeter,
    active: Boolean,
    size: Dp,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .88f else 1f, expressiveSpatialSpec(), label = "plusRingScale")
    val progress by animateFloatAsState(meter.fraction, expressiveEffectsSpec(), label = "plusRingProgress")
    val container by animateColorAsState(if (active) scheme.secondaryContainer else Color.Transparent,
        expressiveEffectsSpec(), label = "plusRingContainer")
    val glyph by animateColorAsState(if (active) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
        expressiveEffectsSpec(), label = "plusRingGlyph")
    val ringSize = (size - 6.dp).coerceIn(30.dp, 40.dp)
    val actions = uiContext.getString(R.string.ui_message_actions)
    val contextLabel = uiContext.getString(R.string.ui_context_and_usage)
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
    Box(
        Modifier.align(Alignment.Center)
            .requiredSize(composerHitSizeDp(size.value.toInt()).dp)
            .combinedClickable(
                interactionSource = interactions,
                indication = null,
                onClickLabel = actions,
                role = androidx.compose.ui.semantics.Role.Button,
                onLongClickLabel = contextLabel,
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .semantics {
                contentDescription = actions
                stateDescription = "$contextLabel: ${meter.summary}" +
                    if (active) ", " + uiContext.getString(R.string.ui_expanded) else ""
            }
            .testTag("composer-plus"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(ringSize)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(CircleShape)
                .background(container)
                .indication(interactions, ripple())
                .drawWithContent {
                    drawContent()
                    drawContextRing(meter, 2.5.dp, progress)
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_chat_plus), null, Modifier.size(18.dp), tint = glyph)
        }
    }
    }
}

/**
 * Chevron-badge geometry for [QueueSendButton], in dp relative to the send
 * button's top-start. The painted badge keeps its old corner position; the
 * 48dp hit box grows up and to the end from it, with only 2dp of slop toward
 * the send face, so the send centre stays a queue tap and the hit box never
 * reaches the stop / ask-aside slots to the start. The overflow past the
 * composer edge is the price of a full-size target on a corner badge: the
 * alternative (centring 48dp on the badge) would cover the send arrow.
 */
internal data class QueueBadgeHitGeometry(
    val visualSizeDp: Int,
    val hitSizeDp: Int,
    val hitLeftDp: Int,
    val hitTopDp: Int,
    val offsetXDp: Int,
    val offsetYDp: Int,
    val visualInsetDp: Int,
)

internal fun queueBadgeHitGeometry(sendSizeDp: Int): QueueBadgeHitGeometry {
    val visualSizeDp = if (sendSizeDp < 40) 18 else 22
    val hitSizeDp = 48
    val slopDp = 2
    // Painted badge position, unchanged from the 28dp-hit version: its end
    // edge overhangs the send by 3dp and its top sits 3dp above it.
    val visualLeftDp = sendSizeDp - visualSizeDp + 3
    val visualBottomDp = visualSizeDp - 3
    val hitLeftDp = visualLeftDp - slopDp
    val hitTopDp = visualBottomDp + slopDp - hitSizeDp
    return QueueBadgeHitGeometry(
        visualSizeDp = visualSizeDp,
        hitSizeDp = hitSizeDp,
        hitLeftDp = hitLeftDp,
        hitTopDp = hitTopDp,
        // align(TopEnd) parks the hit box at (sendSize - hit, 0) before offset.
        offsetXDp = hitLeftDp - (sendSizeDp - hitSizeDp),
        offsetYDp = hitTopDp,
        visualInsetDp = slopDp,
    )
}

/**
 * Send while the agent works. Tap queues with the Settings steering mode;
 * holding — or tapping the chevron badge, so the menu is discoverable
 * without knowing the long-press — opens a menu to steer at the next step
 * or wait for the task to end.
 */
@Composable
private fun QueueSendButton(
    size: Dp,
    enabled: Boolean,
    defaultSteering: SteeringMode? = null,
    sendBlockedReason: String? = null,
    onSend: () -> Unit,
    onSendSteered: (SteeringMode) -> Unit,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val held = pressed || menuOpen
    val corner by animateDpAsState(if (held) 12.dp else size / 2, expressiveSpatialSpec(), label = "queueSendCorner")
    val scale by animateFloatAsState(if (pressed) .9f else 1f, expressiveSpatialSpec(), label = "queueSendScale")
    val glass = LocalHarnessGlass.current.mode != HarnessGlassMode.OFF
    val face = if (glass) 40.dp else size
    val shape = RoundedCornerShape(corner.coerceAtMost(face / 2))
    val fill = if (enabled) scheme.primary else scheme.primary.copy(alpha = .38f)
    // The tap label names when this message will be read, so TalkBack users
    // are not told only "Queue message" for two different timings.
    val sendLabel = uiContext.getString(when (defaultSteering) {
        SteeringMode.AH_AUTO -> R.string.steering_send_steer
        SteeringMode.AFTER_TASK -> R.string.steering_send_after
        null -> R.string.ui_queue_message
    })
    val chooseLabel = uiContext.getString(R.string.steering_send_menu_label)
    val menuHint = uiContext.getString(R.string.steering_send_menu_hint)
    val badge = queueBadgeHitGeometry(size.value.toInt())
    val badgeInteractions = remember { MutableInteractionSource() }
    val badgePressed by badgeInteractions.collectIsPressedAsState()
    // Pinned to the send size: the badge hit box overflows this box, and
    // letting it measure into the parent would grow the composer row.
    Box(Modifier.size(size)) {
        Box(
            Modifier.align(Alignment.Center)
                .requiredSize(composerHitSizeDp(size.value.toInt()).dp)
                .combinedClickable(
                    interactionSource = interactions,
                    indication = null,
                    enabled = enabled,
                    role = androidx.compose.ui.semantics.Role.Button,
                    onClickLabel = sendLabel,
                    onLongClickLabel = chooseLabel,
                    onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menuOpen = true },
                    onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); onSend() },
                )
                .semantics {
                    contentDescription = sendLabel
                    // Blocked reason wins; otherwise TalkBack hears that a
                    // timing menu exists instead of only the long-press label.
                    if (enabled) stateDescription = menuHint else sendBlockedReason?.let { stateDescription = it }
                }
                .testTag("composer-queue-send"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(face)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .then(if (glass) Modifier.harnessGlass(fill, shape) else Modifier)
                    .clip(shape)
                    .background(if (glass) fill.copy(alpha = fill.alpha * .88f) else fill)
                    .indication(interactions, ripple(color = scheme.onPrimary)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_chat_arrow_up), null, Modifier.size(20.dp), tint = scheme.onPrimary)
            }
        }
        // Visible affordance for the timing menu: long-press alone was
        // undiscoverable. The badge is its own button (same label as the
        // long-press), disabled with the send so it cannot queue past a
        // blocked attachment. Its hit box is a full 48dp (see
        // queueBadgeHitGeometry); requiredSize lets it overflow the pinned
        // send box instead of being coerced to it, and no clip keeps the
        // hit corners live. Press feedback paints on the badge itself, so
        // the clickable carries no square 48dp ripple over the composer.
        Box(
            Modifier.align(Alignment.TopEnd)
                .offset(x = badge.offsetXDp.dp, y = badge.offsetYDp.dp)
                .requiredSize(badge.hitSizeDp.dp)
                .clickable(
                    interactionSource = badgeInteractions,
                    indication = null,
                    enabled = enabled,
                    role = androidx.compose.ui.semantics.Role.Button,
                    onClickLabel = chooseLabel,
                ) { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menuOpen = true }
                .semantics {
                    contentDescription = chooseLabel
                    // A blocked reason wins, as on the send; otherwise say
                    // when the menu this badge opens is already open.
                    if (!enabled) sendBlockedReason?.let { stateDescription = it }
                    else if (menuOpen) stateDescription =
                        uiContext.getString(R.string.ui_expanded)
                }
                .testTag("composer-queue-send-menu"),
            contentAlignment = Alignment.BottomStart,
        ) {
            Box(
                Modifier.padding(start = badge.visualInsetDp.dp, bottom = badge.visualInsetDp.dp)
                    .size(badge.visualSizeDp.dp)
                    .graphicsLayer {
                        val badgeScale = if (badgePressed) .9f else 1f
                        scaleX = badgeScale; scaleY = badgeScale
                    }
                    .clip(CircleShape)
                    .background(
                        if (badgePressed && enabled) scheme.primaryContainer
                        else scheme.surface.copy(alpha = if (enabled) 1f else .38f))
                    .border(1.dp, scheme.outlineVariant, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.ExpandLess, null, Modifier.size(badge.visualSizeDp.dp * .7f),
                    tint = if (enabled) scheme.primary else scheme.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            Text(
                chooseLabel,
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 4.dp),
            )
            SteerMenuItem(
                icon = Icons.AutoMirrored.Rounded.AltRoute,
                title = uiContext.getString(R.string.steering_send_steer),
                detail = uiContext.getString(R.string.steering_send_steer_desc),
                container = scheme.primaryContainer,
                content = scheme.onPrimaryContainer,
                tag = "composer-steer-next-step",
            ) { menuOpen = false; haptics.performHapticFeedback(HapticFeedbackType.Confirm); onSendSteered(SteeringMode.AH_AUTO) }
            SteerMenuItem(
                icon = Icons.Rounded.HourglassTop,
                title = uiContext.getString(R.string.steering_send_after),
                detail = uiContext.getString(R.string.steering_send_after_desc),
                container = scheme.tertiaryContainer,
                content = scheme.onTertiaryContainer,
                tag = "composer-steer-after-task",
            ) { menuOpen = false; haptics.performHapticFeedback(HapticFeedbackType.Confirm); onSendSteered(SteeringMode.AFTER_TASK) }
        }
    }
}

@Composable
private fun SteerMenuItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
    container: Color,
    content: Color,
    tag: String,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        leadingIcon = {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(container), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(20.dp), tint = content)
            }
        },
        onClick = onClick,
        modifier = Modifier.testTag(tag),
    )
}

@Composable
private fun DiscardRecordingButton(onClick: () -> Unit, size: Dp = 52.dp, transcribing: Boolean = false) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    ExpressiveIconButton(
        onClick = onClick,
        visualSize = size,
        modifier = Modifier
            .semantics { contentDescription = uiContext.getString(if (transcribing) R.string.settings_action_cancel else R.string.ui_discard_recording) },
        shape = CircleShape,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Icon(Icons.Filled.Close, null, Modifier.size(22.dp))
    }
}

private fun formatClipDuration(durationMs: Int): String {
    val totalSec = (durationMs / 1000).coerceAtLeast(0)
    val min = totalSec / 60
    val sec = totalSec % 60
    return String.format("%02d:%02d", min, sec)
}

/**
 * True when the default IME id belongs to Yandex Keyboard. Matched on the
 * package segment containing "yandex" rather than one exact id, so regional
 * or renamed Yandex builds still count; a false positive only disables
 * keyboard image paste in this composer, never text input or suggestions.
 */
internal fun isYandexIme(imeId: String?): Boolean =
    imeId?.substringBefore('/')?.contains("yandex", ignoreCase = true) == true

/**
 * Whether the composer accepts rich content (keyboard-committed, pasted,
 * or dragged images) at all. Never under Yandex: advertising any-content
 * acceptance makes Yandex answer with rich-content chips in the suggestion
 * strip instead of its saved-clip shortcut phrase, and the shortcut is
 * never offered. A plain editor gets the phrase offered in the strip and
 * committed as plain text. Also off when the caller takes no pasted
 * images, so no keyboard is promised acceptance nobody handles.
 */
internal fun composerRichContentEnabled(yandexIme: Boolean, pasteImagesAvailable: Boolean): Boolean =
    pasteImagesAvailable && !yandexIme

/** True for an image MIME type, wildcard included. */
internal fun isComposerImageMime(mimeType: String?): Boolean =
    mimeType != null && mimeType.startsWith("image/")

/**
 * Whether a keyboard-committed content item becomes an attachment: rich
 * acceptance on, and the committed item is an image. Anything else falls
 * through to the field's own connection, exactly as the old content
 * receiver returned non-image content unconsumed.
 */
internal fun composerAcceptsCommittedContent(mimeType: String?, richContentEnabled: Boolean): Boolean =
    richContentEnabled && mimeType != null && mimeType.startsWith("image/")

/** Current default IME id, or null when unreadable. Read fresh at session start. */
internal fun readDefaultImeId(context: android.content.Context): String? =
    runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
    }.getOrNull()

/**
 * Plain-text inputType for a Yandex session: text class, normal variation,
 * autocorrect on, and neither NO_SUGGESTIONS nor AUTO_COMPLETE (both tell
 * the IME to keep dictionary candidates, which is where saved-clip
 * shortcuts live, out of the strip). Multiline and capitalization flags
 * pass through untouched.
 */
internal fun yandexPlainTextInputType(inputType: Int): Int {
    if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return inputType
    val cleared = inputType and InputType.TYPE_MASK_VARIATION.inv() and
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS.inv() and
        InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE.inv()
    return cleared or InputType.TYPE_TEXT_VARIATION_NORMAL or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
}

/**
 * Plain imeOptions for a Yandex session: action bits and presentation flags
 * pass through; NO_PERSONALIZED_LEARNING (incognito-style classification a
 * keyboard may map to hiding personalized offers) and FORCE_ASCII (can move
 * the keyboard to a layout where the shortcut does not match) are cleared.
 */
internal fun yandexPlainImeOptions(imeOptions: Int): Int =
    imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING.inv() and
        EditorInfo.IME_FLAG_FORCE_ASCII.inv()

/** Mutates [info] into a plain text editor when [yandexIme]; no-op otherwise. */
internal fun sanitizeEditorInfoForYandex(info: EditorInfo, yandexIme: Boolean) {
    if (!yandexIme) return
    // No rich-content acceptance: advertising any-content acceptance made
    // Yandex answer with strip chips instead of offering the saved-clip
    // shortcut phrase.
    info.contentMimeTypes = null
    info.inputType = yandexPlainTextInputType(info.inputType)
    info.imeOptions = yandexPlainImeOptions(info.imeOptions)
    info.privateImeOptions = null
    info.hintLocales = null
}

/**
 * Session-start interceptor: reads the default IME fresh when the input
 * connection is created, so a keyboard switch that raced focus or
 * recomposition cannot leave Yandex with the previous keyboard's
 * EditorInfo, or another keyboard with Yandex's plain one.
 *
 * A Yandex session is a plain text editor and its connection passes
 * through unwrapped, so shortcuts commit as plain text. Any other
 * keyboard with rich acceptance on gets the any-content advertisement
 * the old content receiver made, and its connection is wrapped so a
 * keyboard-committed image (Gboard clipboard or sticker, Samsung image)
 * becomes an attachment. The legacy field cannot be a content receiver,
 * so this platform Commit Content path is what preserves keyboard image
 * paste on it. Non-image committed content falls through to the field's
 * own connection unconsumed, as the old receiver returned it.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun composerTextInputInterceptor(
    context: android.content.Context,
    richContentEnabled: () -> Boolean,
    onPasteImages: () -> ((List<Uri>) -> Unit)?,
): PlatformTextInputInterceptor = PlatformTextInputInterceptor { request, nextHandler ->
    val appContext = context.applicationContext
    nextHandler.startInputMethod(
        PlatformTextInputMethodRequest { outAttributes ->
            val connection = request.createInputConnection(outAttributes)
            val yandex = isYandexIme(readDefaultImeId(appContext))
            sanitizeEditorInfoForYandex(outAttributes, yandex)
            if (yandex || !richContentEnabled() || onPasteImages() == null) {
                connection
            } else {
                outAttributes.contentMimeTypes = arrayOf("*/*")
                composerCommitContentConnection(connection, richContentEnabled, onPasteImages)
            }
        },
    )
}

/** Wraps [connection] so committed images route to attachments. */
internal fun composerCommitContentConnection(
    connection: InputConnection,
    richContentEnabled: () -> Boolean,
    onPasteImages: () -> ((List<Uri>) -> Unit)?,
): InputConnection = object : InputConnectionWrapper(connection, true) {
    override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
        val mimeType = info.description?.takeIf { it.mimeTypeCount > 0 }?.getMimeType(0)
        val pasteImages = onPasteImages()
        if (pasteImages == null ||
            !composerAcceptsCommittedContent(mimeType, richContentEnabled())
        ) {
            return super.commitContent(info, flags, opts)
        }
        if (flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0) {
            // The attachment import copies the image asynchronously, so
            // the grant is requested and deliberately not released here:
            // releasing on return could revoke read access before the
            // copy lands. The temporary grant dies with the session.
            val granted = runCatching { info.requestPermission() }.isSuccess
            if (!granted) return false
        }
        val uri = info.contentUri
        Handler(Looper.getMainLooper()).post { pasteImages(listOf(uri)) }
        return true
    }
}

/** Image URIs in a clip, empty when the clip carries no image. */
internal fun clipDataImageUris(clip: ClipData?): List<Uri> {
    if (clip == null || clip.description?.hasMimeType("image/*") != true) return emptyList()
    return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it)?.uri }
}

/** Image URIs currently on the clipboard, empty when none. */
internal fun clipboardImageUris(context: android.content.Context): List<Uri> {
    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
        as? ClipboardManager ?: return emptyList()
    return runCatching { clipDataImageUris(clipboard.primaryClip) }.getOrDefault(emptyList())
}

/**
 * The platform text toolbar with one change: Paste also routes clipboard
 * images to attachments, which the legacy field's own paste cannot do.
 * Text in the same clip still pastes as text through the field's own
 * paste callback, copy, cut, select all, and autofill delegate untouched,
 * and with rich acceptance off (Yandex) paste is the field's own plain
 * text paste exactly. An image-only clip gets a Paste item even when the
 * field offered none because the clip holds no text.
 */
internal fun composerPasteTextToolbar(
    default: TextToolbar,
    context: android.content.Context,
    richContentEnabled: () -> Boolean,
    onPasteImages: () -> ((List<Uri>) -> Unit)?,
): TextToolbar = object : TextToolbar {
    override val status: TextToolbarStatus get() = default.status

    override fun hide() = default.hide()

    private fun wrapPaste(onPasteRequested: (() -> Unit)?): (() -> Unit)? {
        val pasteImages = onPasteImages()
        if (!richContentEnabled() || pasteImages == null) return onPasteRequested
        if (onPasteRequested == null && clipboardImageUris(context).isEmpty()) return null
        return {
            val uris = if (richContentEnabled()) clipboardImageUris(context) else emptyList()
            if (uris.isNotEmpty()) onPasteImages()?.invoke(uris)
            onPasteRequested?.invoke()
        }
    }

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
        onAutofillRequested: (() -> Unit)?,
    ) {
        default.showMenu(
            rect,
            onCopyRequested,
            wrapPaste(onPasteRequested),
            onCutRequested,
            onSelectAllRequested,
            onAutofillRequested,
        )
    }

    @Deprecated("Use the showMenu overload with onAutofillRequested")
    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) {
        @Suppress("DEPRECATION")
        default.showMenu(
            rect,
            onCopyRequested,
            wrapPaste(onPasteRequested),
            onCutRequested,
            onSelectAllRequested,
        )
    }
}

/**
 * Drop target for images dragged onto the composer, the drag-and-drop
 * half of what the old content receiver took. Text drags are not
 * accepted here and keep the field's own handling. Gated off under
 * Yandex like every rich path.
 */
internal fun composerImageDropTarget(
    context: android.content.Context,
    richContentEnabled: () -> Boolean,
    onPasteImages: () -> ((List<Uri>) -> Unit)?,
): DragAndDropTarget = object : DragAndDropTarget {
    override fun onDrop(event: DragAndDropEvent): Boolean {
        val pasteImages = onPasteImages()
        if (!richContentEnabled() || pasteImages == null) return false
        val androidEvent = event.toAndroidDragEvent()
        // Cross-app dragged URIs need the drag permission; the import
        // copies asynchronously, so it is not released on return.
        runCatching { context.findActivity()?.requestDragAndDropPermissions(androidEvent) }
        val uris = clipDataImageUris(androidEvent.clipData)
        if (uris.isEmpty()) return false
        pasteImages(uris)
        return true
    }
}

/** The activity behind a context, through any wrappers, or null. */
internal fun android.content.Context.findActivity(): Activity? {
    var current: android.content.Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

/** True when an expanded-editor value carries a text or selection change. */
/**
 * Strip object-replacement and interlinear annotation chars
 * (U+FFFC etc.) that keyboards/paste inject for embedded objects.
 * Left in, they reach providers/tools and can NPE downstream,
 * masked by a later chain stage exiting 0. Selection is remapped.
 */
internal fun sanitizeComposerValue(value: TextFieldValue): TextFieldValue {
    if (value.text.none { it in '\uFFFC'..'\uFFFD' || it == '\uFEFF' }) return value
    fun clean(text: String) = text.filterNot {
        it in '\uFFFC'..'\uFFFD' || it == '\uFEFF'
    }
    val start = clean(value.text.take(value.selection.start)).length
    val end = clean(value.text.take(value.selection.end)).length
    return value.copy(
        text = clean(value.text),
        selection = androidx.compose.ui.text.TextRange(start, end),
        composition = null,
    )
}

internal fun editorValueChanged(previous: TextFieldValue, next: TextFieldValue): Boolean =
    previous.text != next.text || previous.selection != next.selection

/**
 * Tells apart the three kinds of value the composer sync can see, so an IME
 * commit is never overwritten by a stale caller value (#127).
 *
 * The field owns a local [TextFieldValue] on the legacy
 * value/onValueChange path; the caller holds a mirrored one. Edits flow
 * out through onValueChange, while SideEffect runs on every
 * recomposition, including animation frames. Between an IME commit (tapping a
 * suggestion, pressing space, inserting a Yandex clipboard shortcut) and the
 * caller mirror landing, a recomposition can still see the old caller value.
 * Comparing that stale value against the newest field value looks exactly like
 * a caller-set edit, and pushing it back replaces the whole buffer, clearing
 * the composing region the keyboard owns. Yandex then drops next-word
 * suggestions after the first word and loses shortcut commits.
 *
 * The fix is to remember both directions: [lastSeenCaller] only advances when
 * the caller value actually changes, so a stale recomposition is a no-op, and
 * [lastSent] marks echoes of our own edits so they are never pushed back in.
 * Composition is deliberately not compared: it belongs to the IME.
 */
internal class ComposerValueSync(initial: TextFieldValue) {
    private var lastSeenCaller: TextFieldValue = initial
    private var lastSent: TextFieldValue = initial
    // Field values sent to the caller whose echo has not been observed yet.
    // Glide typing can advance the field again before SideEffect observes
    // the caller's intermediate echo ("How are" after the field already
    // holds "How are "); that lagging echo is not an external edit, and
    // pushing it back would rewind the field and kill the IME composition.
    // Echoes are consumed once, so a later genuine revert to the same text
    // (clear after send, undo, repeat slash pick) is still pushed in.
    private val pendingEchoes = ArrayDeque<TextFieldValue>()

    private fun sameTextAndSelection(a: TextFieldValue, b: TextFieldValue): Boolean =
        a.text == b.text && a.selection == b.selection

    /**
     * A caller value observed during composition. Returns true only for a
     * genuine external edit (clear after send, voice insert, slash pick) that
     * must be pushed into the field. Stale values and echoes return false.
     */
    fun onCallerValue(value: TextFieldValue): Boolean {
        if (sameTextAndSelection(value, lastSeenCaller)) return false
        lastSeenCaller = value
        // Text-only echo match: the caller may normalize selection on
        // the way back (saver, draft restore, cursor clamp). Requiring
        // exact selection there misreads our own echo as an external
        // edit and pushes the stale caller buffer over an IME commit,
        // clearing the composing region a shortcut expansion replaces.
        val echoIndex = pendingEchoes.indexOfFirst { value.text == it.text }
        if (echoIndex >= 0) {
            // Consume this echo and any earlier ones SideEffect skipped.
            repeat(echoIndex + 1) { pendingEchoes.removeFirst() }
            return false
        }
        if (sameTextAndSelection(value, lastSent)) return false
        // Genuine external edit: the caller diverged from the field, so
        // outstanding echoes can no longer be trusted to arrive in order.
        pendingEchoes.clear()
        lastSent = value
        return true
    }

    /**
     * A field value observed from onValueChange. Returns true when it carries a
     * text or selection change the caller has not seen yet. Composition-only
     * changes and the echo of an external edit return false.
     */
    fun onFieldValue(next: TextFieldValue): Boolean {
        if (sameTextAndSelection(next, lastSent)) return false
        lastSent = next
        pendingEchoes.addLast(next)
        if (pendingEchoes.size > 64) pendingEchoes.removeFirst()
        return true
    }
}

/** How long typing must pause before the improve button appears. */
private const val IMPROVE_BUTTON_PAUSE_MS = 1_200L

private enum class ComposerSlot { LEADING, PERMISSION, FIELD, EXPAND, IMPROVE, VOICE, SEND }

/**
 * Places the composer's pieces either in one row (buttons beside the text) or, when
 * [stacked], with the text across the full width and the buttons in a row below it.
 * The children never change order, so switching keeps the text field's focus.
 */
@Composable
private fun ComposerInputLayout(
    stacked: Boolean,
    bottomAligned: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content, modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        fun slot(id: ComposerSlot) = measurables.firstOrNull { it.layoutId == id }
        val start = listOfNotNull(slot(ComposerSlot.LEADING), slot(ComposerSlot.PERMISSION)).map { it.measure(loose) }
        val end = listOfNotNull(slot(ComposerSlot.EXPAND), slot(ComposerSlot.IMPROVE), slot(ComposerSlot.VOICE), slot(ComposerSlot.SEND)).map { it.measure(loose) }
        val width = constraints.maxWidth
        val startWidth = start.sumOf { it.width }
        val endWidth = end.sumOf { it.width }
        val fieldWidth = if (stacked) width else (width - startWidth - endWidth).coerceAtLeast(0)
        val field = slot(ComposerSlot.FIELD)?.measure(loose.copy(minWidth = fieldWidth, maxWidth = fieldWidth))
        val buttonsHeight = (start + end).maxOfOrNull { it.height } ?: 0
        val fieldHeight = field?.height ?: 0
        val height = (if (stacked) fieldHeight + buttonsHeight else maxOf(fieldHeight, buttonsHeight))
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            if (stacked) {
                field?.place(0, 0)
                val rowTop = height - buttonsHeight
                var x = 0
                start.forEach { it.place(x, rowTop + (buttonsHeight - it.height) / 2); x += it.width }
                x = width - endWidth
                end.forEach { it.place(x, rowTop + (buttonsHeight - it.height) / 2); x += it.width }
            } else {
                fun y(h: Int) = if (bottomAligned) height - h else (height - h) / 2
                var x = 0
                start.forEach { it.place(x, y(it.height)); x += it.width }
                field?.let { it.place(x, y(it.height)); x += it.width }
                end.forEach { it.place(x, y(it.height)); x += it.width }
            }
        }
    }
}
