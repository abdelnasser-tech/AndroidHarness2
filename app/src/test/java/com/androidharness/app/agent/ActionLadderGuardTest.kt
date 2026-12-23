package com.androidharness.app.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionLadderGuardTest {
    @Test fun fixAndDiagnosisRequestsAuthorizeReversibleMitigation() {
        assertTrue(ActionLadderGuard.userAuthorizedFixOrDiagnosis("Phone froze again, fix it"))
        assertTrue(ActionLadderGuard.userAuthorizedFixOrDiagnosis("Diagnose why the keeper died"))
        assertTrue(ActionLadderGuard.userAuthorizedFixOrDiagnosis("Phones starting to freeze again"))
        assertFalse(ActionLadderGuard.userAuthorizedFixOrDiagnosis("status?"))
        assertFalse(ActionLadderGuard.userAuthorizedFixOrDiagnosis(
            "Diagnose only, report only, do not change anything"))
        assertFalse(ActionLadderGuard.userAuthorizedFixOrDiagnosis(
            "Fix it but ask me first before deploying"))
    }

    @Test fun reversibleScopedExamplesClassify() {
        val reversible = ActionLadderGuard.MitigationClass.REVERSIBLE_SCOPED
        assertEquals(reversible, ActionLadderGuard.classify("restart your own keeper"))
        assertEquals(reversible, ActionLadderGuard.classify("clear your own cache"))
        assertEquals(reversible, ActionLadderGuard.classify("toggle your own component off and back on"))
        assertEquals(reversible, ActionLadderGuard.classify("re-run the probe"))
        assertEquals(reversible, ActionLadderGuard.classify("deploy the reversible mitigation"))
    }

    @Test fun approvalClassWinsOverReversibleWording() {
        val approval = ActionLadderGuard.MitigationClass.APPROVAL_REQUIRED
        assertEquals(approval, ActionLadderGuard.classify("restart the phone"))
        assertEquals(approval, ActionLadderGuard.classify("clear app data and restart the keeper"))
        assertEquals(approval, ActionLadderGuard.classify("install the update, then restart the component"))
        assertEquals(approval, ActionLadderGuard.classify("change the battery exemption setting"))
        assertEquals(approval, ActionLadderGuard.classify("delete the cache directory"))
        assertEquals(approval, ActionLadderGuard.classify("send a message about the fix"))
        assertEquals(ActionLadderGuard.MitigationClass.UNKNOWN,
            ActionLadderGuard.classify("think about it more"))
    }

    @Test fun secondConfirmationForReversibleStepIsSentBack() {
        val issue = ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "The keeper is dead. I can restart your own keeper now. Should I?")
        assertTrue(issue != null && issue.contains("second confirmation"))
        assertTrue(issue!!.contains("already asked"))
        val prepared = ActionLadderGuard.finalIssue(
            "Diagnose why it hangs and fix it",
            "A reversible mitigation is prepared: clear your own cache. " +
                "It needs your approval to run.")
        assertTrue(prepared != null)
    }

    @Test fun approvalClassAndReportOnlyDeferralsPass() {
        assertEquals(null, ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "Next step needs approval: reboot to install the updated module. Risk named."))
        assertEquals(null, ActionLadderGuard.finalIssue(
            "Diagnose only, report only",
            "I can restart your own keeper. Should I?"))
        assertEquals(null, ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "Restarted your own keeper and verified it live; CPU is back to normal."))
        assertEquals(null, ActionLadderGuard.finalIssue(
            "What is the capital of France?",
            "I can restart your own keeper. Should I?"))
    }

    @Test fun guidancePinsLadderWording() {
        val guidance = ActionLadderGuard.guidance()
        assertTrue(guidance.contains("without a second confirmation"))
        assertTrue(guidance.contains("restart your own keeper"))
        assertTrue(guidance.contains("clear your own cache"))
        assertTrue(guidance.contains("Reserve approval"))
        assertTrue(guidance.contains("does not"))
        assertTrue(guidance.contains("approval card still decides"))
        // Tail envelope carries it for fix requests outside incidents too,
        // append-only: no existing-chat system prompt mutation.
        val env = LatestInputGuard.envelope("Diagnose why the keeper died", "t1")
        assertTrue(env.contains("Action ladder"))
        assertTrue(env.contains("without a second confirmation"))
    }

    @Test fun deviceIncidentSkillPinsLadderWording() {
        val skill = listOf(
            File("src/main/assets/skills/device-incident/SKILL.md"),
            File("app/src/main/assets/skills/device-incident/SKILL.md"),
        ).first { it.exists() }.readText()
        assertTrue(skill.contains("without a second confirmation"))
        assertTrue(skill.contains("restart your own keeper"))
        assertTrue(skill.contains("Reserve approval"))
        assertTrue(skill.contains("loosening shell approval matching"))
    }
}
