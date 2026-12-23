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

    @Test fun approvalKeywordMentionDoesNotExemptReversibleStall() {
        // Gemini bypass: generic approval-class words beside a prepared
        // reversible step must not exempt the stall.
        val issue = ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "Script is prepared and ready to deploy to toggle your own component " +
                "off and back on — note this involves a settings change, so please approve.")
        assertTrue(issue != null)
        val destructive = ActionLadderGuard.finalIssue(
            "Diagnose why it hangs and fix it",
            "I can clear your own cache now; it is not destructive. Should I?")
        assertTrue(destructive != null)
        // A specific approval action that IS the pending step passes.
        assertEquals(null, ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "Next step needs approval: reboot to install the updated module."))
        assertEquals(null, ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "Prepared and ready to deploy: change the battery exemption setting. " +
                "It needs your approval to run."))
        assertEquals(ActionLadderGuard.MitigationClass.APPROVAL_REQUIRED,
            ActionLadderGuard.classifyPending(
                "needs approval: reboot to install the updated module"))
        assertEquals(ActionLadderGuard.MitigationClass.REVERSIBLE_SCOPED,
            ActionLadderGuard.classifyPending(
                "restart your own keeper; note this involves a settings change"))
    }

    @Test fun secondStallingDraftIsRepromptedBounded() {
        val state = SelfAwarenessGuard.TurnState()
        val stall = "The keeper is dead. I can restart your own keeper now. Should I?"
        val first = SelfAwarenessGuard.finalReprompt(
            stall, state, setOf("shell"), "Phone froze again, fix it")
        assertTrue(first != null && first.contains("second confirmation"))
        val second = SelfAwarenessGuard.finalReprompt(
            stall, state, setOf("shell"), "Phone froze again, fix it")
        assertTrue(second != null && second.contains("Second send-back"))
        // Bounded: a third identical draft passes rather than looping
        // and taxing every round.
        assertEquals(null, SelfAwarenessGuard.finalReprompt(
            stall, state, setOf("shell"), "Phone froze again, fix it"))
    }

    @Test fun markdownWrappedStallAndLimitAreOwnVoice() {
        val fenced = ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "```\nI can restart your own keeper now. Should I?\n```")
        assertTrue(fenced != null)
        val quoted = ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "> I can restart your own keeper now. Should I?")
        assertTrue(quoted != null)
        assertTrue(SelfAwarenessGuard.unsupportedLimit(
            "```\nPython is not installed, so I cannot run the script.\n```",
            envChecked = false, alternateRouteUsed = false))
        // Narrow quoted-source exemption still holds.
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "> Python is not installed, the user said.\nDone.",
            envChecked = false, alternateRouteUsed = false))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "Log shows:\n```\npython not installed\n```\nChecked the alternate route.",
            envChecked = true, alternateRouteUsed = true))
        assertFalse(SelfAwarenessGuard.unsupportedLimit(
            "```bash\npython3 --version\n```\nDone.",
            envChecked = false, alternateRouteUsed = false))
    }

    @Test fun alreadyExecutedStepIsNotReprompted() {
        val executed = listOf(
            "shell {\"command\":\"restart keeper.sh\"}")
        assertEquals(null, ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "I can restart your own keeper now. Should I?",
            executedActions = executed))
        // An unrelated executed call does not exempt the stall.
        assertTrue(ActionLadderGuard.finalIssue(
            "Phone froze again, fix it",
            "I can restart your own keeper now. Should I?",
            executedActions = listOf("read_file {\"path\":\"notes.md\"}")) != null)
        // recordEvidence only counts successful calls as executed.
        val state = SelfAwarenessGuard.TurnState()
        val call = com.androidharness.app.core.ToolCallData(
            "c1", "shell", "{\"command\":\"restart keeper.sh\"}")
        SelfAwarenessGuard.recordEvidence(listOf(call), state, successfulIds = emptySet())
        assertTrue(state.executedActions.isEmpty())
        SelfAwarenessGuard.recordEvidence(listOf(call), state, successfulIds = setOf("c1"))
        assertEquals(1, state.executedActions.size)
        assertEquals(null, SelfAwarenessGuard.finalReprompt(
            "I can restart your own keeper now. Should I?",
            state, setOf("shell"), "Phone froze again, fix it"))
    }
}
