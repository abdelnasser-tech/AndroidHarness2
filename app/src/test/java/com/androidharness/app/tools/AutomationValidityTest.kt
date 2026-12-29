package com.androidharness.app.tools

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationValidityTest {
    @Test fun binderFailureInLoopAbortsWithInvalidVerdict() {
        val v = AutomationValidity.inspect(
            "for i in 1 2 3; do am start -n x/y; input keyevent 4; done",
            "attempt 1 of 3 launched\nFailed transaction binder rc=2",
        )!!
        assertTrue(v.invalid)
        assertTrue(v.lines[0].startsWith("[automation aborted] Attempt 1 of 3 failed (binder:"))
        assertTrue(v.lines[0].contains("Remaining 2 attempts skipped"))
        assertTrue(v.lines[0].contains("Run verdict: INVALID"))
        assertTrue(v.lines[1].startsWith("Run verdict: INVALID ("))
        assertTrue(v.lines[1].contains("Acceptance pending parse is blocked"))
    }

    @Test fun cleanLoopAndNonLoopBinderMentionPass() {
        assertNull(AutomationValidity.inspect(
            "for i in 1 2 3; do echo ok; done", "attempt 1 of 3 ok"))
        assertNull(AutomationValidity.inspect(
            "dumpsys activity", "Failed transaction in log"))
    }

    @Test fun chainHeaderNamesStage() {
        val note = shellChainFailureNote(
            "ls /does/not/exist; echo hi; date", 0,
            "ls: /does/not/exist: No such file or directory", "hi",
        )!!
        assertTrue(note, note.startsWith(
            "[chain failure] Stage 1 of 3 failed (ls /does/not/exist), " +
                "masked by final exit 0. Tool call marked failed; " +
                "verification recheck queued."))
    }

    @Test fun expectedProbeChainStaysClean() {
        assertNull(shellChainFailureNote(
            "grep -q x f; echo done", 0, "", "done"))
    }
}
