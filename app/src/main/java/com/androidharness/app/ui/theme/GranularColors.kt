package com.androidharness.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.androidharness.app.data.GranularColorElement
import com.androidharness.app.data.GranularColorOverrides

/**
 * Resolved granular overrides for elements Material has no role for (chat
 * bubbles, code, links). Null means "use the scheme default at the call site",
 * so untouched installs render exactly as before.
 */
class GranularColors(private val overrides: GranularColorOverrides) {
    fun get(element: GranularColorElement): Color? = overrides[element]?.let { Color(it) }
    fun get(element: GranularColorElement, default: Color): Color = get(element) ?: default
    val userBubble: Color? get() = get(GranularColorElement.USER_BUBBLE)
    val userBubbleText: Color? get() = get(GranularColorElement.USER_BUBBLE_TEXT)
    val assistantBubble: Color? get() = get(GranularColorElement.ASSISTANT_BUBBLE)
    val assistantText: Color? get() = get(GranularColorElement.ASSISTANT_TEXT)
    val codeBlock: Color? get() = get(GranularColorElement.CODE_BLOCK)
    val codeText: Color? get() = get(GranularColorElement.CODE_TEXT)
    val inlineCode: Color? get() = get(GranularColorElement.INLINE_CODE)
    val link: Color? get() = get(GranularColorElement.LINK)
}

val LocalGranularColors = staticCompositionLocalOf { GranularColors(GranularColorOverrides()) }

/** Current scheme value for an element, for editor defaults and contrast checks. */
internal fun ColorScheme.granularDefault(element: GranularColorElement, status: StatusColors): Color =
    when (element) {
        GranularColorElement.BACKGROUND -> background
        GranularColorElement.ON_BACKGROUND -> onBackground
        GranularColorElement.SURFACE -> surface
        GranularColorElement.ON_SURFACE -> onSurface
        GranularColorElement.SURFACE_VARIANT -> surfaceVariant
        GranularColorElement.ON_SURFACE_VARIANT -> onSurfaceVariant
        GranularColorElement.CARD_LOWEST -> surfaceContainerLowest
        GranularColorElement.CARD -> surfaceContainerLow
        GranularColorElement.CARD_CONTAINER -> surfaceContainer
        GranularColorElement.CARD_HIGH -> surfaceContainerHigh
        GranularColorElement.CARD_HIGHEST -> surfaceContainerHighest
        GranularColorElement.SURFACE_BRIGHT -> surfaceBright
        GranularColorElement.SURFACE_DIM -> surfaceDim
        GranularColorElement.PRIMARY -> primary
        GranularColorElement.ON_PRIMARY -> onPrimary
        GranularColorElement.PRIMARY_CONTAINER -> primaryContainer
        GranularColorElement.ON_PRIMARY_CONTAINER -> onPrimaryContainer
        GranularColorElement.SECONDARY -> secondary
        GranularColorElement.ON_SECONDARY -> onSecondary
        GranularColorElement.SECONDARY_CONTAINER -> secondaryContainer
        GranularColorElement.ON_SECONDARY_CONTAINER -> onSecondaryContainer
        GranularColorElement.TERTIARY -> tertiary
        GranularColorElement.ON_TERTIARY -> onTertiary
        GranularColorElement.TERTIARY_CONTAINER -> tertiaryContainer
        GranularColorElement.ON_TERTIARY_CONTAINER -> onTertiaryContainer
        GranularColorElement.BORDER -> outline
        GranularColorElement.BORDER_VARIANT -> outlineVariant
        GranularColorElement.ERROR -> error
        GranularColorElement.ON_ERROR -> onError
        GranularColorElement.ERROR_CONTAINER -> errorContainer
        GranularColorElement.ON_ERROR_CONTAINER -> onErrorContainer
        GranularColorElement.SUCCESS -> status.success
        GranularColorElement.WARNING -> status.warning
        GranularColorElement.USER_BUBBLE -> surfaceContainerHigh
        GranularColorElement.USER_BUBBLE_TEXT -> onSurface
        GranularColorElement.ASSISTANT_BUBBLE -> background
        GranularColorElement.ASSISTANT_TEXT -> onSurface
        GranularColorElement.CODE_BLOCK -> surfaceContainerLowest
        GranularColorElement.CODE_TEXT -> onSurface
        GranularColorElement.INLINE_CODE -> surfaceContainerHigh
        GranularColorElement.LINK -> primary
        GranularColorElement.INVERSE_SURFACE -> inverseSurface
        GranularColorElement.INVERSE_ON_SURFACE -> inverseOnSurface
        GranularColorElement.INVERSE_PRIMARY -> inversePrimary
        GranularColorElement.SCRIM -> scrim
    }

/**
 * Applies overrides over the resolved base scheme. Called after dynamic color,
 * custom/canvas palettes and AMOLED surfaces, so an explicit user color always
 * wins. Chat/code/link elements have no scheme role and ride
 * [LocalGranularColors] instead; success/warning override [StatusColors].
 */
internal fun ColorScheme.withGranularColors(overrides: GranularColorOverrides): ColorScheme {
    if (overrides.values.isEmpty()) return this
    fun c(element: GranularColorElement, default: Color): Color =
        overrides[element]?.let { Color(it) } ?: default
    return copy(
        background = c(GranularColorElement.BACKGROUND, background),
        onBackground = c(GranularColorElement.ON_BACKGROUND, onBackground),
        surface = c(GranularColorElement.SURFACE, surface),
        onSurface = c(GranularColorElement.ON_SURFACE, onSurface),
        surfaceVariant = c(GranularColorElement.SURFACE_VARIANT, surfaceVariant),
        onSurfaceVariant = c(GranularColorElement.ON_SURFACE_VARIANT, onSurfaceVariant),
        surfaceContainerLowest = c(GranularColorElement.CARD_LOWEST, surfaceContainerLowest),
        surfaceContainerLow = c(GranularColorElement.CARD, surfaceContainerLow),
        surfaceContainer = c(GranularColorElement.CARD_CONTAINER, surfaceContainer),
        surfaceContainerHigh = c(GranularColorElement.CARD_HIGH, surfaceContainerHigh),
        surfaceContainerHighest = c(GranularColorElement.CARD_HIGHEST, surfaceContainerHighest),
        surfaceBright = c(GranularColorElement.SURFACE_BRIGHT, surfaceBright),
        surfaceDim = c(GranularColorElement.SURFACE_DIM, surfaceDim),
        primary = c(GranularColorElement.PRIMARY, primary),
        onPrimary = c(GranularColorElement.ON_PRIMARY, onPrimary),
        primaryContainer = c(GranularColorElement.PRIMARY_CONTAINER, primaryContainer),
        onPrimaryContainer = c(GranularColorElement.ON_PRIMARY_CONTAINER, onPrimaryContainer),
        secondary = c(GranularColorElement.SECONDARY, secondary),
        onSecondary = c(GranularColorElement.ON_SECONDARY, onSecondary),
        secondaryContainer = c(GranularColorElement.SECONDARY_CONTAINER, secondaryContainer),
        onSecondaryContainer = c(GranularColorElement.ON_SECONDARY_CONTAINER, onSecondaryContainer),
        tertiary = c(GranularColorElement.TERTIARY, tertiary),
        onTertiary = c(GranularColorElement.ON_TERTIARY, onTertiary),
        tertiaryContainer = c(GranularColorElement.TERTIARY_CONTAINER, tertiaryContainer),
        onTertiaryContainer = c(GranularColorElement.ON_TERTIARY_CONTAINER, onTertiaryContainer),
        outline = c(GranularColorElement.BORDER, outline),
        outlineVariant = c(GranularColorElement.BORDER_VARIANT, outlineVariant),
        error = c(GranularColorElement.ERROR, error),
        onError = c(GranularColorElement.ON_ERROR, onError),
        errorContainer = c(GranularColorElement.ERROR_CONTAINER, errorContainer),
        onErrorContainer = c(GranularColorElement.ON_ERROR_CONTAINER, onErrorContainer),
        inverseSurface = c(GranularColorElement.INVERSE_SURFACE, inverseSurface),
        inverseOnSurface = c(GranularColorElement.INVERSE_ON_SURFACE, inverseOnSurface),
        inversePrimary = c(GranularColorElement.INVERSE_PRIMARY, inversePrimary),
        scrim = c(GranularColorElement.SCRIM, scrim),
        surfaceTint = c(GranularColorElement.PRIMARY, surfaceTint),
    )
}

internal fun StatusColors.withGranularColors(overrides: GranularColorOverrides): StatusColors =
    StatusColors(
        success = overrides[GranularColorElement.SUCCESS]?.let { Color(it) } ?: success,
        warning = overrides[GranularColorElement.WARNING]?.let { Color(it) } ?: warning,
    )
