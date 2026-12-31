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
    @Test fun `checks carry short evidence ids`() {
        val first = VerificationEvidence.collect(exchange("npm test", id = "run-1")).single()
        val second = VerificationEvidence.collect(exchange("npm test", id = "run-2")).single()
        assertTrue(first.evidenceId!!.startsWith("ev-"))
        assertEquals(13, first.evidenceId!!.length)
        assertTrue(first.evidenceId != second.evidenceId)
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

    @Test fun `echoed verified fraction and masked checks do not pass`() {
        val spoof = VerificationEvidence.collect(
            exchange("rm -rf build/tmp", "exit code: 1", true, "a") +
                exchange("echo 33/33 verified", "exit code: 0\n33/33 verified", false, "b"))
        assertTrue(spoof.any { it.status == CheckStatus.NOT_RUN })
        assertTrue(spoof.none { it.status == CheckStatus.PASSED })
        for (command in listOf("npm test || true", "npm test; echo done", "python3 test_gen.py", "pytest --collect-only")) {
            assertTrue(command, VerificationEvidence.collect(exchange(command)).none {
                it.status == CheckStatus.PASSED })
        }
    }

    @Test fun `unknown keeps recheck and lint does not erase failed test`() {
        val unknown = VerificationEvidence.collect(
            exchange("rm -rf build/tmp", "exit code: 1", true, "a") +
                exchange("npm test", "All passed", false, "b"))
        assertTrue(unknown.any { it.status == CheckStatus.UNKNOWN })
        assertTrue(unknown.any { it.status == CheckStatus.NOT_RUN })
        val lint = VerificationEvidence.collect(
            exchange("./gradlew test", "exit code: 1", true, "a") +
                exchange("npm run lint", id = "b"))
        assertTrue(lint.any { it.status == CheckStatus.FAILED })
        assertTrue(lint.any { it.status == CheckStatus.PASSED })
        val recovered = VerificationEvidence.collect(
            exchange("npm test") + toolExchange("edit_file", "ok", false, "b") +
                exchange("npm run test", id = "c"))
        assertEquals(listOf(CheckStatus.PASSED), recovered.map { it.status })
    }

    @Test fun `failed edit retry success clears not run and ls rm stales`() {
        val retried = VerificationEvidence.collect(
            toolExchange("edit_file", "edit failed", true, "a") +
                toolExchange("edit_file", "ok", false, "b"))
        assertTrue(retried.none { it.status == CheckStatus.NOT_RUN })
        val staled = VerificationEvidence.collect(
            exchange("npm test") + exchange("ls; rm x", id = "b"))
        assertEquals(CheckStatus.STALE, staled.single().status)
        val harmless = VerificationEvidence.collect(
            exchange("npm test") + exchange("echo hi", id = "b"))
        assertEquals(CheckStatus.PASSED, harmless.single().status)
    }

    @Test fun `live check after one failed of five tools clears false recheck`() {
        val liveCheck = "dumpsys package com.example | grep -m 1 versionName" +
            " && getprop sys.boot_completed && settings get global airplane_mode_on"
        val checks = VerificationEvidence.collect(
            toolExchange("edit_file", "ok", false, "a") +
                toolExchange("write_file", "ok", false, "b") +
                exchange("pm install -r /sdcard/app.apk", "exit code: 1", true, "c") +
                toolExchange("edit_file", "ok", false, "d") +
                toolExchange("read_file", "ok", false, "e") +
                exchange(liveCheck, "exit code: 0\nstdout:\nversionName=1.0\n1\n0", false, "f"))
        assertTrue(checks.none { it.status == CheckStatus.NOT_RUN })
        assertEquals(listOf(CheckStatus.PASSED), checks.map { it.status })
        assertEquals(liveCheck, checks.single().command)
        // Explicit check/verify scripts clear the same way.
        for (script in listOf("python3 scripts/check_live_state.py", "./live_check.sh",
            "python3 state_check.py", "bash verify_state.sh")) {
            val scripted = VerificationEvidence.collect(
                exchange("rm -rf build/tmp", "exit code: 1", true, "a") +
                    exchange(script, id = "b"))
            assertEquals(script, listOf(CheckStatus.PASSED), scripted.map { it.status })
        }
    }

    @Test fun `masked echoed and no exit live checks do not clear recheck`() {
        val failed = exchange("rm -rf build/tmp", "exit code: 1", true, "a")
        val spoofs = listOf(
            "dumpsys battery || true" to "exit code: 0\nstdout:\nlevel: 90",
            "dumpsys battery; echo done" to "exit code: 0\nstdout:\nlevel: 90\ndone",
            "echo dumpsys battery" to "exit code: 0\nstdout:\ndumpsys battery",
            "printf 'level: 90'" to "exit code: 0\nstdout:\nlevel: 90",
            // UNKNOWN: no explicit exit line clears nothing.
            "dumpsys battery" to "level: 90",
            "dumpsys battery > /sdcard/state.txt" to "exit code: 0",
            "getprop \$(cat /sdcard/prop)" to "exit code: 0\nstdout:\n1",
            // Generic inspection is not a live-state check.
            "ls -la" to "exit code: 0\nstdout:\nstate.txt",
            "cat state.txt" to "exit code: 0\nstdout:\nok",
        )
        for ((command, output) in spoofs) {
            val checks = VerificationEvidence.collect(failed + exchange(command, output, false, "b"))
            assertTrue(command, checks.any { it.status == CheckStatus.NOT_RUN })
            assertTrue(command, checks.none { it.status == CheckStatus.PASSED })
        }
        // A failed sticky health inspection banners.
        assertTrue(VerificationEvidence.collect(
            exchange("dumpsys battery", "exit code: 1", true))
            .any { it.status == CheckStatus.NOT_RUN })
        val inspected = VerificationEvidence.collect(
            exchange("npm test") + exchange("pidof com.example", "exit code: 1", true, "b"))
        assertEquals(listOf(CheckStatus.PASSED, CheckStatus.NOT_RUN), inspected.map { it.status })
        // A mutating command clears only its exact same failure.
        val other = VerificationEvidence.collect(
            failed + exchange("rm -rf build/other", id = "b"))
        assertTrue(other.any { it.status == CheckStatus.NOT_RUN })
        assertTrue(VerificationEvidence.collect(
            failed + exchange("rm -rf build/tmp", id = "b")).isEmpty())
    }

    @Test fun `piped and wrapped checks and script fraction clear false recheck`() {
        val failed = exchange("rm -rf build/tmp", "exit code: 1", true, "a")
        // Exact agent shapes: check piped through a read-only filter,
        // bash -lc wrapped check, and a script printing a full fraction.
        for (command in listOf(
            "./gradlew :app:testDebugUnitTest 2>&1 | tail -20",
            "npm test 2>&1 | grep -E 'passed|failed'",
            "bash -lc './gradlew test'",
            "cd app && ./gradlew assembleDebug 2>&1 | tail -5",
        )) {
            val checks = VerificationEvidence.collect(failed + exchange(command, id = "b"))
            assertEquals(command, listOf(CheckStatus.PASSED), checks.map { it.status })
        }
        val fraction = VerificationEvidence.collect(
            failed + exchange("python3 scripts/audit.py", "exit code: 0\n11/11 passed", false, "b"))
        assertEquals(listOf(CheckStatus.PASSED), fraction.map { it.status })
        // Non-filter pipes and echoed fractions still never count.
        for (command in listOf("npm test | cat", "npm test | tee out.txt", "./gradlew test | xargs echo")) {
            val checks = VerificationEvidence.collect(failed + exchange(command, id = "b"))
            assertTrue(command, checks.any { it.status == CheckStatus.NOT_RUN })
            assertTrue(command, checks.none { it.status == CheckStatus.PASSED })
        }
        val spoof = VerificationEvidence.collect(
            failed + exchange("cat report.txt", "exit code: 0\n11/11 passed", false, "b"))
        assertTrue(spoof.any { it.status == CheckStatus.NOT_RUN })
    }

    @Test fun `per stage check position mutation after and trailing and echo`() {
        assertEquals(listOf(CheckStatus.PASSED),
            VerificationEvidence.collect(exchange("npm test && echo done"))
                .map { it.status })
        for (command in listOf("npm test; echo done", "npm test; ls",
            "npm test || true", "npm test &")) {
            val checks = VerificationEvidence.collect(exchange(command))
            assertTrue(command, checks.any { it.status == CheckStatus.NOT_RUN })
            assertTrue(command, checks.none { it.status == CheckStatus.PASSED })
        }
        assertEquals(listOf(CheckStatus.STALE),
            VerificationEvidence.collect(exchange("npm test && rm x"))
                .map { it.status })
        val unattributable = VerificationEvidence.collect(
            exchange("npm install && npm test", "exit code: 1", true))
        assertEquals(listOf(CheckStatus.UNKNOWN),
            unattributable.map { it.status })
        assertEquals(listOf(CheckStatus.FAILED),
            VerificationEvidence.collect(
                exchange("cd app && ./gradlew test", "exit code: 1", true))
                .map { it.status })
    }

    @Test fun `sigpipe and informational nonzero are unknown not failed`() {
        val sigpipe = VerificationEvidence.collect(
            exchange("npm test | head", "exit code: 141", false))
        assertEquals(listOf(CheckStatus.UNKNOWN), sigpipe.map { it.status })
        val kept = VerificationEvidence.collect(
            exchange("npm test") +
                exchange("npm test", "exit code: 141", false, "b"))
        assertEquals(listOf(CheckStatus.PASSED), kept.map { it.status })
    }

    @Test fun `masked fraction inline echo and mutation after never pass`() {
        for (command in listOf(
            "python3 audit.py; echo \"11/11 passed\"",
            "python3 -c \"print('11/11 passed')\"",
            "python3 audit.py && echo \"11/11 passed\"",
            "python3 audit.py && rm x",
            "python3 audit.py; true",
            "python3 audit.py; ls",
        )) {
            val checks = VerificationEvidence.collect(
                exchange(command, "exit code: 0\n11/11 passed"))
            assertTrue(command, checks.none { it.status == CheckStatus.PASSED })
        }
    }
    @Test fun `read only chain failure later generic passes no recheck and producer rerun clears masked`() {
        val readOnly = VerificationEvidence.collect(
            exchange("ls -la; grep needle missing.txt", "exit code: 1", true, "a") +
                exchange("cat notes.txt | grep hello", id = "b") +
                exchange("git status && git diff", id = "c"))
        assertTrue(readOnly.none { it.status == CheckStatus.NOT_RUN })
        val masked = VerificationEvidence.collect(
            exchange("python3 probe.py; echo SHELL_DONE", "exit code: 0\nUnicodeDecodeError", true, "a"))
        assertTrue(masked.any { it.status == CheckStatus.NOT_RUN })
        val rerun = VerificationEvidence.collect(
            exchange("python3 probe.py; echo SHELL_DONE", "exit code: 0\nUnicodeDecodeError", true, "a") +
                exchange("python3 probe.py", id = "b"))
        assertTrue(rerun.none { it.status == CheckStatus.NOT_RUN })
    }

    @Test fun `relevant successful check any tool clears recovered failed shell`() {
        fun toolArgs(name: String, args: String, output: String, id: String) = listOf(
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallData(id, name, args))),
            ChatMessage(Role.TOOL, output, toolCallId = id, isError = false),
        )
        val recovered = VerificationEvidence.collect(
            exchange("pm install -r /sdcard/app.apk", "exit code: 1", true, "a") +
                toolArgs("file_info", "{\"path\":\"/sdcard/app.apk\"}", "size_bytes: 123", "b"))
        assertTrue(recovered.none { it.status == CheckStatus.NOT_RUN })
        assertTrue(recovered.any { it.status == CheckStatus.PASSED })
        // Unrelated successful read clears nothing; final failure banners.
        val unresolved = VerificationEvidence.collect(
            exchange("pm install -r /sdcard/app.apk", "exit code: 1", true, "a") +
                toolArgs("read_file", "{\"path\":\"notes.txt\"}", "hello", "b"))
        assertTrue(unresolved.any { it.status == CheckStatus.NOT_RUN })
        // Relevant later shell check supersedes failed check row.
        val superseded = VerificationEvidence.collect(
            exchange("./gradlew test", "exit code: 1", true, "a") +
                exchange("./gradlew testDebugUnitTest", id = "b"))
        assertEquals(listOf(CheckStatus.PASSED), superseded.map { it.status })
    }

    @Test fun `banner names command snippet timestamp exit and count`() {
        val failed = exchange(
            "rm -rf build/tmp && python3 deploy_everything_now.py --force",
            "exit code: 2", true, "a").map {
            if (it.role == Role.TOOL) it.copy(createdAt = 1798503630000L) else it
        }
        val checks = VerificationEvidence.collect(failed +
            toolExchange("edit_file", "edit failed", true, "b"))
        val banner = checks.single { it.status == CheckStatus.NOT_RUN }
        assertTrue(banner.command.contains("failed shell `rm -rf build/tmp"))
        assertTrue(banner.command.contains("exit 2"))
        assertTrue(Regex("""\d{2}:\d{2}:\d{2}""").containsMatchIn(banner.command))
        assertTrue(banner.command.contains("+1 more pending"))
        // Snippet is capped at 60 chars of command text.
        val snippet = banner.command.substringAfter('`').substringBefore('`')
        assertTrue(snippet.length <= 60)
    }

    @Test fun `non mutating probe clears only after relevant success`() {
        val diagnostic = exchange(
            "python3 probe_state.py; echo done", "exit code: 1", true, "a")
        val afterShell = VerificationEvidence.collect(diagnostic +
            exchange("ls -la", id = "b"))
        assertTrue(afterShell.any { it.status == CheckStatus.NOT_RUN })
        val afterWrite = VerificationEvidence.collect(diagnostic +
            toolExchange("write_file", "ok", false, "b"))
        assertTrue(afterWrite.any { it.status == CheckStatus.NOT_RUN })
        val afterRelevant = VerificationEvidence.collect(diagnostic +
            exchange("python3 probe_state.py", id = "c"))
        assertTrue(afterRelevant.none { it.status == CheckStatus.NOT_RUN })
        // No later success: diagnostic failure still banners, named.
        val unresolved = VerificationEvidence.collect(diagnostic)
        assertTrue(unresolved.any {
            it.status == CheckStatus.NOT_RUN &&
                it.command.contains("python3 probe_state.py") })
    }

    @Test fun `big diagnostic script clears after ten green calls no token overlap`() {
        val script = "python3 - <<'PY'\nimport json\nprint(json.load(open('state.json')))\nPY"
        var messages = exchange(script, "exit code: 1", true, "a")
        for (i in 1..10) {
            messages = messages + toolExchange(
                "read_file", "ok", false, "g$i")
        }
        val checks = VerificationEvidence.collect(messages)
        assertTrue(checks.none { it.status == CheckStatus.NOT_RUN })
    }

    @Test fun `unresolved mutating failure still banners after green calls`() {
        var messages = exchange(
            "rm -rf build/tmp", "exit code: 1", true, "a")
        for (i in 1..10) {
            messages = messages + toolExchange(
                "read_file", "ok", false, "g$i")
        }
        messages = messages + exchange("ls -la", id = "z")
        val checks = VerificationEvidence.collect(messages)
        assertTrue(checks.any {
            it.status == CheckStatus.NOT_RUN &&
                it.command.contains("rm -rf build/tmp") &&
                it.command.contains("exit 1") })
    }

    @Test fun `shared tmp or python3 tokens do not clear unrelated failure`() {
        fun toolArgs(name: String, args: String, output: String, id: String) = listOf(
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCallData(id, name, args))),
            ChatMessage(Role.TOOL, output, toolCallId = id, isError = false),
        )
        // Passing read of a different /tmp file shares only tmp/python3
        // style tokens with the failed script: banner stays owed.
        val unresolved = VerificationEvidence.collect(
            exchange("python3 /tmp/broken.py", "exit code: 1", true, "a") +
                toolArgs("read_file", "{\"path\":\"/tmp/other.txt\"}", "contents", "b"))
        assertTrue(unresolved.any { it.status == CheckStatus.NOT_RUN })
        // Result body free text mentioning the artifact clears nothing:
        // relevance matches arguments, not message.text.
        val bodyMention = VerificationEvidence.collect(
            exchange("pm install -r /sdcard/app.apk", "exit code: 1", true, "a") +
                toolArgs("read_file", "{\"path\":\"notes.txt\"}",
                    "remember to install app.apk from sdcard later", "b"))
        assertTrue(bodyMention.any { it.status == CheckStatus.NOT_RUN })
    }

    @Test fun `sticky health failures stay red through unrelated and ten reads`() {
        val failures = listOf(
            "service check bluetooth_manager",
            "pgrep -af study-guard",
            "python3 -c 'print(VERIFY_FAILED)' ; dumpsys thermalservice",
            "dumpsys battery; echo keepalive watchdog daemon",
        )
        for (command in failures) {
            var messages = exchange(command, "exit code: 1\nVERIFY_FAILED", true, "f")
            messages += exchange("ls -la", id = "u1")
            messages += toolExchange("write_file", "ok", false, "u2")
            repeat(10) { i -> messages += exchange("cat notes$i.txt", id = "r$i") }
            assertTrue(command, VerificationEvidence.collect(messages)
                .any { it.status == CheckStatus.NOT_RUN })
            val cleared = VerificationEvidence.collect(messages +
                exchange(command, id = "fix"))
            assertTrue(command, cleared.none { it.status == CheckStatus.NOT_RUN })
        }
    }
    @Test fun `relevant same target success clears sticky health`() {
        val messages = exchange("service check bluetooth_manager",
            "exit code: 1", true, "f") +
            exchange("service check bluetooth_manager", id = "ok")
        assertTrue(VerificationEvidence.collect(messages)
            .none { it.status == CheckStatus.NOT_RUN })
    }

    @Test fun `intra-call grep verify counts, expected probe exit leaves no banner`() {
        // Dec 30, 2026 23:29 strict-rule edit exact shape.
        val command = "PY=/data/user/0/com.androidharness.app2/files/linux/bin/python3\n" +
            "cp entries.json backup\n\"\$PY\" <<'PYEOF'\nprint('appended [62] strict no-exceptions rule')\nPYEOF\n" +
            "echo \"verify:\"; grep -F -c 'accountability-no-exceptions' entries.json; test -f missing.flag"
        val output = "exit code: 1\nstdout:\n" +
            "backup: /data/adb/study-guard/svc-backups-1798694985/entries.bak-strict\n" +
            "appended [62] strict no-exceptions rule\nworldbook written\njson valid\nverify:\n1"
        val checks = VerificationEvidence.collect(exchange(command, output, true))
        assertTrue(checks.none { it.status == CheckStatus.NOT_RUN })
        assertEquals(listOf(CheckStatus.PASSED), checks.map { it.status })
        // Echo spoof without a grep stage still owes the banner.
        val spoof = VerificationEvidence.collect(exchange(
            "python3 edit.py; echo verify:; echo 1; echo json valid",
            output, true))
        assertTrue(spoof.any { it.status == CheckStatus.NOT_RUN })
    }
}
