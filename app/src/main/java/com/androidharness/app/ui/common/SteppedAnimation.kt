package com.androidharness.app.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay

/**
 * A stepped replacement for rememberInfiniteTransition in ambient UI.
 * Updates at most every [stepMs] instead of voting the display to its
 * maximum refresh rate for a pulse, shimmer, or sweep. Inactive animations
 * are static and schedule no frames.
 */
@Composable
fun rememberSteppedFloat(
    active: Boolean = true,
    initialValue: Float,
    targetValue: Float,
    periodMs: Int,
    reverse: Boolean = false,
    stepMs: Long = 125L,
): State<Float> {
    val value = remember(initialValue) { mutableFloatStateOf(initialValue) }
    LaunchedEffect(active, initialValue, targetValue, periodMs, reverse, stepMs) {
        if (!active) {
            value.floatValue = initialValue
            return@LaunchedEffect
        }
        var elapsed = 0L
        while (true) {
            delay(stepMs)
            elapsed += stepMs
            val cycle = if (reverse) periodMs * 2L else periodMs.toLong()
            val phase = (elapsed % cycle).toFloat() / periodMs.toFloat()
            val fraction = if (reverse && phase > 1f) 2f - phase else phase
            value.floatValue = initialValue + (targetValue - initialValue) * fraction.coerceIn(0f, 1f)
        }
    }
    return value
}
