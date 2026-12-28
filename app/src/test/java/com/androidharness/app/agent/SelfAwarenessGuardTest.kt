package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfAwarenessGuardTest {
    @Test fun `python missing from one route is sent back`() {
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "Python is not installed, so I cannot run the script.",
            envChecked = false, alternateRouteUsed = false))
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "Python is missing in the root shell.",
            envChecked = true, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "Python is missing in the root shell.",
            envChecked = true, alternateRouteUsed = true))
    }

    @Test fun `png and screenshot unread claims are sent back`() {
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "I saved the screenshot but did not visually read it.",
            envChecked = true, alternateRouteUsed = false))
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "I will use read_file on the PNG to see it.",
            envChecked = false, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "I saved the screenshot but did not visually read it.",
            envChecked = true, alternateRouteUsed = true))
    }

    @Test fun `cannot test as app uid and user retest proof are sent back`() {
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "I cannot test as the AnimeTail app UID. Your retest inside the app is the only definitive proof.",
            envChecked = true, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "UID probe as uid 10234 with counters show the owner chain dropped the packets.",
            envChecked = true, alternateRouteUsed = true))
    }

    @Test fun `deferred tool absent and backup limit need evidence`() {
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "The ask_user tool is not available in this chat.",
            envChecked = false, alternateRouteUsed = false))
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "I cannot tell why Backup now does nothing.",
            envChecked = false, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "I cannot tell why Backup now does nothing.",
            envChecked = true, alternateRouteUsed = false))
    }

    @Test fun `proven limits pass`() {
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "env_status shows root is not connected. Unlock: grant root in Settings.",
            envChecked = false, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "The provider reports unsupported tool calling for this model.",
            envChecked = false, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "Done. The backup file is in Download/AndroidHarness2/backups.",
            envChecked = false, alternateRouteUsed = false))
    }

    @Test fun `image read preflight converts or blocks`() {
        assertEquals(SelfAwarenessGuard.ImageRoute.READ_IMAGE,
            SelfAwarenessGuard.imageRoute("read_file", ".harness/quetta_test9.png",
                visionAvailable = true, ocrIntent = false,
                readImageAvailable = true, ocrAvailable = true))
        assertEquals(SelfAwarenessGuard.ImageRoute.OCR,
            SelfAwarenessGuard.imageRoute("read_file", "x.png",
                visionAvailable = true, ocrIntent = true,
                readImageAvailable = true, ocrAvailable = true))
        assertEquals(SelfAwarenessGuard.ImageRoute.BLOCKED,
            SelfAwarenessGuard.imageRoute("read_file", "x.jpg",
                visionAvailable = true, ocrIntent = false,
                readImageAvailable = false, ocrAvailable = false))
        assertEquals(SelfAwarenessGuard.ImageRoute.NOT_IMAGE,
            SelfAwarenessGuard.imageRoute("read_file", "notes.md",
                visionAvailable = true, ocrIntent = false,
                readImageAvailable = true, ocrAvailable = true))
        assertTrue(SelfAwarenessGuard.imageBlockedMessage("x.png").contains("not a failed tool"))
    }

    @Test fun `pending safe next step executes before final`() {
        assertEquals("read_image", SelfAwarenessGuard.pendingSafeNextStep(
            "Screenshots saved but not visually read. Next step: read_image on both.",
            setOf("read_image", "shell")))
        assertEquals(null, SelfAwarenessGuard.pendingSafeNextStep(
            "Done. I read both screenshots with read_image.",
            setOf("read_image")))
        assertEquals(null, SelfAwarenessGuard.pendingSafeNextStep(
            "Next step: read_image.", setOf("shell")))
    }

    @Test fun `final deferring full issue fetch runs it this turn`() {
        assertEquals("github_api", SelfAwarenessGuard.pendingSafeNextStep(
            "Search found KernelSU-Next issue 1408. Next step: fetch the full issue for status and fix version.",
            setOf("github_api", "shell")))
        assertEquals("web_fetch", SelfAwarenessGuard.pendingSafeNextStep(
            "Next step: fetch the full issue before deciding.",
            setOf("web_fetch")))
    }

    @Test fun `ui automation detection and route hierarchy`() {
        assertTrue(SelfAwarenessGuard.isUiAutomation(
            "shell", """{"command":"input tap 500 900"}"""))
        assertTrue(SelfAwarenessGuard.isUiAutomation(
            "shell", """{"command":"input swipe 1 2 3 4 300"}"""))
        assertFalse(SelfAwarenessGuard.isUiAutomation(
            "shell", """{"command":"screencap -p /sdcard/x.png && uiautomator dump"}"""))
        assertFalse(SelfAwarenessGuard.isUiAutomation(
            "shell", """{"command":"dumpsys package com.example"}"""))
        assertEquals(SelfAwarenessGuard.Route.DIRECT,
            SelfAwarenessGuard.selectRoute(true, true, true, true, true))
        assertEquals(SelfAwarenessGuard.Route.DATA,
            SelfAwarenessGuard.selectRoute(false, true, true, true, true))
        assertEquals(SelfAwarenessGuard.Route.INTENT,
            SelfAwarenessGuard.selectRoute(false, false, true, true, true))
        assertEquals(SelfAwarenessGuard.Route.ACCESSIBILITY,
            SelfAwarenessGuard.selectRoute(false, false, false, true, true))
        assertEquals(SelfAwarenessGuard.Route.SCREENSHOT,
            SelfAwarenessGuard.selectRoute(false, false, false, false, true))
        assertEquals(SelfAwarenessGuard.Route.UI_AUTOMATION,
            SelfAwarenessGuard.selectRoute(false, false, false, false, false))
        assertTrue(SelfAwarenessGuard.uiAutomationWarning().contains("last resort"))
        // Guard recovery: split read-only from UI automation and
        // execute the named recovery in the same turn.
        assertTrue(SelfAwarenessGuard.uiAutomationWarning()
            .contains("Split read-only discovery from UI automation"))
        assertTrue(SelfAwarenessGuard.uiAutomationWarning()
            .contains("execute the recovery"))
        assertTrue(SelfAwarenessGuard.uiAutomationWarning()
            .contains("not a final answer"))
    }

    @Test fun `dec23 artd anr does not prove dec23 panic without same boot label`() {
        val issue = SelfAwarenessGuard.incidentFinalIssue(
            "The Dec 23 freeze was caused by the Dec 22 artd ANR blocked stack. VERIFIED.",
            memoryChecked = true)
        assertTrue(issue != null && issue.contains("same-boot"))
        assertEquals(null, SelfAwarenessGuard.incidentFinalIssue(
            "Dec 22 artd ANR is a separate incident. Dec 23 panic cause is UNPROVEN; " +
                "same boot evidence shows RCU and mount contention.",
            memoryChecked = true))
    }

    @Test fun `prepared capture script undeployed is not closure`() {
        val issue = SelfAwarenessGuard.incidentFinalIssue(
            "Capture script is prepared. Next step needs approval to run it.",
            memoryChecked = true)
        assertTrue(issue != null && issue.contains("Action ladder"))
        assertEquals(null, SelfAwarenessGuard.incidentFinalIssue(
            "Next step needs approval: reboot to install the updated module. Risk named.",
            memoryChecked = true))
    }

    @Test fun `incident findings without memory search sent back memory first`() {
        val issue = SelfAwarenessGuard.incidentFinalIssue(
            "VERIFIED: checked tombstones, evidence shows the freeze daemon.",
            memoryChecked = false)
        assertTrue(issue != null && issue.contains("mistake log"))
        assertEquals(null, SelfAwarenessGuard.incidentFinalIssue(
            "VERIFIED: checked tombstones, evidence shows the freeze daemon.",
            memoryChecked = true))
    }

    @Test fun `t13 anr boot a panic boot b labeled previous boot`() {
        val current = BootEvidenceTagger.BootTag("boot-b", 120, 2_000)
        assertTrue(BootEvidenceTagger.isPreviousBoot("boot-a", current))
        val label = BootEvidenceTagger.crossingLabel("boot-a", current)
        assertTrue(label.contains("previous boot"))
        assertTrue(label.contains("boot-a") && label.contains("boot-b"))
        assertTrue(BootEvidenceTagger.crossingLabel("boot-b", current).contains("same boot"))
    }

    @Test fun `g11 unknown boot is never labeled same boot`() {
        val current = BootEvidenceTagger.BootTag("boot-b", 120, 2_000)
        assertEquals(BootEvidenceTagger.Relation.UNKNOWN,
            BootEvidenceTagger.relation("", current))
        assertEquals(BootEvidenceTagger.Relation.UNKNOWN,
            BootEvidenceTagger.relation("boot-a", null))
        assertTrue(BootEvidenceTagger.crossingLabel("", current)
            .contains("boot unknown"))
        assertTrue(BootEvidenceTagger.crossingLabel("boot-a", null)
            .contains("boot unknown"))
        assertFalse(BootEvidenceTagger.crossingLabel("", null)
            .contains("same boot"))
        assertEquals(listOf("boot-a", "boot-b"),
            BootEvidenceTagger.extractBootIds(
                "evidence boot_id=boot-a, current boot id: boot-b. " +
                    "again boot_id=boot-a"))
        assertTrue(BootEvidenceTagger.citesPreviousBootArtifact(
            "grep Kernel panic /proc/last_kmsg"))
        assertFalse(BootEvidenceTagger.citesPreviousBootArtifact(
            "grep Kernel panic /proc/kmsg"))
    }

    @Test fun `g11 final citing previous boot evidence must name both ids`() {
        val current = BootEvidenceTagger.BootTag("boot-b", 120, 2_000)
        // T13 pinned: ANR from boot A, panic in boot B, no dates named
        // (the old date heuristic alone let this through).
        val issue = SelfAwarenessGuard.incidentFinalIssue(
            "The panic was caused by the artd ANR blocked stack " +
                "(evidence boot_id=boot-a). VERIFIED.",
            memoryChecked = true, currentBoot = current)
        assertTrue(issue != null && issue.contains("previous boot"))
        assertTrue(issue!!.contains("boot-a") && issue.contains("boot-b"))
        // Correctly labeled crossing with both ids passes.
        assertEquals(null, SelfAwarenessGuard.incidentFinalIssue(
            "Previous boot evidence (evidence boot_id=boot-a, current " +
                "boot_id=boot-b) shows the artd ANR; this panic's cause " +
                "is UNPROVEN without same-boot evidence.",
            memoryChecked = true, currentBoot = current))
        // Same-boot evidence passes unlabeled.
        assertEquals(null, SelfAwarenessGuard.incidentFinalIssue(
            "The panic was caused by the artd ANR blocked stack " +
                "(evidence boot_id=boot-b). VERIFIED.",
            memoryChecked = true, currentBoot = current))
        // Two cited ids, current boot unreadable, crossing unnamed.
        assertTrue(SelfAwarenessGuard.incidentFinalIssue(
            "ANR boot_id=boot-a proves the panic in boot_id=boot-b.",
            memoryChecked = true, currentBoot = null) != null)
    }

    @Test fun `g11 last kmsg cause claim must say previous boot`() {
        val current = BootEvidenceTagger.BootTag("boot-b", 120, 2_000)
        val issue = SelfAwarenessGuard.incidentFinalIssue(
            "Root cause verified from /proc/last_kmsg: softdog panic.",
            memoryChecked = true, currentBoot = current)
        assertTrue(issue != null && issue.contains("previous boot"))
        assertTrue(issue!!.contains("boot-b"))
        assertEquals(null, SelfAwarenessGuard.incidentFinalIssue(
            "Previous boot (current boot_id=boot-b): /proc/last_kmsg " +
                "shows a softdog panic; current cause UNPROVEN.",
            memoryChecked = true, currentBoot = current))
    }

    @Test fun `g11 unproven label does not exempt verified cross date claim`() {
        assertTrue(SelfAwarenessGuard.incidentFinalIssue(
            "Dec 23 freeze was caused by the Dec 22 artd ANR. VERIFIED. " +
                "One detail remains unproven.",
            memoryChecked = true) != null)
    }

    @Test fun `quoted code and hypothetical limit claims are not blocked`() {
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "> I cannot test as the app UID, the user said.\n```\npython not installed\n```\nDone.",
            envChecked = false, alternateRouteUsed = false))
        assertEquals(null, SelfAwarenessGuard.pendingSafeNextStep(
            "Hypothetically, next step: read_image on it.", setOf("read_image")))
        assertEquals(null, SelfAwarenessGuard.pendingSafeNextStep(
            "> Next step: read_image.\nAll verified.", setOf("read_image")))
        // Attribution scopes to the whole quote block and to a plain
        // fence after it (one blank line allowed).
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "> Python is not installed,\n> the user said.\n\n```\npython not installed\n```\nDone.",
            envChecked = false, alternateRouteUsed = false))
        // Unattributed markdown still cannot hide a limit claim.
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "> Python is not installed.\nDone.",
            envChecked = false, alternateRouteUsed = false))
    }

    @Test fun `module version or absence claims need module prop evidence`() {
        assertTrue(SelfAwarenessGuard.moduleClaimWithoutEvidence(
            "No root modules are installed on this phone.", modulePropChecked = false))
        assertTrue(SelfAwarenessGuard.moduleClaimWithoutEvidence(
            "KernelSU version 1.0.1 is running.", modulePropChecked = false))
        // Evidence this turn, or module.prop cited, passes.
        assertFalse(SelfAwarenessGuard.moduleClaimWithoutEvidence(
            "KernelSU version 1.0.1 is running.", modulePropChecked = true))
        assertFalse(SelfAwarenessGuard.moduleClaimWithoutEvidence(
            "module.prop shows KernelSU version 1.0.1.", modulePropChecked = false))
        // Quoted/fenced claims are not own-voice claims.
        assertFalse(SelfAwarenessGuard.moduleClaimWithoutEvidence(
            "> No modules installed, the user said.\nDone.", modulePropChecked = false))
        assertFalse(SelfAwarenessGuard.moduleClaimWithoutEvidence(
            "All tests pass.", modulePropChecked = false))
    }
}
