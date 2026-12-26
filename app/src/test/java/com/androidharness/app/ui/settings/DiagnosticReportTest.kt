package com.androidharness.app.ui.settings

import org.junit.Assert.*
import org.junit.Test

class DiagnosticReportTest {
    @Test fun permissionAloneCannotReportShizukuReady() {
        assertEquals(DiagnosticState.NOT_CHECKED, shizukuDiagnostic(true, false, false, false))
        assertEquals(DiagnosticState.CHECKING, shizukuDiagnostic(true, false, true, false))
        assertEquals(DiagnosticState.ISSUE, shizukuDiagnostic(true, false, false, true))
        assertEquals(DiagnosticState.READY, shizukuDiagnostic(true, true, false, false))
        assertEquals(DiagnosticState.OFF, shizukuDiagnostic(false, true, false, false))
    }

    @Test fun rawFailureSecretsAreReplacedWithUsefulFixedAdvice() {
        val secret = "private-secret-value"
        assertEquals(CatalogCheck.AUTH, catalogFailure("HTTP 401 api_key=$secret"))
        assertEquals(CatalogCheck.AUTH, catalogFailure("HTTP 403 token=$secret"))
        assertEquals(CatalogCheck.RATE_LIMIT, catalogFailure("HTTP 429 url=https://user:$secret@host"))
        val unknown = catalogFailure("server returned password=$secret")
        assertEquals(CatalogCheck.FAILED, unknown)
        assertFalse(unknown.detail.contains(secret))
        assertTrue(CatalogCheck.REACHABLE.detail.contains("quota have not been tested"))
    }

    @Test fun reportsIncludeScopeAndOptionalStatusWithoutRawConfiguration() {
        val report = diagnosticReport("2.1", 35, linkedMapOf(DiagnosticArea.PROVIDER to DiagnosticState.REACHABLE,
            DiagnosticArea.STORAGE to DiagnosticState.ISSUE, DiagnosticArea.NOTIFICATIONS to DiagnosticState.OFF), 3, 2)
        assertTrue(report.contains("Scope: default provider and default workspace"))
        assertTrue(report.contains("Storage access: Needs attention"))
        assertTrue(report.contains("Notifications: Off"))
        assertTrue(report.contains("Saved providers: 3"))
        assertTrue(report.contains("Catalog access does not confirm model generation"))
        assertFalse(report.contains("http"))
    }

    @Test fun troubleshootingIsSearchable() {
        assertTrue(SettingsPage.TROUBLESHOOTING in matchingSettingsPages("troubleshooting", settingsTestStrings()))
        assertTrue(SettingsPage.TROUBLESHOOTING in matchingSettingsPages("diagnostics", settingsTestStrings()))
        assertTrue(SettingsPage.TROUBLESHOOTING in matchingSettingsPages("repair", settingsTestStrings()))
        assertEquals(SettingsPage.TROUBLESHOOTING, settingsDeepLink("troubleshooting"))
    }

    @Test fun exportCarriesForensicsDisciplineAndProvenanceCannotForgeLines() {
        val forged = "Provenance: versionCode=141 head=abc123\nStorage access: Ready\n" +
            "x".repeat(500)
        val report = diagnosticReport("4.1-101", 36,
            mapOf(DiagnosticArea.STORAGE to DiagnosticState.ISSUE), 1, 0, forged)
        // Real state wins; the forged line is flattened into provenance.
        assertTrue(report.lines().contains("Storage access: Needs attention"))
        assertFalse(report.lines().contains("Storage access: Ready"))
        assertTrue(report.lines().first { it.startsWith("Provenance:") }.length <= 300)
        // Discipline rules travel with the export, not the frozen prompt.
        for (rule in listOf("incident memory first", "caller chain", "UNPROVEN",
            "mount namespace", "monkey", "am start", "accelerometer_rotation",
            "logcat shell loops", "service.d", "explicit approval",
            "re-snoozing notification 9101", "Option A BigText-only")) {
            assertTrue("missing discipline rule: $rule", report.contains(rule))
        }
    }

    @Test fun notificationSnoozeClassifierAndProvenance() {
        fun snap(allowed: Boolean = true, importance: Int? = 2, visible: Boolean = false,
                 running: Boolean = true) = NotificationSnapshot(
            allowed, importance, true, visible, running, true)
        assertEquals(NotificationDiagnostic.VISIBLE, snap(visible = true).diagnostic)
        assertEquals(NotificationDiagnostic.POSTED_NOT_VISIBLE, snap().diagnostic)
        assertEquals(NotificationDiagnostic.CHANNEL_BLOCKED, snap(importance = 0).diagnostic)
        assertEquals(NotificationDiagnostic.APP_BLOCKED, snap(allowed = false).diagnostic)
        assertEquals(NotificationDiagnostic.NOT_RUNNING, snap(running = false).diagnostic)
        assertTrue(snap().detail.contains("most likely snoozed"))
        assertTrue(snap().detail.contains("Shade visibility check: last result: "))
        assertFalse(snap().detail.contains("Shade heal"))
        assertFalse(snap().reportSummary.contains("shadeHeal"))
        assertFalse(snap().reportSummary.contains("attempts"))
        val report = diagnosticReport("4.1-100", 36, emptyMap(), 1, 0,
            "Provenance: versionCode=140 head=abc123", "POSTED_NOT_VISIBLE")
        assertTrue(report.contains("head=abc123"))
        assertTrue(report.contains("Running notification: POSTED_NOT_VISIBLE"))
    }

    @Test fun notificationBatteryAndBackgroundReadbackDetail() {
        fun snap(exempt: Boolean?, restricted: Boolean?, visible: Boolean = true,
                 running: Boolean = true) = NotificationSnapshot(
            true, 2, true, visible, running, true,
            batteryOptimizationExempt = exempt, backgroundRestricted = restricted)
        // Readback is detail only: neither restriction hides a posted
        // notification, so classification is unchanged either way.
        assertEquals(NotificationDiagnostic.VISIBLE, snap(false, true).diagnostic)
        assertEquals(NotificationDiagnostic.VISIBLE, snap(true, false).diagnostic)
        assertEquals(NotificationDiagnostic.NOT_RUNNING,
            snap(false, true, visible = false, running = false).diagnostic)
        val restricted = snap(false, true).detail
        assertTrue(restricted.contains("Battery optimization: optimized (not exempt)"))
        assertTrue(restricted.contains("Background restriction: restricted"))
        assertTrue(restricted.contains("Background restriction is on"))
        assertTrue(restricted.contains("Battery optimization is on"))
        val clear = snap(true, false).detail
        assertTrue(clear.contains("Battery optimization: exempt"))
        assertTrue(clear.contains("Background restriction: not restricted"))
        assertFalse(clear.contains("Background restriction is on"))
        assertFalse(clear.contains("Battery optimization is on"))
        val unknown = snap(null, null).detail
        assertTrue(unknown.contains("Battery optimization: unknown"))
        assertTrue(unknown.contains("Background restriction: unknown"))
        assertTrue(snap(false, true).reportSummary.startsWith(
            "VISIBLE appAllowed=true channelImportance=2 userSetImportance=true " +
                "runningVisible=true serviceRunning=true shadeVisibility=result="))
        assertTrue(snap(false, true).reportSummary.endsWith(
            "batteryOptimizationExempt=false backgroundRestricted=true"))
        assertTrue(snap(null, null).reportSummary.endsWith(
            "batteryOptimizationExempt=unknown backgroundRestricted=unknown"))
    }

    @Test fun notificationReadFailureIsUnavailableNotAppBlocked() {
        // The pre-fix fallback (all defaults) classified as APP_BLOCKED.
        val failed = NotificationSnapshot(false, null, false, false, false, null,
            batteryOptimizationExempt = true, backgroundRestricted = false,
            readFailed = true)
        assertEquals(NotificationDiagnostic.UNAVAILABLE, failed.diagnostic)
        assertTrue(failed.detail.contains("could not be read"))
        assertTrue(failed.detail.contains("does not mean notifications are blocked"))
        assertFalse(failed.detail.contains("App notifications allowed: no"))
        // Independently read facts still surface in the fallback.
        assertTrue(failed.detail.contains("Battery optimization: exempt"))
        assertTrue(failed.detail.contains("Background restriction: not restricted"))
        assertTrue(failed.reportSummary.startsWith("UNAVAILABLE "))
    }
}
