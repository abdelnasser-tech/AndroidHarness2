package com.androidharness.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.androidharness.app.data.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class GranularColorsTest {
    @Test fun `argb hex parses rgb and argb and rejects junk`() {
        assertEquals(0xFFFF0000, parseArgbHex("#FF0000"))
        assertEquals(0x80FF0000, parseArgbHex("80ff0000"))
        assertEquals("#80FF0000", formatArgbHex(0x80FF0000))
        listOf("", "#12345", "#1234567", "#GGGGGG", "##FF0000").forEach { assertNull(parseArgbHex(it)) }
    }

    @Test fun `overrides apply over base scheme and unset roles keep base`() {
        val base = ThemePalette.BLUE.colorScheme(dark = true)
        val overrides = GranularColorOverrides()
            .with(GranularColorElement.BACKGROUND, 0xFF101010)
            .with(GranularColorElement.PRIMARY, 0x80FF0000)
            .with(GranularColorElement.BORDER, 0xFF00FF00)
        val scheme = base.withGranularColors(overrides)
        assertEquals(Color(0xFF101010), scheme.background)
        assertEquals(Color(0x80FF0000), scheme.primary)
        assertEquals(Color(0x80FF0000), scheme.surfaceTint)
        assertEquals(Color(0xFF00FF00), scheme.outline)
        assertEquals(base.surface, scheme.surface)
        assertEquals(base.onSurface, scheme.onSurface)
        assertEquals(base, base.withGranularColors(GranularColorOverrides()))
    }

    @Test fun `granular override wins over amoled surfaces`() {
        val amoled = ThemePalette.BLUE.colorScheme(dark = true).amoledSurfaces()
        val scheme = amoled.withGranularColors(
            GranularColorOverrides().with(GranularColorElement.BACKGROUND, 0xFF123456))
        assertEquals(Color(0xFF123456), scheme.background)
        assertEquals(Color.Black, scheme.surface)
    }

    @Test fun `chat and status extras resolve with defaults`() {
        val overrides = GranularColorOverrides()
            .with(GranularColorElement.USER_BUBBLE, 0xFF223344)
            .with(GranularColorElement.SUCCESS, 0xFF00AA00)
        val granular = GranularColors(overrides)
        assertEquals(Color(0xFF223344), granular.userBubble)
        assertNull(granular.assistantBubble)
        assertNull(granular.link)
        val status = StatusDark.withGranularColors(overrides)
        assertEquals(Color(0xFF00AA00), status.success)
        assertEquals(StatusDark.warning, status.warning)
    }

    @Test fun `export import round trips and rejects invalid`() {
        val overrides = GranularColorOverrides()
            .with(GranularColorElement.LINK, 0xFF3366FF)
            .with(GranularColorElement.CODE_BLOCK, 0xCC000000)
        assertEquals(overrides, GranularColorOverrides.importJson(overrides.exportJson()))
        assertEquals(overrides, GranularColorOverrides.importJson(
            """{"LINK":"#3366FF","CODE_BLOCK":"#CC000000","FUTURE_ELEMENT":"#FFFFFF"}"""))
        assertNull(GranularColorOverrides.importJson("not json"))
        assertNull(GranularColorOverrides.importJson("""{"LINK":"red"}"""))
        assertNull(GranularColorOverrides.importJson("""["LINK"]"""))
    }

    @Test fun `settings round trip and old settings default empty`() {
        val old = Json.decodeFromString<AppSettings>("{}")
        assertTrue(old.granularColors.values.isEmpty())
        val saved = old.copy(granularColors = GranularColorOverrides()
            .with(GranularColorElement.USER_BUBBLE, 0xFF101820))
        assertEquals(saved, Json.decodeFromString<AppSettings>(Json.encodeToString(saved)))
    }

    @Test fun `backup validation rejects unknown elements and bad values`() {
        SettingsBackupValidation.validate(SettingsBackupFile(settings = AppSettings(
            granularColors = GranularColorOverrides().with(GranularColorElement.PRIMARY, 0xFFFF0000))))
        listOf(
            GranularColorOverrides(mapOf("NOPE" to 0xFFFF0000)),
            GranularColorOverrides(mapOf("PRIMARY" to -1L)),
            GranularColorOverrides(mapOf("PRIMARY" to 0x1_0000_0000L)),
        ).forEach { bad ->
            try {
                SettingsBackupValidation.validate(SettingsBackupFile(settings = AppSettings(granularColors = bad)))
                fail("Invalid granular colors accepted")
            } catch (expected: SettingsBackupValidationException) {
                assertEquals(SettingsBackupProblem.APPEARANCE, expected.problem)
            }
        }
        // Sanitizing drops junk instead of failing, for DataStore decode.
        assertTrue(GranularColorOverrides(mapOf("NOPE" to 1L)).sanitized().values.isEmpty())
    }

    @Test fun `contrast ratio matches wcag anchors and composites alpha`() {
        assertEquals(21.0, contrastRatio(0xFF000000, 0xFFFFFFFF), 0.01)
        assertEquals(1.0, contrastRatio(0xFFFFFFFF, 0xFFFFFFFF), 0.01)
        assertTrue(contrastRatio(0xFF777777, 0xFFFFFFFF) < 4.5)
        assertTrue(contrastRatio(0xFF595959, 0xFFFFFFFF) >= 4.5)
        // Half-transparent black on white reads like mid gray, not black.
        val alpha = contrastRatio(0x80000000, 0xFFFFFFFF)
        assertTrue(alpha in 3.0..5.0)
    }

    @Test fun `presets are valid and every element has a default`() {
        granularColorPresets.forEach { (name, preset) ->
            assertTrue(name, preset.valid())
            assertTrue(name, preset.values.isNotEmpty())
        }
        val scheme = ThemePalette.BLUE.colorScheme(dark = false)
        GranularColorElement.entries.forEach { element ->
            assertNotNull(element.name, scheme.granularDefault(element, StatusLight))
        }
        assertEquals(44, GranularColorElement.entries.size)
        assertEquals(Color(0xFF101010).toArgb().toLong() and 0xFFFFFFFF, 0xFF101010)
    }

    @Test fun `reset element and reset all`() {
        val overrides = GranularColorOverrides()
            .with(GranularColorElement.PRIMARY, 0xFFFF0000)
            .with(GranularColorElement.LINK, 0xFF0000FF)
        assertNull(overrides.with(GranularColorElement.PRIMARY, null)[GranularColorElement.PRIMARY])
        assertTrue(GranularColorOverrides().values.isEmpty())
    }
}
