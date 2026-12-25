package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import org.junit.Assert.*
import org.junit.Test

class VerificationEvidenceTest {
    private fun exchange(command: String, output: String = "exit code: 0\nstdout:\nOK", error: Boolean = false, id: String = "a") = listOf(
        ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallData(id, "shell", kotlinx.serialization.json.buildJsonObject {
            put("command", kotlinx.serialization.json.JsonPrimitive(command))
        }.toString()))),
        ChatMessage(Role.TOOL, output, toolCallId = id, isError = error),
    )
    @Test fun `uses actual exit codes not assistant claims`() {
        assertEquals(CheckStatus.PASSED, VerificationEvidence.collect(exchange("npm run build")).single().status)
        assertEquals(CheckStatus.PASSED, VerificationEvidence.collect(exchange("npm run 'test:unit'")).single().status)
        assertEquals(CheckStatus.FAILED, VerificationEvidence.collect(exchange("./gradlew test", "exit code: 1", true)).single().status)
        assertEquals(CheckStatus.UNKNOWN, VerificationEvidence.collect(exchange("pytest tests", "All passed")).single().status)
        assertTrue(VerificationEvidence.collect(listOf(ChatMessage(Role.ASSISTANT, "All tests passed"))).isEmpty())
    }
    @Test fun `rejects echo pipelines and fake test commands`() {
        for (command in listOf("echo npm test", "npm test | cat", "npm install", "git status")) {
            assertTrue(command, VerificationEvidence.collect(exchange(command)).isEmpty())
        }
    }
    @Test fun `chain recheck recovers and read only shell does not stale`() {
        val recovered = VerificationEvidence.collect(
            exchange("./gradlew test", "exit code: 1", true) +
                exchange("cd app && ./gradlew test", id = "c"))
        assertEquals(listOf(CheckStatus.PASSED), recovered.map { it.status })
        val inspected = VerificationEvidence.collect(
            exchange("npm test") + exchange("ls -la", id = "c"))
        assertEquals(CheckStatus.PASSED, inspected.single().status)
    }
    @Test fun `later mutations make passed checks stale`() {
        val edit = listOf(ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallData("b", "edit_file", "{}"))),
            ChatMessage(Role.TOOL, "Edited", toolCallId = "b"))
        assertEquals(CheckStatus.STALE, VerificationEvidence.collect(exchange("npm test") + edit).single().status)
        assertEquals(CheckStatus.PASSED, VerificationEvidence.collect(exchange("npm test") + edit + exchange("npm test", id = "c")).single().status)
    }

    private fun toolExchange(name: String, output: String, error: Boolean, id: String) = listOf(
        ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallData(id, name, "{}"))),
        ChatMessage(Role.TOOL, output, toolCallId = id, isError = error),
    )
    @Test fun `failed tool without a later check is flagged not silent`() {
        val checks = VerificationEvidence.collect(
            exchange("python3 gen.py; ls out.txt", "exit code: 1", true))
        assertEquals(1, checks.size)
        assertEquals(CheckStatus.NOT_RUN, checks.single().status)
        assertTrue(checks.single().command.contains("failed shell"))
        // A check that runs afterwards clears the owed flag.
        val cleared = VerificationEvidence.collect(
            exchange("python3 gen.py", "exit code: 1", true) +
                exchange("npm test", id = "c"))
        assertEquals(listOf(CheckStatus.PASSED), cleared.map { it.status })
        // A failing check is itself the verification result: no
        // extra synthetic row on top of it.
        val failedCheck = VerificationEvidence.collect(
            exchange("./gradlew test", "exit code: 1", true))
        assertEquals(listOf(CheckStatus.FAILED), failedCheck.map { it.status })
    }
    @Test fun `failure after a pass stales it and owes a recheck`() {
        val checks = VerificationEvidence.collect(
            exchange("npm test") +
                toolExchange("edit_file", "edit failed", true, "b"))
        assertEquals(CheckStatus.STALE, checks[0].status)
        assertEquals(CheckStatus.NOT_RUN, checks[1].status)
        assertTrue(checks[1].command.contains("failed edit_file"))
        // Read-only tool failures do not owe verification.
        assertTrue(VerificationEvidence.collect(
            toolExchange("read_file", "missing", true, "b")).isEmpty())
    }

    @Test fun `cleanup verified 33 of 33 clears false recheck exact regression`() {
        val messages = exchange("rm -rf build/tmp", "exit code: 1", true, "a") +
            exchange("python3 cleanup.py --verify", "exit code: 0\ncleanup verified 33/33", false, "b")
        val checks = VerificationEvidence.collect(messages)
        assertTrue(checks.none { it.status == CheckStatus.NOT_RUN })
        assertTrue(checks.any { it.status == CheckStatus.PASSED })
    }
}
