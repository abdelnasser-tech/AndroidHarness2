package com.androidharness.app.data

import kotlinx.serialization.Serializable

/**
 * Per-element color overrides ("granular colors") layered on top of whichever
 * base scheme is active: wallpaper dynamic color, a preset palette, a custom
 * seed palette, Harness Canvas colors, or AMOLED surfaces. An override always
 * wins over the base scheme for that one element, so the user can keep dynamic
 * color everywhere except, say, the user bubble and the code block.
 *
 * Values are ARGB longs (alpha included, 0x00000000..0xFFFFFFFF). Keys are
 * [GranularColorElement] names; unknown keys are dropped on decode/import so a
 * newer export never breaks an older build.
 */
enum class GranularColorElement(val label: String, val group: String) {
    BACKGROUND("Background", "Surfaces"),
    ON_BACKGROUND("Background text", "Surfaces"),
    SURFACE("Surface", "Surfaces"),
    ON_SURFACE("Text", "Surfaces"),
    SURFACE_VARIANT("Surface variant", "Surfaces"),
    ON_SURFACE_VARIANT("Muted text", "Surfaces"),
    CARD_LOWEST("Card (lowest)", "Surfaces"),
    CARD("Card", "Surfaces"),
    CARD_CONTAINER("Card container", "Surfaces"),
    CARD_HIGH("Card (high)", "Surfaces"),
    CARD_HIGHEST("Card (highest)", "Surfaces"),
    SURFACE_BRIGHT("Surface bright", "Surfaces"),
    SURFACE_DIM("Surface dim", "Surfaces"),
    PRIMARY("Primary", "Accents"),
    ON_PRIMARY("On primary", "Accents"),
    PRIMARY_CONTAINER("Primary container", "Accents"),
    ON_PRIMARY_CONTAINER("On primary container", "Accents"),
    SECONDARY("Secondary", "Accents"),
    ON_SECONDARY("On secondary", "Accents"),
    SECONDARY_CONTAINER("Secondary container", "Accents"),
    ON_SECONDARY_CONTAINER("On secondary container", "Accents"),
    TERTIARY("Accent (tertiary)", "Accents"),
    ON_TERTIARY("On accent", "Accents"),
    TERTIARY_CONTAINER("Accent container", "Accents"),
    ON_TERTIARY_CONTAINER("On accent container", "Accents"),
    BORDER("Border", "Borders"),
    BORDER_VARIANT("Border variant", "Borders"),
    ERROR("Error", "Status"),
    ON_ERROR("On error", "Status"),
    ERROR_CONTAINER("Error container", "Status"),
    ON_ERROR_CONTAINER("On error container", "Status"),
    SUCCESS("Success", "Status"),
    WARNING("Warning", "Status"),
    USER_BUBBLE("User bubble", "Chat"),
    USER_BUBBLE_TEXT("User bubble text", "Chat"),
    ASSISTANT_BUBBLE("Assistant bubble", "Chat"),
    ASSISTANT_TEXT("Assistant text", "Chat"),
    CODE_BLOCK("Code block", "Chat"),
    CODE_TEXT("Code text", "Chat"),
    INLINE_CODE("Inline code", "Chat"),
    LINK("Link", "Chat"),
    INVERSE_SURFACE("Inverse surface", "Other"),
    INVERSE_ON_SURFACE("Inverse text", "Other"),
    INVERSE_PRIMARY("Inverse primary", "Other"),
    SCRIM("Scrim", "Other"),
    ;

    /** Element this one is usually read against, for contrast warnings. */
    val contrastAgainst: GranularColorElement?
        get() = when (this) {
            ON_BACKGROUND -> BACKGROUND
            ON_SURFACE, ON_SURFACE_VARIANT -> SURFACE
            ON_PRIMARY -> PRIMARY
            ON_PRIMARY_CONTAINER -> PRIMARY_CONTAINER
            ON_SECONDARY -> SECONDARY
            ON_SECONDARY_CONTAINER -> SECONDARY_CONTAINER
            ON_TERTIARY -> TERTIARY
            ON_TERTIARY_CONTAINER -> TERTIARY_CONTAINER
            ON_ERROR -> ERROR
            ON_ERROR_CONTAINER -> ERROR_CONTAINER
            USER_BUBBLE_TEXT -> USER_BUBBLE
            ASSISTANT_TEXT -> ASSISTANT_BUBBLE
            CODE_TEXT -> CODE_BLOCK
            LINK, SUCCESS, WARNING, ERROR -> BACKGROUND
            INVERSE_ON_SURFACE -> INVERSE_SURFACE
            else -> null
        }
}

@Serializable
data class GranularColorOverrides(
    val values: Map<String, Long> = emptyMap(),
) {
    operator fun get(element: GranularColorElement): Long? = values[element.name]

    fun with(element: GranularColorElement, argb: Long?): GranularColorOverrides =
        if (argb == null) copy(values = values - element.name)
        else copy(values = values + (element.name to (argb and 0xFFFFFFFF)))

    fun valid(): Boolean = values.size <= GranularColorElement.entries.size &&
        values.all { (key, value) ->
            GranularColorElement.entries.any { it.name == key } && value in 0..0xFFFFFFFF
        }

    /** Drops unknown keys and out-of-range values instead of failing decode. */
    fun sanitized(): GranularColorOverrides = copy(values = values.filter { (key, value) ->
        GranularColorElement.entries.any { it.name == key } && value in 0..0xFFFFFFFF
    })

    /** Pretty JSON: element name to #AARRGGBB, sorted, stable for sharing. */
    fun exportJson(): String = buildString {
        append("{\n")
        val entries = sanitized().values.entries.sortedBy { it.key }
        entries.forEachIndexed { index, (key, value) ->
            append("  \"$key\": \"${formatArgbHex(value)}\"")
            if (index < entries.lastIndex) append(',')
            append('\n')
        }
        append('}')
    }

    companion object {
        /**
         * Parses [exportJson] output (also accepts #RRGGBB). Returns null on
         * malformed JSON, a non-object root, or any invalid color value.
         * Unknown element names are ignored for forward compatibility.
         */
        fun importJson(text: String): GranularColorOverrides? {
            val decoded = runCatching {
                kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(text.trim())
            }.getOrNull() ?: return null
            if (decoded.size > 128) return null
            val values = mutableMapOf<String, Long>()
            for ((key, raw) in decoded) {
                val element = GranularColorElement.entries.firstOrNull { it.name == key } ?: continue
                values[element.name] = parseArgbHex(raw) ?: return null
            }
            return GranularColorOverrides(values)
        }
    }
}

/** Parses #RRGGBB (alpha FF implied) or #AARRGGBB, with or without '#'. */
internal fun parseArgbHex(value: String): Long? {
    val hex = value.trim().removePrefix("#")
    if (hex.length != 6 && hex.length != 8) return null
    if (!hex.all { it in "0123456789abcdefABCDEF" }) return null
    val parsed = hex.toLongOrNull(16) ?: return null
    return if (hex.length == 6) parsed or 0xFF000000 else parsed
}

internal fun formatArgbHex(argb: Long): String = "#%08X".format(argb and 0xFFFFFFFF)

/** WCAG contrast ratio between two opaque ARGB colors, 1.0..21.0. Alpha is composited over [against]. */
internal fun contrastRatio(foreground: Long, background: Long): Double {
    fun luminance(argb: Long): Double {
        fun channel(shift: Int): Double {
            val c = ((argb shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
    fun composite(fg: Long, bg: Long): Long {
        val alpha = ((fg shr 24) and 0xFF) / 255.0
        fun mix(shift: Int): Long {
            val f = (fg shr shift) and 0xFF
            val b = (bg shr shift) and 0xFF
            return Math.round(f * alpha + b * (1 - alpha))
        }
        return (0xFFL shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }
    val fg = luminance(composite(foreground, background))
    val bg = luminance(background or 0xFF000000)
    return (maxOf(fg, bg) + 0.05) / (minOf(fg, bg) + 0.05)
}

/** Built-in full looks. Applying one replaces all current overrides. */
internal val granularColorPresets: List<Pair<String, GranularColorOverrides>> = listOf(
    "Midnight" to GranularColorOverrides(mapOf(
        "BACKGROUND" to 0xFF070B14, "SURFACE" to 0xFF0B1220, "ON_SURFACE" to 0xFFE6EDF7,
        "ON_SURFACE_VARIANT" to 0xFF93A4BC, "CARD" to 0xFF101A2E, "CARD_CONTAINER" to 0xFF14213A,
        "CARD_HIGH" to 0xFF1A2A47, "PRIMARY" to 0xFF6EA8FE, "ON_PRIMARY" to 0xFF06182E,
        "USER_BUBBLE" to 0xFF1D3A66, "USER_BUBBLE_TEXT" to 0xFFEAF2FF,
        "CODE_BLOCK" to 0xFF05080F, "CODE_TEXT" to 0xFFD6E4F5, "LINK" to 0xFF8AB8FF,
        "BORDER_VARIANT" to 0xFF22314D,
    )),
    "Paper" to GranularColorOverrides(mapOf(
        "BACKGROUND" to 0xFFF7F2E7, "SURFACE" to 0xFFFCF8EF, "ON_SURFACE" to 0xFF2B2620,
        "ON_SURFACE_VARIANT" to 0xFF6E6455, "CARD" to 0xFFF1E9D8, "CARD_CONTAINER" to 0xFFEADFC9,
        "PRIMARY" to 0xFF8A5A2B, "ON_PRIMARY" to 0xFFFFFFFF,
        "USER_BUBBLE" to 0xFFE8DCC2, "USER_BUBBLE_TEXT" to 0xFF2B2620,
        "CODE_BLOCK" to 0xFF2B2620, "CODE_TEXT" to 0xFFF3EAD8, "LINK" to 0xFF7A4A1F,
        "BORDER_VARIANT" to 0xFFD8CBB2,
    )),
    "Forest" to GranularColorOverrides(mapOf(
        "BACKGROUND" to 0xFF0A140E, "SURFACE" to 0xFF0F1D14, "ON_SURFACE" to 0xFFE2F0E4,
        "ON_SURFACE_VARIANT" to 0xFF9DB8A4, "CARD" to 0xFF15271B, "CARD_CONTAINER" to 0xFF1B3323,
        "PRIMARY" to 0xFF7FD08C, "ON_PRIMARY" to 0xFF0A2412,
        "USER_BUBBLE" to 0xFF1E4630, "USER_BUBBLE_TEXT" to 0xFFEAF7EC,
        "CODE_BLOCK" to 0xFF060D08, "CODE_TEXT" to 0xFFCFE8D2, "LINK" to 0xFF9ADBA8,
        "SUCCESS" to 0xFF7FD08C, "BORDER_VARIANT" to 0xFF26402F,
    )),
    "Sunset" to GranularColorOverrides(mapOf(
        "BACKGROUND" to 0xFF1C0F14, "SURFACE" to 0xFF28141C, "ON_SURFACE" to 0xFFFBE9E2,
        "ON_SURFACE_VARIANT" to 0xFFC9A294, "CARD" to 0xFF331A24, "CARD_CONTAINER" to 0xFF40202E,
        "PRIMARY" to 0xFFFF9E6E, "ON_PRIMARY" to 0xFF3A1503, "TERTIARY" to 0xFFFF6E9E,
        "USER_BUBBLE" to 0xFF5A2438, "USER_BUBBLE_TEXT" to 0xFFFFEDE6,
        "CODE_BLOCK" to 0xFF14080D, "CODE_TEXT" to 0xFFF5D9CE, "LINK" to 0xFFFFB08A,
        "BORDER_VARIANT" to 0xFF4A2A38,
    )),
    "Mono" to GranularColorOverrides(mapOf(
        "BACKGROUND" to 0xFF000000, "SURFACE" to 0xFF0A0A0A, "ON_SURFACE" to 0xFFFFFFFF,
        "ON_SURFACE_VARIANT" to 0xFFAAAAAA, "CARD" to 0xFF141414, "CARD_CONTAINER" to 0xFF1C1C1C,
        "CARD_HIGH" to 0xFF262626, "PRIMARY" to 0xFFFFFFFF, "ON_PRIMARY" to 0xFF000000,
        "USER_BUBBLE" to 0xFF2A2A2A, "USER_BUBBLE_TEXT" to 0xFFFFFFFF,
        "CODE_BLOCK" to 0xFF000000, "CODE_TEXT" to 0xFFE8E8E8, "LINK" to 0xFFFFFFFF,
        "BORDER" to 0xFF555555, "BORDER_VARIANT" to 0xFF333333,
    )),
)
