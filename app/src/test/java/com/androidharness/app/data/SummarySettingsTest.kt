package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SummarySettingsTest {
    @Test fun defaultsMatchOperitSummarySettings() {
        val settings = AppSettings()
        assertTrue(settings.summaryEnabled)
        assertEquals(0.75f, settings.summaryTokenThreshold)
        assertFalse(settings.summaryByMessageCount)
        assertEquals(25, settings.summaryMessageCountThreshold)
    }

    @Test fun tokenThresholdSanitizerClampsAndRejectsNonFinite() {
        assertEquals(0.1f, AppSettings.sanitizeSummaryTokenThreshold(0f))
        assertEquals(0.1f, AppSettings.sanitizeSummaryTokenThreshold(0.1f))
        assertEquals(0.75f, AppSettings.sanitizeSummaryTokenThreshold(0.75f))
        assertEquals(0.95f, AppSettings.sanitizeSummaryTokenThreshold(0.95f))
        assertEquals(0.95f, AppSettings.sanitizeSummaryTokenThreshold(1f))
        assertEquals(0.75f, AppSettings.sanitizeSummaryTokenThreshold(Float.NaN))
        assertEquals(0.75f, AppSettings.sanitizeSummaryTokenThreshold(Float.POSITIVE_INFINITY))
        assertEquals(0.75f, AppSettings.sanitizeSummaryTokenThreshold(Float.NEGATIVE_INFINITY))
    }

    @Test fun messageCountThresholdSanitizerClamps() {
        assertEquals(1, AppSettings.sanitizeSummaryMessageCountThreshold(0))
        assertEquals(1, AppSettings.sanitizeSummaryMessageCountThreshold(1))
        assertEquals(25, AppSettings.sanitizeSummaryMessageCountThreshold(25))
        assertEquals(100, AppSettings.sanitizeSummaryMessageCountThreshold(100))
        assertEquals(100, AppSettings.sanitizeSummaryMessageCountThreshold(101))
    }

    @Test fun summarySettingsSurviveBackupSerializationAndOldBackupsGetDefaults() {
        val json = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val settings = AppSettings(
            summaryEnabled = false,
            summaryTokenThreshold = 0.6f,
            summaryByMessageCount = true,
            summaryMessageCountThreshold = 40,
        )
        val file = SettingsBackupFile(settings = settings)
        val restored = SettingsBackup.decodeText(SettingsBackup.encodeFile(file))
        assertEquals(settings, restored.settings)

        val old = SettingsBackup.decodeText("""{"version":3,"settings":{}}""")
        assertEquals(AppSettings(), old.settings)
        assertTrue(json.encodeToString(AppSettings.serializer(), settings).contains("\"summaryTokenThreshold\":0.6"))
    }

    @Test fun backupWithBothRatioAndLegacyAbsoluteMigratesToSmallerTrigger() {
        // Saved ratio 0.75 and legacy 350k of 1M: the legacy trigger is lower.
        val legacyLower = SettingsBackup.decodeText(SettingsBackup.encodeFile(SettingsBackupFile(
            settings = AppSettings(summaryTokenThreshold = 0.75f, autoCompactTokens = 350_000,
                maxContextTokens = 1_000_000))))
        assertEquals(0.35f, legacyLower.settings.summaryTokenThreshold)
        assertEquals(0, legacyLower.settings.autoCompactTokens)
        // Saved ratio 0.5 and legacy 900k of 1M: the saved ratio is lower.
        val ratioLower = SettingsBackup.decodeText(SettingsBackup.encodeFile(SettingsBackupFile(
            settings = AppSettings(summaryTokenThreshold = 0.5f, autoCompactTokens = 900_000,
                maxContextTokens = 1_000_000))))
        assertEquals(0.5f, ratioLower.settings.summaryTokenThreshold)
        assertEquals(0, ratioLower.settings.autoCompactTokens)
        // No ratio field in the backup at all: the legacy value alone decides,
        // the decoded default does not cap it.
        val legacyOnly = SettingsBackup.decodeText(
            """{"version":3,"settings":{"autoCompactTokens":900000,"maxContextTokens":1000000}}""")
        assertEquals(0.9f, legacyOnly.settings.summaryTokenThreshold)
        assertEquals(0, legacyOnly.settings.autoCompactTokens)
        // No legacy value: the saved ratio is untouched.
        val ratioOnly = SettingsBackup.decodeText(SettingsBackup.encodeFile(SettingsBackupFile(
            settings = AppSettings(summaryTokenThreshold = 0.6f))))
        assertEquals(0.6f, ratioOnly.settings.summaryTokenThreshold)
    }

    @Test fun backupValidationAcceptsBoundariesAndRejectsOutOfRangeSummarySettings() {
        for (settings in listOf(
            AppSettings(summaryTokenThreshold = 0.1f, summaryMessageCountThreshold = 1),
            AppSettings(summaryTokenThreshold = 0.95f, summaryMessageCountThreshold = 100),
        )) {
            SettingsBackupValidation.validate(SettingsBackupFile(settings = settings))
        }
        for (settings in listOf(
            AppSettings(summaryTokenThreshold = 0.09f),
            AppSettings(summaryTokenThreshold = 0.96f),
            AppSettings(summaryTokenThreshold = Float.NaN),
            AppSettings(summaryTokenThreshold = Float.POSITIVE_INFINITY),
            AppSettings(summaryMessageCountThreshold = 0),
            AppSettings(summaryMessageCountThreshold = 101),
        )) {
            val error = assertThrows(SettingsBackupValidationException::class.java) {
                SettingsBackupValidation.validate(SettingsBackupFile(settings = settings))
            }
            assertEquals(SettingsBackupProblem.SUMMARY, error.problem)
            assertTrue(settingsBackupExportError(error).contains("Summary Settings"))
        }
    }
}
