package com.androidharness.app.agent

import com.androidharness.app.config.ConfigRunContext
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.config.HookResult
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.data.ConversationConfig
import com.androidharness.app.skills.SkillStore
import com.androidharness.app.tools.SearchControls
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class L1VerifyOnStopTest {
    private fun tool(id: String, name: String, text: String, error: Boolean = false, args: String = "{}") =
        listOf(
            ChatMessage(role = Role.ASSISTANT, toolCalls = listOf(ToolCallData(id, name, args))),
            ChatMessage(role = Role.TOOL, text = text, toolCallId = id, toolName = name, isError = error),
        )

    private fun turn(vararg parts: List<ChatMessage>) =
        listOf(ChatMessage(role = Role.USER, text = "do it")) + parts.flatMap { it }

    @Test fun verifyOnStopTriggersOnceAfterUnverifiedErrorEditAndClamp() {
        val cases = listOf(
            turn(tool("1", "shell", "exit code: 1\nsyntax error", error = true)),
            turn(tool("1", "edit_file", "updated file Foo.kt")),
            turn(tool("1", "shell", "thermal_pwrlevel=14 max_clock_mhz=160")),
        )
        for (messages in cases) {
            val tail = HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = false)
            assertNotNull(tail)
            assertTrue(tail!!.contains("exactly one bounded verification check"))
            // Hard cap: second finish attempt in same user turn never re-triggers.
            assertNull(HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = true))
        }
    }

    @Test fun verifyOnStopSilentWhenVerifiedOrDisabled() {
        val verifiedEdit = turn(
            tool("1", "edit_file", "updated file Foo.kt"),
            tool("2", "read_file", "file contents"),
        )
        assertNull(HarnessTailCommitter.verifyOnStopTail(verifiedEdit, enabled = true, alreadyUsed = false))
        val verifiedShell = turn(
            tool("1", "shell", "exit code: 1", error = true),
            tool("2", "shell", "exit code: 0\ntests passed", args = "{\"command\":\"./gradlew test\"}"),
        )
        assertNull(HarnessTailCommitter.verifyOnStopTail(verifiedShell, enabled = true, alreadyUsed = false))
        val unverified = turn(tool("1", "shell", "exit code: 1", error = true))
        assertNull(HarnessTailCommitter.verifyOnStopTail(unverified, enabled = false, alreadyUsed = false))
    }

    @Test fun largeContextHintThresholdAndGate() {
        assertNull(HarnessTailCommitter.largeContextHygieneHint(250_000, enabled = true))
        assertNull(HarnessTailCommitter.largeContextHygieneHint(250_001, enabled = false))
        val hint = HarnessTailCommitter.largeContextHygieneHint(250_001, enabled = true)
        assertNotNull(hint)
        assertTrue(hint!!.contains("todo_write"))
        assertTrue(hint.contains("sleep polling"))
        assertTrue(hint.contains("180s"))
    }

    @Test fun largeContextHintIsEphemeralTailOnly() = runBlocking {
        val dir = Files.createTempDirectory("l1-tail-test").toFile()
        val runContext = ConfigRunContext(HarnessConfig(), SkillStore(emptyMap(), dir, { null }, { emptySet() }))
        val working = mutableListOf(ChatMessage(role = Role.USER, text = "hi"))
        val previous = SearchControls.maxIntelligenceNudge
        try {
            SearchControls.maxIntelligenceNudge = true
            val tail = HarnessTailCommitter.commitHarnessContext(
                host = HarnessTailCommitter.Host(null), roundTailText = "", stableSections = emptyList(),
                loopStage = LoopGuardStage.NONE, loopNote = "", pendingTailNotes = "", pendingNudgeTail = "",
                agentContextEnabled = false, hooksActive = false, hook = { _, _ -> HookResult() },
                earlyNotices = mutableListOf(), conversation = ConversationConfig(), sessionId = "s",
                memoryQuery = "", memoryChars = { 0 }, countMemoryUse = { false }, working = working,
                worldBookTail = "", startNotes = "", runContext = runContext, iterations = 1,
                suppliedMemoriesIn = emptyList(), contextTokens = 300_000,
            ) {}
            assertTrue(tail.message!!.ephemeral)
            assertTrue(tail.message!!.text.contains("Large-context hygiene"))
            assertEquals(1, working.size)
            assertFalse(working.single().text.contains("Large-context hygiene"))
            val below = HarnessTailCommitter.commitHarnessContext(
                host = HarnessTailCommitter.Host(null), roundTailText = "", stableSections = emptyList(),
                loopStage = LoopGuardStage.NONE, loopNote = "", pendingTailNotes = "", pendingNudgeTail = "",
                agentContextEnabled = false, hooksActive = false, hook = { _, _ -> HookResult() },
                earlyNotices = mutableListOf(), conversation = ConversationConfig(), sessionId = "s",
                memoryQuery = "", memoryChars = { 0 }, countMemoryUse = { false }, working = working,
                worldBookTail = "", startNotes = "", runContext = runContext, iterations = 1,
                suppliedMemoriesIn = emptyList(), contextTokens = 250_000,
            ) {}
            assertFalse(below.message!!.text.contains("Large-context hygiene"))
        } finally {
            SearchControls.maxIntelligenceNudge = previous
        }
    }

    @Test fun claimAuditReadOnlyMutationDroppedCaveatContradictionZeroDelta() {
        fun auditTail(user: String, parts: List<ChatMessage>, assistant: String): String? {
            val messages = listOf(ChatMessage(role = Role.USER, text = user)) + parts +
                ChatMessage(role = Role.ASSISTANT, text = assistant)
            return HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = false)
        }
        val readonly = auditTail("why is it lagging? diagnose only",
            tool("1", "edit_file", "updated file Foo.kt"), "done")
        assertTrue(readonly!!.contains("Read-only diagnostic"))
        assertTrue(readonly.contains("without explicit approval or a measured prior delta"))
        val caveat = auditTail("check it",
            tool("1", "shell", "exit code: 0\ndevice verification pending"),
            "Fixed and verified.")
        assertTrue(caveat!!.contains("caveat"))
        val contradiction = auditTail("why capped?",
            tool("1", "shell", "exit code: 0\ncap predates install, already present"),
            "Root cause is the module, caused by its install after the cap appeared.")
        assertTrue(contradiction!!.contains("predates"))
        assertTrue(contradiction.contains("Chronology"))
        val zero = auditTail("check improvement",
            tool("1", "shell", "exit code: 0\ndelta: 0 unchanged"),
            "Improved, proof of fix.")
        assertTrue(zero!!.contains("Zero-delta"))
        // Max one continuation: alreadyUsed suppresses audit too.
        val messages = listOf(ChatMessage(role = Role.USER, text = "why?")) +
            tool("1", "edit_file", "updated file Foo.kt") +
            ChatMessage(role = Role.ASSISTANT, text = "done")
        assertNull(HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = true))
    }

    @Test fun loadedSkillNamesTracksActualSkillViewLoadsAcrossTurns() {
        // Turn 1 loads study-guard; turn 2 repeats it and loads git;
        // a failed load and an enabled-but-never-loaded skill stay out.
        val history = turn(
            tool("1", "skill_view", "# study-guard", args = "{\"name\":\"study-guard\"}"),
        ) + listOf(ChatMessage(role = Role.USER, text = "again")) +
            tool("2", "skill_view", "# study-guard", args = "{\"name\": \"study-guard\"}") +
            tool("3", "skill_view", "not found", error = true, args = "{\"name\":\"missing-skill\"}") +
            tool("4", "skill_view", "# git", args = "{\"name\":\"git\",\"file_path\":\"references/x.md\"}") +
            tool("5", "shell", "exit code: 0")
        assertEquals(listOf("study-guard", "git"),
            HarnessTailCommitter.loadedSkillNames(history))
        assertEquals("Loaded skills: study-guard, git",
            HarnessTailCommitter.loadedSkillsLine(
                HarnessTailCommitter.loadedSkillNames(history)))
        assertEquals(emptyList<String>(),
            HarnessTailCommitter.loadedSkillNames(turn(tool("1", "shell", "ok"))))
    }

    @Test fun loadedSkillsLineNamesOnlyCapped() {
        assertNull(HarnessTailCommitter.loadedSkillsLine(emptyList()))
        assertEquals("Loaded skills: a, b", HarnessTailCommitter.loadedSkillsLine(listOf("a", "b", "a")))
        val many = HarnessTailCommitter.loadedSkillsLine((1..30).map { "s$it" })!!
        assertTrue(many.contains("(+6 more)"))
    }

    @Test fun dec30HistoricalRecallAndRecoveredRememberDoNotFireVerifyOnStop() {
        val messages = turn(
            tool("1", "shell", "exit code: 0\nDroidDeck flag after: suspended=true"),
            tool("2", "remember", "Memory changed or previous_text is missing.", error = true),
            tool("3", "recall", "## 2026-12-25 chat-review: SNI loader syntax error, unverified claim"),
            tool("4", "remember", "Memory updated."),
        ) + ChatMessage(role = Role.ASSISTANT, text =
            "You are right. Rules updated permanently: pushback and refusal first for any " +
            "unlock outside accepted proof. DroidDeck re-locked, verified suspended=true, " +
            "goal 30, daily 0, lock still active, other blocked apps remain locked.")
        assertNull(HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = false))
    }

    @Test fun recoveredShellFailureDoesNotFireVerifyOnStop() {
        val messages = turn(
            tool("1", "shell", "exit code: 1\nsyntax error", error = true),
            tool("2", "shell", "exit code: 0\nall good"),
        )
        assertNull(HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = false))
        val unrecovered = turn(tool("1", "shell", "exit code: 1\nsyntax error", error = true))
        assertNotNull(HarnessTailCommitter.verifyOnStopTail(unrecovered, enabled = true, alreadyUsed = false))
        // Target matching (4.1-171): unrelated ls success does not
        // recover a failed pm suspend on a named package.
        val unrelated = turn(
            tool("1", "shell", "exit code: 1\nSecurityException", error = true,
                args = "{\"command\":\"pm suspend com.droiddeck.launcher\"}"),
            tool("2", "shell", "exit code: 0\nfile.txt",
                args = "{\"command\":\"ls /sdcard/Download\"}"),
        )
        assertNotNull(HarnessTailCommitter.verifyOnStopTail(unrelated, enabled = true, alreadyUsed = false))
        // Same target later succeeds: recovered.
        val sameTarget = turn(
            tool("1", "shell", "exit code: 1\nSecurityException", error = true,
                args = "{\"command\":\"pm suspend com.droiddeck.launcher\"}"),
            tool("2", "shell", "exit code: 0\nNew suspended state: true",
                args = "{\"command\":\"cmd package suspend com.droiddeck.launcher\"}"),
        )
        assertNull(HarnessTailCommitter.verifyOnStopTail(sameTarget, enabled = true, alreadyUsed = false))
    }


    @Test fun checkLikeSubstringMentionDoesNotRecoverShellFailure() {
        // 4.1-172: "echo test" and a path containing check are
        // mentions, not verification commands in command position.
        for (later in listOf("echo test", "ls /sdcard/check", "echo check done", "cat test.txt")) {
            val messages = turn(
                tool("1", "shell", "exit code: 1\nSecurityException", error = true,
                    args = "{\"command\":\"pm suspend com.droiddeck.launcher\"}"),
                tool("2", "shell", "exit code: 0\nok",
                    args = "{\"command\":\"$later\"}"),
            )
            assertNotNull(later,
                HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = false))
        }
        // Real check commands in command position still recover.
        for (later in listOf("./gradlew :app:testDebugUnitTest", "git status", "sha256sum file.apk")) {
            val messages = turn(
                tool("1", "shell", "exit code: 1\nSecurityException", error = true,
                    args = "{\"command\":\"pm suspend com.droiddeck.launcher\"}"),
                tool("2", "shell", "exit code: 0\nok",
                    args = "{\"command\":\"$later\"}"),
            )
            assertNull(later,
                HarnessTailCommitter.verifyOnStopTail(messages, enabled = true, alreadyUsed = false))
        }
        // Empty trigger targets plus unrelated later arguments prove
        // nothing; only argument-less records on both sides recover.
        val emptyTrigger = turn(
            tool("1", "shell", "exit code: 1", error = true,
                args = "{\"command\":\"false\"}"),
            tool("2", "shell", "exit code: 0\nfile.txt",
                args = "{\"command\":\"ls /sdcard/Download\"}"),
        )
        assertNotNull(HarnessTailCommitter.verifyOnStopTail(
            emptyTrigger, enabled = true, alreadyUsed = false))
        // Both-sides argument-less records recover (positive case).
        val argumentLess = turn(
            tool("1", "shell", "exit code: 1", error = true, args = "{}"),
            tool("2", "shell", "exit code: 0\nok", args = "{}"),
        )
        assertNull(HarnessTailCommitter.verifyOnStopTail(
            argumentLess, enabled = true, alreadyUsed = false))
    }
}
