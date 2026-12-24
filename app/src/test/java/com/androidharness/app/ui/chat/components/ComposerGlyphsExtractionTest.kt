package com.androidharness.app.ui.chat.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the composer-glyph extraction slice: the ten pure
 * Canvas glyphs moved verbatim from MessageComposer.kt to
 * ComposerGlyphs.kt in the same package, in their original order,
 * with their original public signatures — so every call site,
 * including the LiveGlyph importers outside this package, resolves
 * unchanged. The donor keeps its glyph call sites and everything
 * below the seam (formatClipDuration, the Yandex-IME helpers). No
 * drawing, string, prompt, tool, schema, wire, settings, or
 * cache-prefix change may ride along with the extraction.
 */
class ComposerGlyphsExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/ui/chat/components/$name").readText()

    private val glyphs = listOf(
        "fun LiveGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp)",
        "fun SendGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 22.dp)",
        "fun StopGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 22.dp)",
        "fun MicGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 22.dp)",
        "fun PlusGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp)",
        "fun TrashGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp)",
        "fun UpGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp)",
        "fun BackGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 22.dp)",
        "fun LockGlyph(",
        "fun ImageGlyph(color: Color, modifier: Modifier = Modifier, size: Dp = 20.dp)",
    )

    @Test
    fun glyphsMovedVerbatimAndOrdered() {
        val moved = source("ComposerGlyphs.kt")
        assertTrue(moved.startsWith("package com.androidharness.app.ui.chat.components"))
        val order = glyphs.map { moved.indexOf(it) }
        assertTrue(order.all { it >= 0 })
        assertEquals(order.sorted(), order)
        // Drawing constants are the behavior: pin a sample from
        // across the block so a silent redraw cannot ride along.
        for (literal in listOf(
            "listOf(0.38f, 0.72f, 0.52f, 0.30f)",
            "val weight = w * 0.115f",
            "cornerRadius = CornerRadius(w * 0.16f)",
            "cubicTo(w * 0.24f, h * 0.74f, w * 0.76f, h * 0.74f, w * 0.76f, h * 0.48f)",
            "val lift = h * 0.10f * open.coerceIn(0f, 1f)",
            "drawCircle(color, w * 0.06f, Offset(w * 0.36f, h * 0.38f))",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }

    @Test
    fun donorKeepsCallSitesAndBelowSeamLogic() {
        val donor = source("MessageComposer.kt")
        for (glyph in glyphs) {
            assertFalse(glyph, donor.contains(glyph))
        }
        // Call sites unchanged.
        for (call in listOf(
            "StopGlyph(color = MaterialTheme.colorScheme.onPrimary)",
            "LiveGlyph(color = MaterialTheme.colorScheme.onPrimary)",
            "LockGlyph(color = glyphColor, size = 18.dp, open = 1f - progress)",
            "TrashGlyph(color = glyphColor) else MicGlyph(color = glyphColor)",
            "ImageGlyph(color = MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp)",
        )) {
            assertTrue(call, donor.contains(call))
        }
        // The stop line held: logic below the glyphs stayed put.
        assertTrue(donor.contains("private fun formatClipDuration(durationMs: Int): String"))
        assertTrue(donor.contains("internal fun isYandexIme(imeId: String?): Boolean"))
    }
}
