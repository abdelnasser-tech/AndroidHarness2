/*
 * Animated thinking orbs, adapted for AndroidHarness 2 from the thinking-orb
 * feature in AndroidHarness Remastered (Kyrope01/AndroidHarness-Remastered),
 * which vendors Kraft (https://github.com/burkido/kraft), Copyright (c) 2026
 * Burak Karaduman, MIT License, itself a port of Libraries.dev
 * (https://github.com/Jakubantalik/Libraries.dev), Copyright (c) 2026 Jakub
 * Antalik, MIT License. See app/src/main/assets/licenses/thinking-orbs.txt.
 */
package com.androidharness.app.ui.effects.orbs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.androidharness.app.data.ThinkingOrbStyle

/** Selected orb replaces classic glyphs in every live working state; Classic keeps them. */
internal fun thinkingOrbVisible(style: ThinkingOrbStyle, live: Boolean): Boolean =
    live && style != ThinkingOrbStyle.CLASSIC

/**
 * The animated thinking icon: a dotted 3D figure, depth-shaded and z-sorted
 * every frame, tinted with [color]. All orbs share one epoch, so identical
 * orbs stay in phase. Animation holds still while off screen, while the
 * window is stopped, or while [paused] is set (reduced motion).
 *
 * [description] is the accessibility label; `null` makes the orb decorative.
 */
@Composable
fun ThinkingOrb(
    style: ThinkingOrbStyle,
    modifier: Modifier = Modifier,
    displaySize: Dp = 22.dp,
    color: Color,
    paused: Boolean = false,
    description: String? = null,
) {
    if (style == ThinkingOrbStyle.CLASSIC) return
    var visible by remember { mutableStateOf(false) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val running = visible && !paused && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    var seconds by remember { mutableDoubleStateOf(OrbClock.latestSeconds) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var lastFrame = Long.MIN_VALUE
        var local = seconds
        while (true) {
            withFrameNanos { now ->
                val global = OrbClock.secondsAt(now)
                local = if (lastFrame == Long.MIN_VALUE) global
                    else local + (now - lastFrame) / 1e9
                lastFrame = now
                seconds = local
            }
        }
    }
    val detail = if (displaySize > 32.dp) 1.0 else 0.65
    Canvas(
        modifier
            .onVisibilityChanged(minFractionVisible = 0f) { visible = it }
            .size(displaySize)
            .semantics { if (description != null) contentDescription = description },
    ) {
        val frame = orbFrame(style, seconds, detail)
        val half = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        fun point(x: Double, y: Double) = Offset(
            center.x + (x * half * 0.92).toFloat(),
            center.y + (y * half * 0.92).toFloat(),
        )
        frame.lines.forEach { line ->
            drawLine(
                color = color.copy(alpha = line.alpha.toFloat().coerceIn(0f, 1f)),
                start = point(line.x1, line.y1),
                end = point(line.x2, line.y2),
                strokeWidth = (half * 0.045f).coerceAtLeast(1f),
                cap = StrokeCap.Round,
            )
        }
        frame.dots.forEach { dot ->
            // Depth ramp on the tint: far dots fade toward the background.
            val shade = 0.35f + 0.65f * ((dot.depth + 1) / 2).toFloat()
            drawCircle(
                color = color.copy(alpha = (dot.alpha * shade).toFloat().coerceIn(0f, 1f)),
                radius = (dot.radius * half).toFloat().coerceAtLeast(0.8f),
                center = point(dot.x, dot.y),
            )
        }
    }
}

/** Shared epoch so every orb on screen moves in phase. */
private object OrbClock {
    private var epochNanos = Long.MIN_VALUE
    var latestSeconds: Double = 0.0
        private set

    fun secondsAt(frameTimeNanos: Long): Double {
        if (epochNanos == Long.MIN_VALUE) epochNanos = frameTimeNanos
        latestSeconds = (frameTimeNanos - epochNanos) / 1e9
        return latestSeconds
    }
}
