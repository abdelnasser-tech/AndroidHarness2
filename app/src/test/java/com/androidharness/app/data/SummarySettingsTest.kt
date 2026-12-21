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
