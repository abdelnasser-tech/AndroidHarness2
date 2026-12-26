package com.androidharness.app.data

import com.androidharness.app.agent.CacheKeepalivePolicy
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 4.1-104 keepalive interval settings pins.
 *
 * The preferences read/write mapping has no pure seam to call from a
 * unit test (private Keys, inline map over the DataStore flow, a
 * Context-bound repository), so the stored-value behavior is pinned
 * by source in the existing source-pin style, while the model
 * default and the policy treatment are asserted behaviorally.
 *
 * Semantics being pinned:
 * - Default and every fallback are 15m (was 25m default / 10m
 *   fallback before 4.1-104); 10m is no longer a valid stored value.
 * - A stored legacy 25m (the old default) reads as 15m until the
 *   user explicitly writes an interval; the setter and portable
 *   restore set the migration flag, so an explicit 25m then sticks
 *   in settings exactly as picked.
 * - Sticking in settings is not a spacing promise: policy treats
 *   any configured value under 30m (including an explicit 25m) as
 *   auto/dense, i.e. 15m through the dense phase. Only 30/45/60m
 *   are sparse opt-outs kept exact.
 * - 15m is the settings/start/dense floor: settings options start
 *   at 15m, the selected-option clamp is maxOf(value, 15), and no
 *   configured value starts tighter than 15m. (Post-dense,
 *   evidence-capped probe spacing is policy's separate concern and
 *   is not pinned here.)
 */
class SettingsRepositoryKeepaliveTest {
    // Whitespace-normalized so pins survive reformatting but not
    // behavior changes. Paths mirror SettingsScrollFadeTest: unit
    // tests run with the app module as working directory.
    private fun source(path: String): String =
        File("src/main/java/com/androidharness/app/$path").readText()
            .replace(Regex("\\s+"), " ")

    private val repository get() = source("data/SettingsRepository.kt")
    private val screen get() = source("ui/settings/SettingsScreen.kt")

    @Test fun defaultIntervalIs15() {
        assertEquals(15, AppSettings().cacheKeepaliveIntervalMinutes)
        // A backup/settings payload predating the field also lands
        // on 15, not the old 25.
        assertEquals(
            15,
            Json.decodeFromString(AppSettings.serializer(), "{}")
                .cacheKeepaliveIntervalMinutes,
        )
        assertTrue(repository.contains("val cacheKeepaliveIntervalMinutes: Int = 15"))
        assertFalse(repository.contains("val cacheKeepaliveIntervalMinutes: Int = 25"))
    }

    @Test fun storedLegacy25ReadsAs15UntilExplicitWrite() {
        // Migration flag key exists and gates only the 25 rewrite:
        // stored 25 + flag unset -> 15; flag set -> stored value.
        assertTrue(
            repository.contains(
                "booleanPreferencesKey(\"cache_keepalive_interval_15m_migrated\")",
            ),
        )
        assertTrue(
            repository.contains(
                "cacheKeepaliveIntervalMinutes = " +
                    "prefs[Keys.CACHE_KEEPALIVE_INTERVAL] " +
                    "?.takeIf { it in setOf(15, 25, 30, 45, 60) } " +
                    "?.let { if (it == 25 && " +
                    "prefs[Keys.CACHE_KEEPALIVE_INTERVAL_15M_MIGRATED] != true) " +
                    "15 else it } ?: 15",
            ),
        )
    }

    @Test fun explicit25SticksInSettings() {
        // 25 stays a representable, valid stored value...
        assertEquals(25, AppSettings(cacheKeepaliveIntervalMinutes = 25)
            .cacheKeepaliveIntervalMinutes)
        // ...and every explicit write path sets the migration flag
        // in the same edit, so the read-side rewrite above can no
        // longer turn a deliberately picked 25 back into 15.
        assertTrue(
            repository.contains(
                "suspend fun setCacheKeepaliveIntervalMinutes(minutes: Int) { " +
                    "val value = minutes.takeIf { it in setOf(15, 25, 30, 45, 60) } ?: 15 " +
                    "context.settingsStore.edit { " +
                    "it[Keys.CACHE_KEEPALIVE_INTERVAL] = value " +
                    "it[Keys.CACHE_KEEPALIVE_INTERVAL_15M_MIGRATED] = true } }",
            ),
        )
        // Portable restore is an explicit write too.
        assertTrue(
            repository.contains(
                "p[Keys.CACHE_KEEPALIVE_INTERVAL] = s.cacheKeepaliveIntervalMinutes " +
                    ".takeIf { it in setOf(15, 25, 30, 45, 60) } ?: 15 " +
                    "p[Keys.CACHE_KEEPALIVE_INTERVAL_15M_MIGRATED] = true",
            ),
        )
        // The settings UI routes picks through that setter.
        assertTrue(
            screen.contains(
                "onSelect = { mins -> scope.launch { " +
                    "container.settings.setCacheKeepaliveIntervalMinutes(mins) } }",
            ),
        )
    }

    @Test fun fallbackIs15And10IsNoLongerValid() {
        // Read, setter, and restore fallbacks are all 15 (pinned in
        // the snippets above); the old 10-inclusive valid set and
        // its 10 fallback must not return anywhere in the file.
        assertFalse(repository.contains("setOf(10, 15, 25, 30, 45, 60)"))
        // Policy agrees: unknown values fall back to the 15 start,
        // never to the old 25.
        assertEquals(15, CacheKeepalivePolicy.intervalMinutes(31))
        assertEquals(15, CacheKeepalivePolicy.intervalMinutes(0))
        assertEquals(15, CacheKeepalivePolicy.intervalMinutes(-5))
    }

    @Test fun explicit25IsAutoInPolicyNotExactSpacing() {
        // Documented split: 25 sticks in settings (above) but the
        // policy still treats <30 as auto/dense. Picking 25 does
        // not buy exact 25m spacing; 30+ is the sparse opt-out.
        assertEquals(25, CacheKeepalivePolicy.intervalMinutes(25))
        assertEquals(15, CacheKeepalivePolicy.startingIntervalMinutes(25))
        assertEquals(
            15,
            CacheKeepalivePolicy.nextIntervalMinutes(
                25, idleElapsedMinutes = 0, fullHitStreak = 0,
                evidence = CacheKeepalivePolicy.Evidence(), now = 0L,
            ),
        )
        assertEquals(
            15,
            CacheKeepalivePolicy.nextIntervalMinutes(
                25, idleElapsedMinutes = 119, fullHitStreak = 7,
                evidence = CacheKeepalivePolicy.Evidence(), now = 0L,
            ),
        )
    }

    @Test fun sparse30_45_60AreKeptExact() {
        // Settings side: 30/45/60 are valid stored values and the
        // migration rewrite touches only 25 (snippet pinned above).
        // Policy side: they are kept exact as start and next
        // interval, inside and beyond the dense phase.
        for (sparse in listOf(30, 45, 60)) {
            assertEquals(sparse, CacheKeepalivePolicy.startingIntervalMinutes(sparse))
            for (elapsed in listOf(0, 119, 600)) {
                assertEquals(
                    sparse,
                    CacheKeepalivePolicy.nextIntervalMinutes(
                        sparse, idleElapsedMinutes = elapsed, fullHitStreak = 0,
                        evidence = CacheKeepalivePolicy.Evidence(), now = 0L,
                    ),
                )
            }
        }
        assertEquals(30, CacheKeepalivePolicy.USER_SPARSE_MIN_MINUTES)
    }

    @Test fun floorIs15() {
        assertEquals(15, CacheKeepalivePolicy.START_INTERVAL_MINUTES)
        assertEquals(15, CacheKeepalivePolicy.DENSE_INTERVAL_MINUTES)
        // Anything at or below the old choices, valid or not,
        // starts at the 15 floor rather than tighter.
        for (configured in listOf(-5, 0, 10, 15, 25, 31, 99)) {
            assertEquals(
                "configured=$configured",
                15,
                CacheKeepalivePolicy.startingIntervalMinutes(configured),
            )
        }
        // UI floor: options start at 15 and selection clamps up to
        // 15 (a migrated/legacy value can never render below it).
        assertTrue(
            screen.contains(
                "options = listOf(15, 25, 30, 45, 60).map { it to \"\${it}m\" }",
            ),
        )
        assertTrue(
            screen.contains(
                "selected = { it == maxOf(settings.cacheKeepaliveIntervalMinutes, 15) }",
            ),
        )
        assertFalse(screen.contains("options = listOf(25, 30, 45, 60)"))
        assertFalse(
            screen.contains("maxOf(settings.cacheKeepaliveIntervalMinutes, 25)"),
        )
    }
}
