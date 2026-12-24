package com.androidharness.app.ui.common

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import com.androidharness.app.ui.theme.expressiveSpatialSpec
import com.androidharness.app.ui.theme.harnessGlassOverlay
import com.androidharness.app.ui.theme.LocalHarnessGlass
import com.androidharness.app.ui.theme.HarnessGlassMode
import androidx.compose.ui.graphics.Color

/** Native anchored menus retain edge avoidance, scrolling, keyboard focus and back dismissal. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ExpressiveDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 8.dp),
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val maxWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() - 32.dp }
        .coerceAtLeast(48.dp).coerceAtMost(360.dp)
    val glass = LocalHarnessGlass.current.mode != HarnessGlassMode.OFF
    MaterialTheme(motionScheme = MotionScheme.expressive()) {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier.widthIn(min = 208.dp.coerceAtMost(maxWidth), max = maxWidth)
                .then(if (glass) Modifier.harnessGlassOverlay(RoundedCornerShape(28.dp)) else Modifier),
            offset = offset,
            scrollState = scrollState,
            properties = properties,
            shape = RoundedCornerShape(if (glass) 28.dp else 24.dp),
            containerColor = if (glass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 0.dp,
            shadowElevation = 6.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)),
            content = content,
        )
    }
}

@Composable
internal fun ExpressiveDropdownMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
) {
    val interactions = remember { MutableInteractionSource() }
    DropdownMenuItem(
        text = text, onClick = onClick,
        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            .expressivePressFeedback(interactions).clip(RoundedCornerShape(16.dp)).then(modifier),
        leadingIcon = leadingIcon, trailingIcon = trailingIcon, enabled = enabled,
        contentPadding = contentPadding, interactionSource = interactions,
    )
}

/**
 * Press scale for one axis when the shrink should move each edge by a
 * fixed inset instead of a fixed percentage: a 1.5% scale moves the
 * edges of a 2000dp-tall bubble ~15dp (a visible jump) but a 40dp
 * bubble's edges ~0.3dp (nothing). Fixed inset reads the same at any
 * size; [minScale] caps the percentage on small surfaces so they do
 * not over-shrink either.
 */
internal fun pressScaleForEdgeInset(sizePx: Int, insetPx: Float, minScale: Float = .99f): Float {
    if (sizePx <= 0 || insetPx <= 0f) return 1f
    return (1f - 2f * insetPx / sizePx).coerceIn(minScale, 1f)
}

/**
 * Paint-only feedback keeps the hit target and neighboring rows stationary.
 * Default is the expressive 1.5% shrink (menus, sidebar rows: small,
 * uniform surfaces). Pass [fixedEdgeInset] for message bubbles and
 * gallery tiles, whose heights vary by orders of magnitude: each edge
 * then moves by that inset (capped at 1% per axis), so a long bubble
 * and a short one shrink by the same subtle amount instead of the
 * long one jumping.
 */
@Composable
internal fun Modifier.expressivePressFeedback(
    interactions: MutableInteractionSource,
    fixedEdgeInset: Dp? = null,
): Modifier {
    val pressed by interactions.collectIsPressedAsState()
    val progress by animateFloatAsState(
        if (pressed) 1f else 0f, expressiveSpatialSpec(), label = "pressScale",
    )
    var size by remember { mutableStateOf(IntSize.Zero) }
    val insetPx = fixedEdgeInset?.let { with(LocalDensity.current) { it.toPx() } }
    val targetX = if (insetPx == null) .985f else pressScaleForEdgeInset(size.width, insetPx)
    val targetY = if (insetPx == null) .985f else pressScaleForEdgeInset(size.height, insetPx)
    return onSizeChanged { size = it }.graphicsLayer {
        scaleX = 1f - (1f - targetX) * progress
        scaleY = 1f - (1f - targetY) * progress
    }
}
