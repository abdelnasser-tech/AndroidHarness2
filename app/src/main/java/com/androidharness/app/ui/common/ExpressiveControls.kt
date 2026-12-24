package com.androidharness.app.ui.common

import com.androidharness.app.R
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.androidharness.app.ui.theme.harnessGlass
import com.androidharness.app.ui.theme.harnessGlassChrome
import com.androidharness.app.ui.theme.LocalHarnessGlass
import com.androidharness.app.ui.theme.HarnessGlassMode
import com.androidharness.app.ui.theme.expressiveSpatialSpec
import androidx.compose.ui.graphics.Color

/**
 * Hit size for a painted composer action: at least the 48dp accessibility
 * minimum, never smaller than the painted face itself (desktop paints 52dp).
 */
internal fun composerHitSizeDp(visualSizeDp: Int): Int = maxOf(48, visualSizeDp)

/** How far the hit box overflows the painted face on each side, in dp. */
internal fun composerHitOverflowDp(visualSizeDp: Int): Int =
    (composerHitSizeDp(visualSizeDp) - visualSizeDp) / 2

/**
 * Minimum height of the composer text field. The field's touch target is
 * its own bounds, so unlike the actions it cannot overflow a smaller
 * painted face: 48dp is the floor everywhere, and the roomy desktop
 * layout (not the compact desktop-input one) keeps its taller 72dp.
 */
internal fun composerFieldMinHeightDp(desktopLarge: Boolean): Int =
    if (desktopLarge) 72 else 48

/**
 * Layout width reserved for the expand control. Its 36dp face carries a
 * centred 48dp hit box, so the slot itself must be 48dp wide: in the old
 * 40dp slot the hit box overflowed 4dp into each neighbour and the
 * improve/voice control beside it (a later sibling) won that strip,
 * leaving expand only ~44dp of exclusive width.
 */
internal fun composerExpandSlotWidthDp(): Int = 48

/**
 * Native press morphing inside the caller's existing bounds and touch target.
 *
 * With [visualSize] set, the painted face keeps that size and the layout
 * stays pinned to it, but the clickable/semantics node is a centred
 * [hitSize] box overflowing the face (the queue-badge pattern): a 44dp
 * composer action gets a 48dp target without growing its row or repainting
 * larger. Callers pass semantics/test tags in [modifier], which lands on the
 * hit node; they must not also size it. Without [visualSize] (or when the
 * face already meets the hit size) this is the plain Material button.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ExpressiveIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = CircleShape,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(),
    glassChrome: Boolean = false,
    preserveFill: Boolean = false,
    glassDecoration: Boolean = true,
    visualSize: Dp? = null,
    hitSize: Dp = 48.dp,
    content: @Composable () -> Unit,
) {
    val mode = LocalHarnessGlass.current.mode
    val glass = glassDecoration && mode != HarnessGlassMode.OFF && (colors.containerColor.alpha > 0f || mode == HarnessGlassMode.LIQUID)
    if (visualSize == null || hitSize <= visualSize) {
        MaterialTheme(motionScheme = MotionScheme.expressive()) {
            IconButton(
                onClick = onClick,
                shapes = IconButtonDefaults.shapes(shape = shape, pressedShape = RoundedCornerShape(12.dp)),
                modifier = if (visualSize != null) Modifier.size(visualSize).then(modifier) else modifier,
                enabled = enabled,
                colors = if (glass) colors.copy(containerColor = Color.Transparent, disabledContainerColor = Color.Transparent) else colors,
            ) {
                if (glass) {
                    val tint = if (enabled) colors.containerColor else colors.disabledContainerColor
                    val material = if (glassChrome) Modifier.harnessGlassChrome(tint, shape) else Modifier.harnessGlass(tint, shape)
                    Box(Modifier.size(40.dp).then(material).then(if (preserveFill)
                        Modifier.background(tint.copy(alpha = if (enabled) .88f else .6f), shape) else Modifier),
                        contentAlignment = Alignment.Center, content = { content() })
                } else content()
            }
        }
        return
    }
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val density = LocalDensity.current
    val baseRadius = if (shape is RoundedCornerShape) {
        with(density) {
            val px = visualSize.toPx()
            shape.topStart.toPx(Size(px, px), density).toDp()
        }.coerceAtMost(visualSize / 2)
    } else visualSize / 2
    val radius by animateDpAsState(
        if (pressed && enabled) 12.dp.coerceAtMost(visualSize / 2) else baseRadius,
        expressiveSpatialSpec(), label = "composerActionCorner",
    )
    val scale by animateFloatAsState(
        if (pressed && enabled) .94f else 1f,
        expressiveSpatialSpec(), label = "composerActionScale",
    )
    val faceShape = RoundedCornerShape(radius)
    val container = if (enabled) colors.containerColor else colors.disabledContainerColor
    val contentColor = if (enabled) colors.contentColor else colors.disabledContentColor
    // Pinned to the painted size so the overflowing hit box cannot grow
    // the composer row; requiredSize keeps it from being coerced back.
    Box(Modifier.size(visualSize), contentAlignment = Alignment.Center) {
        Box(
            Modifier.align(Alignment.Center)
                .requiredSize(hitSize)
                .then(modifier)
                .clickable(
                    interactionSource = interactions,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            val face = if (glass) 40.dp else visualSize
            val material = if (!glass) Modifier
                else if (glassChrome) Modifier.harnessGlassChrome(container, faceShape)
                else Modifier.harnessGlass(container, faceShape)
            Box(
                Modifier.size(face)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .then(material)
                    .clip(faceShape)
                    .background(
                        if (glass) {
                            if (preserveFill) container.copy(alpha = if (enabled) .88f else .6f)
                            else Color.Transparent
                        } else container,
                        faceShape,
                    )
                    .then(
                        if (focused && enabled) Modifier.border(2.dp, contentColor, faceShape)
                        else Modifier
                    )
                    // Ripple paints on the face, not the square hit box.
                    .indication(interactions, ripple(color = contentColor)),
                contentAlignment = Alignment.Center,
            ) {
                CompositionLocalProvider(LocalContentColor provides contentColor) { content() }
            }
        }
    }
}

/** Avoid flashing for instant refreshes; long waits keep a progress indicator in the same slot. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CatalogLoadingIndicator(modifier: Modifier = Modifier) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    var phase by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        delay(200)
        phase = 1
        delay(4_800)
        phase = 2
    }
    Box(modifier.semantics { contentDescription = uiContext.getString(R.string.ui_refreshing_models) }, contentAlignment = Alignment.Center) {
        when (phase) {
            1 -> LoadingIndicator(Modifier.fillMaxSize())
            2 -> CircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 2.dp)
        }
    }
}
