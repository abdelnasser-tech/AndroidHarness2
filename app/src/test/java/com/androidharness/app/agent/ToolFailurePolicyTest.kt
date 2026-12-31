package com.androidharness.app.agent

import com.androidharness.app.tools.ToolError
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.ToolRetryability
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ToolFailurePolicyTest {
    @Test fun `missing assets dependencies and stale edits remain retryable after repair`() {
        for (failure in listOf("exit code: 1\nstderr: ENOENT: no such file site/base.css",
            "exit code: 127\nstderr: vite: command not found",
            "old_string does not match current contents", "Shizuku is unavailable")) {
            assertNull(failure, immutableToolFailureHint(ToolResult(false, failure)))
        }
    }

    @Test fun `only invocation failures are cached and command output cannot impersonate them`() {
        assertNotNull(immutableToolFailureHint(ToolResult(false, "Invalid tool arguments: malformed JSON")))
        assertNotNull(immutableToolFailureHint(ToolResult(false, "Missing required argument: path")))
        assertNull(immutableToolFailureHint(ToolResult(false, "exit code: 1\nstdout: Invalid tool arguments: fixture")))
        assertNull(immutableToolFailureHint(ToolResult(true, "Unknown tool: fixture")))
    }

    @Test fun `image text read and deterministic loop breaker`() {
        val image = ToolResult(false,
            "Image file, not text: shot.png is an image. Do not retry read_file on this image.")
        assertEquals("image_text_read", toolErrorClass(image))
        assertTrue(deterministicToolFailureHint(image)!!.contains("read_image"))
        val loop = DeterministicToolFailureLoop()
        val signature = "read_file:{\"path\":\"shot.png\"}"
        assertEquals(1, loop.record(signature, image)?.count)
        assertEquals(null, loop.blocked(signature))
        assertEquals(2, loop.record(signature, image)?.count)
        val blocked = loop.blocked(signature)!!
        assertTrue(DeterministicToolFailureLoop.blockedResult("read_file", blocked).output
            .contains("Loop breaker"))
        // History bytes: a count recorded past the threshold by
        // parallel identical calls must not change the refusal text.
        assertEquals(
            DeterministicToolFailureLoop.blockedResult("read_file", blocked).output,
            DeterministicToolFailureLoop.blockedResult("read_file",
                blocked.copy(count = 5)).output)
        // A changed argument is a different signature, and a state change clears counts.
        assertEquals(null, loop.blocked("read_file:{\"path\":\"other.png\"}"))
        loop.invalidate()
        assertEquals(null, loop.blocked(signature))
        // A different deterministic error resets the count for that call.
        loop.record(signature, image)
        val changed = loop.record(signature, ToolResult(false, "Not a file: shot.png"))
        assertEquals(1, changed?.count)
        assertEquals("not_a_file", changed?.errorClass)
    }

    @Test fun `shell output cannot impersonate not found and new classes are deterministic`() {
        assertEquals("tool_error", toolErrorClass(ToolResult(false,
            "exit code: 1\nstderr: config does not exist")))
        assertEquals("protected_path", toolErrorClass(ToolResult(false, "Protected path: /x")))
        assertNotNull(deterministicToolFailureHint(ToolResult(false, "Not a directory: a.txt")))
        assertEquals("unsupported_image", toolErrorClass(ToolResult(false, "Unsupported image format: .bmp")))
        // Transient classes never get a deterministic hint.
        assertNull(deterministicToolFailureHint(ToolResult(false, "request timed out")))
        assertNull(deterministicToolFailureHint(ToolResult(false, "exit code: 1\nstderr: Permission denied")))
    }

    @Test fun `transient outcome resets streak and ignored breaker escalates`() {
        val loop = DeterministicToolFailureLoop()
        val sig = "file_info:{\"path\":\"nope\"}"
        val missing = ToolResult(false, "Path does not exist: nope")
        assertEquals(1, loop.record(sig, missing)?.count)
        assertNull(loop.record(sig, ToolResult(false, "request timed out")))
        assertEquals(1, loop.record(sig, missing)?.count)
        assertEquals(2, loop.record(sig, missing)?.count)
        // Exact device case: breaker fired repeatedly on same file_info call.
        val first = loop.noteBlocked(sig)!!
        assertEquals(1, first.blockedCount)
        assertFalse(DeterministicToolFailureLoop.blockedResult("file_info", first).output.contains("STOP"))
        val second = loop.noteBlocked(sig)!!
        assertTrue(DeterministicToolFailureLoop.blockedResult("file_info", second).output.contains("STOP"))
        val third = loop.noteBlocked(sig)!!
        val hard = DeterministicToolFailureLoop.blockedResult("file_info", third).output
        assertTrue(hard, hard.contains("HARD STOP") && hard.contains("run budget"))
        // Success clears.
        loop.clear(sig); assertNull(loop.noteBlocked(sig))
    }

    @Test fun `trivially different arguments share a signature`() {
        fun sig(args: String) = ReadOnlyToolCallPolicy.signature(
            com.androidharness.app.core.ToolCallData("1", "file_info", args))
        assertEquals(sig("{\"path\":\"./a/b.txt\",\"limit\":1}"),
            sig("{\"limit\":1.0,\"path\":\"a//b.txt\"}"))
        assertEquals(sig("{\"path\":\"a/b.txt\"}"), sig("{\"path\":\" a/b.txt/ \"}"))
        assertNotEquals(sig("{\"path\":\"a/b.txt\"}"), sig("{\"path\":\"a/c.txt\"}"))
    }

    @Test fun `empty arguments name the required fields and stay retryable`() {
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{"path":{},"content":{}},"required":["path","content"]}""").jsonObject
        val hint = emptyArgumentsHint("write_file", " {} ", schema)!!
        assertTrue(hint, hint.startsWith("write_file received empty arguments") && hint.endsWith("Required: path, content."))
        assertNotNull(emptyArgumentsHint("write_file", "", schema))
        assertNull(immutableToolFailureHint(ToolResult(false, "$hint\nMissing required argument: path")))
        assertNull(emptyArgumentsHint("write_file", """{"path":"x"}""", schema))
        assertNull(emptyArgumentsHint("git_log", "{}", Json.parseToJsonElement("""{"type":"object","properties":{}}""").jsonObject))
    }

    @Test fun `deleted file recovery names history restore and forbids deferring`() {
        // Device case: file_info on a known-deleted pass-diag/counts.py,
        // three breaker blocks, identical retry, file_restore deferred.
        val missing = ToolResult(false, "Path does not exist: pass-diag/counts.py")
        assertEquals("not_found", toolErrorClass(missing))
        val hint = deterministicToolFailureHint(missing)!!
        assertTrue(hint, hint.contains("list_dir(path=\"pass-diag\")"))
        assertTrue(hint, hint.contains("search_files(pattern=\"**/counts.py\")"))
        assertTrue(hint, hint.contains("file_history") && hint.contains("file_restore"))
        assertTrue(hint, hint.contains("do not defer"))
        // Guidance rides the first failure, idempotently.
        val guided = withRecoveryHint(missing)
        assertTrue(guided.output.startsWith("Path does not exist: pass-diag/counts.py\nRecovery"))
        assertEquals(guided.output, withRecoveryHint(guided).output)
        // Hint is appended before persistence commit now; classification
        // of the guided bytes must match the original failure.
        assertEquals("not_found", toolErrorClass(guided))
        // Breaker repeats it, forbids deferring, and escalates on repeats.
        val loop = DeterministicToolFailureLoop()
        val sig = "file_info:{\"path\":\"pass-diag/counts.py\"}"
        loop.record(sig, missing); loop.record(sig, missing)
        val first = DeterministicToolFailureLoop.blockedResult("file_info", loop.blockedAttempt(sig)!!).output
        assertTrue(first, first.contains("file_restore") && first.contains("do not defer it to the next turn"))
        assertFalse(first, first.contains("STOP:"))
        val again = DeterministicToolFailureLoop.blockedResult("file_info", loop.blockedAttempt(sig)!!).output
        assertTrue(again, again.contains("STOP: this is blocked attempt 2"))
        assertTrue(again, again.contains("Your next tool call must be the recovery step"))
    }

    @Test fun `permission invalid and unknown recoveries are concrete`() {
        val perm = ToolResult(false, "Permission denied: /storage/emulated/0/x")
        assertEquals("permission_denied", toolErrorClass(perm))
        val permHint = deterministicToolFailureHint(perm)!!
        assertTrue(permHint, permHint.contains("request_storage_access") &&
            permHint.contains("copy_protected_file") && permHint.contains("do not defer"))
        // Permission failures now arm the loop breaker instead of retrying free.
        val loop = DeterministicToolFailureLoop()
        loop.record("s", perm); assertEquals(2, loop.record("s", perm)?.count)
        assertNotNull(loop.blocked("s"))
        // A user denial is never routed around.
        val denied = ToolResult(false, "The user denied permission to run shell.")
        assertEquals("user_denied", toolErrorClass(denied))
        assertTrue(deterministicToolFailureHint(denied)!!.contains("do not route around"))
        // Protected path is not not_found despite its wording.
        val prot = ToolResult(false, "Protected path (file tools run as the app UID and cannot stat or read it; " +
            "this does not mean it does not exist): /data/data/x. Use copy_protected_file")
        assertEquals("protected_path", toolErrorClass(prot))
        assertTrue(deterministicToolFailureHint(prot)!!.contains("do not list/search/create"))
        for ((failure, needle) in listOf(
            "Missing required argument: path" to "missing field",
            "Invalid tool arguments: unexpected token" to "corrected call",
            "Invalid glob pattern: \"[\". Check brackets" to "glob",
            "Unknown tool: fileinfo" to "tool_search",
            "Not a directory: a/b.txt" to "list_dir its parent (a)",
        )) {
            val hint = deterministicToolFailureHint(ToolResult(false, failure))!!
            assertTrue("$failure -> $hint", hint.contains(needle) && hint.contains("do not defer"))
        }
        // Transient / unknown failures get no deterministic guidance.
        assertNull(deterministicToolFailureHint(ToolResult(false, "Request timed out")))
        assertEquals("x", withRecoveryHint(ToolResult(true, "x")).output)
    }
    @Test fun `subagent refusals trip the deterministic breaker and notify parent without stopping run`() {
        val refusal = ToolResult(false, "task is not available to subagents.")
        assertEquals("subagent_unavailable", toolErrorClass(refusal))
        assertTrue(deterministicToolFailureHint(refusal)!!.contains("report the need to the parent"))
        val readOnlyRefusal = ToolResult(false,
            "write_file is not available to a read-only subagent. Explore with read-only tools and report what should change.")
        assertEquals("subagent_unavailable", toolErrorClass(readOnlyRefusal))
        val loop = DeterministicToolFailureLoop()
        val signature = "task:{\"prompt\":\"x\"}"
        loop.record(signature, refusal)
        assertNull(loop.blocked(signature))
        loop.record(signature, refusal)
        val blocked = DeterministicToolFailureLoop.blockedResult("task", loop.blocked(signature)!!)
        assertTrue(isLoopBreakerResult(blocked))
        assertFalse(isLoopBreakerResult(refusal))
        val note = loopBreakerParentNote("file_info")
        assertTrue(note.contains("parent notified") && note.contains("subagent continues"))
        assertEquals("answer\n\n[Subagent loop-breaker notes for parent: $note]",
            withLoopBreakerNotes("answer", listOf(note)))
        assertEquals("answer", withLoopBreakerNotes("answer", emptyList()))
        val stopped = subagentLoopStopResult("[Loop guard] repeated.", listOf(note))
        assertFalse(stopped.ok)
        assertTrue(stopped.output.contains("parent run continues"))
        assertTrue(stopped.output.contains(note))
    }

    @Test fun `loop breaker names the cause plainly, never the raw error code`() {
        val loop = DeterministicToolFailureLoop()
        val signature = "file_info:{\"path\":\"notes.md\"}"
        loop.record(signature, ToolResult(false, "File does not exist: notes.md"))
        loop.record(signature, ToolResult(false, "File does not exist: notes.md"))
        val blocked = DeterministicToolFailureLoop.blockedResult("file_info", loop.blocked(signature)!!)
        assertTrue(blocked.output, "the target does not exist" in blocked.output)
        assertFalse(blocked.output, "not_found" in blocked.output)
        assertTrue(blocked.output, "list_dir" in blocked.output)
    }
    @Test fun `unrelated state change does not reset the breaker`() {
        // Device turn: a root shell inspecting an unrelated backup ran
        // between file_info(pass-diag/counts.py) repeats and wiped the
        // count, so the identical missing-file call executed a third
        // time before the breaker blocked it.
        val loop = DeterministicToolFailureLoop()
        val sig = "file_info:{\"path\":\"pass-diag/counts.py\"}"
        val missing = ToolResult(false, "Path does not exist: pass-diag/counts.py")
        assertEquals(1, loop.record(sig, missing)?.count)
        loop.noteStateChange("shell {\"command\":\"ls -lh database.zip\",\"access\":\"root\"}")
        assertEquals(2, loop.record(sig, missing)?.count)
        assertNotNull(loop.blocked(sig))
        // A change that touches the target (restore/write) or its
        // parent (create_dir) makes a retry legitimate again.
        loop.noteStateChange("file_restore {\"path\":\"pass-diag/counts.py\"}")
        assertNull(loop.blocked(sig))
        loop.record(sig, missing); loop.record(sig, missing)
        assertNotNull(loop.blocked(sig))
        loop.noteStateChange("create_dir {\"path\":\"pass-diag\"}")
        assertNull(loop.blocked(sig))
        // Non-path failures still clear on any successful change.
        val unknownSig = "frobnicate:{}"
        val unknown = ToolResult(false, "Unknown tool: frobnicate")
        loop.record(unknownSig, unknown); loop.record(unknownSig, unknown)
        assertNotNull(loop.blocked(unknownSig))
        loop.noteStateChange("shell {\"command\":\"install plugin\"}")
        assertNull(loop.blocked(unknownSig))
    }


    @Test fun `structured code survives prepends and generic identical failure blocks`() {
        val structured = ToolResult(false,
            "hint prepended\nThat file or folder does not exist: x",
            error = ToolError("not_found", ToolRetryability.AFTER_CHANGE))
        assertEquals("not_found", toolErrorClass(structured))
        assertEquals("not_found", toolErrorClass(ToolResult(false,
            "That file or folder does not exist: x. Next: verify the path")))
        assertEquals("missing_argument", toolErrorClass(ToolResult(false,
            "empty arguments hint. Missing required argument: path",
            error = ToolError("missing_argument", ToolRetryability.AFTER_CHANGE))))
        val generic = ToolResult(false, "exit code: 1\nstderr: boom", error = ToolError("shell_exit", ToolRetryability.AFTER_CHANGE))
        assertNotNull(deterministicToolFailureHint(generic))
        val loop = DeterministicToolFailureLoop()
        loop.record("shell:boom", generic); loop.record("shell:boom", generic)
        assertNotNull(loop.blocked("shell:boom"))
    }

    @Test fun `never retryable blocks second identical attempt and refusal does not reset`() {
        val loop = DeterministicToolFailureLoop()
        val sig = "web_fetch:{\"url\":\"https://bad.example\"}"
        val ssl = ToolResult(false, "The secure connection failed (certificate or TLS problem).",
            error = ToolError("ssl", ToolRetryability.NEVER, "verify the address is the real service"))
        assertEquals(1, loop.record(sig, ssl)?.count)
        val blockedState = loop.blockedAttempt(sig)!!
        assertEquals(1, blockedState.threshold)
        val blocked = DeterministicToolFailureLoop.blockedResult("web_fetch", blockedState)
        assertTrue(blocked.output, blocked.output.contains("already failed 1 time "))
        assertEquals("loop_breaker", blocked.error?.code)
        assertEquals(ToolRetryability.NEVER, blocked.error?.retryable)
        assertEquals("verify the address is the real service", blocked.error?.nextAction)
        // Recording the refusal itself neither clears nor increments.
        assertNull(loop.record(sig, blocked))
        assertNotNull(loop.blocked(sig))
        assertEquals(1, loop.count(sig))
        // A user denial is NEVER even without a structured error: the
        // identical call must not prompt the user a second time.
        val deniedSig = "shell:{\"command\":\"rm x\"}"
        loop.record(deniedSig, ToolResult(false, "The user denied permission to run shell."))
        assertNotNull(loop.blocked(deniedSig))
    }

    @Test fun `custom and prepended structured failures arm without changing first bytes`() {
        // Custom code: previously hint == null, record cleared the
        // streak, identical repeats executed forever.
        val loop = DeterministicToolFailureLoop()
        val sig = "shell:{\"command\":\"frobnicate\"}"
        val custom = ToolResult(false, "Plan mode is active: shell was rejected.",
            error = ToolError("plan_mode", ToolRetryability.AFTER_CHANGE, "present the plan"))
        assertEquals(custom.output, withRecoveryHint(custom).output)
        loop.record(sig, custom)
        assertNull(loop.blocked(sig))
        loop.record(sig, custom)
        val blocked = DeterministicToolFailureLoop.blockedResult("shell", loop.blocked(sig)!!)
        assertTrue(blocked.output, blocked.output.contains("next step: present the plan"))
        assertFalse(blocked.output, "plan_mode" in blocked.output)
        // Known code behind a prepended label: text anchor broken, but
        // the structured code still arms; first bytes stay producer's.
        val prepended = ToolResult(false, "Could not click that element. Permission denied: /x",
            error = ToolError("permission_denied", ToolRetryability.AFTER_CHANGE, "use an allowed route"))
        assertEquals(prepended.output, withRecoveryHint(prepended).output)
        val clickSig = "browser_click:{\"selector\":\"#x\"}"
        loop.record(clickSig, prepended); loop.record(clickSig, prepended)
        assertNotNull(loop.blocked(clickSig))
        // Custom code over recognized text keeps the bare-text hint.
        val routed = ToolResult(false, "Path does not exist: a/b.txt",
            error = ToolError("workspace_access", ToolRetryability.AFTER_CHANGE))
        assertEquals("workspace_access", toolErrorClass(routed))
        assertTrue(deterministicToolFailureHint(routed)!!.contains("file_restore"))
        // Producer spelling drift is one class; blank code is generic.
        assertEquals("shell_exit", toolErrorClass(ToolResult(false, "boom",
            error = ToolError(" Shell-Exit "))))
        assertEquals("tool_error", toolErrorClass(ToolResult(false, "boom",
            error = ToolError("  "))))
    }

    @Test fun `class breaker allows two retries across varied calls then stops`() {
        val loop = DeterministicToolFailureLoop()
        fun shellExit(cmd: String) = ToolResult(false, "exit code: 1\nstderr: boom $cmd",
            error = ToolError("shell_exit", ToolRetryability.AFTER_CHANGE, "change the command"))
        // Initial attempt plus two retries, each a different signature.
        for (cmd in listOf("make a", "make b", "make c")) {
            val sig = "shell:{\"command\":\"$cmd\"}"
            assertNull(cmd, loop.blocked(sig))
            loop.record(sig, shellExit(cmd))
        }
        // Fourth varied call to the same tool is blocked pre-execution.
        val fourth = "shell:{\"command\":\"make d\"}"
        val state = loop.blockedAttempt(fourth)!!
        assertTrue(state.classScope)
        assertEquals(3, state.count)
        val blocked = DeterministicToolFailureLoop.blockedResult("shell", state)
        assertTrue(blocked.output, blocked.output.contains("shell calls already failed 3 times"))
        assertTrue(blocked.output, blocked.output.contains("re-arms it"))
        assertEquals("loop_breaker", blocked.error?.code)
        // Frozen refusal bytes: parallel records past the threshold
        // do not change the count wording.
        assertEquals(blocked.output,
            DeterministicToolFailureLoop.blockedResult("shell", state.copy(count = 7)).output)
        // A different tool with the same class is not class-blocked.
        assertNull(loop.blocked("git_push:{}"))
        // Progress resets the class streak: a successful recovery step
        // re-arms the tool, exact states are a separate scope.
        loop.record("list_dir:{\"path\":\".\"}", ToolResult(true, "entries"))
        assertNull(loop.blocked(fourth))
        // State change also re-arms a non-path class streak.
        for (cmd in listOf("make e", "make f", "make g"))
            loop.record("shell:{\"command\":\"$cmd\"}", shellExit(cmd))
        assertNotNull(loop.blocked(fourth))
        loop.noteStateChange("write_file {\"path\":\"Makefile\"}")
        assertNull(loop.blocked(fourth))
    }

    @Test fun `path class breaker matches target across tools not other paths`() {
        val loop = DeterministicToolFailureLoop()
        fun missing(path: String) = ToolResult(false, "Path does not exist: $path",
            error = ToolError("not_found", ToolRetryability.AFTER_CHANGE,
                "verify the path", targetPath = path))
        // Same missing target through three different tools/signatures.
        loop.record("read_file:{\"path\":\"a/b.txt\"}", missing("a/b.txt"))
        loop.record("file_info:{\"path\":\"./a/b.txt\"}", missing("./a/b.txt"))
        loop.record("grep:{\"pattern\":\"x\",\"path\":\"a//b.txt\"}", missing("a//b.txt"))
        // Next call naming that target, any tool/spelling, is blocked.
        val state = loop.blockedAttempt("list_dir:{\"path\":\"a/b.txt/\"}")!!
        assertTrue(state.classScope)
        val blocked = DeterministicToolFailureLoop.blockedResult("list_dir", state)
        assertTrue(blocked.output, blocked.output.contains("calls for a/b.txt already failed 3 times"))
        // A corrected call to a different path stays allowed.
        assertNull(loop.blocked("read_file:{\"path\":\"a/c.txt\"}"))
        // Unrelated mutation does not reset the path streak; touching
        // the target does.
        loop.noteStateChange("shell {\"command\":\"ls database.zip\"}")
        assertNotNull(loop.blocked("read_file:{\"path\":\"a/b.txt\"}"))
        loop.noteStateChange("file_restore {\"path\":\"a/b.txt\"}")
        assertNull(loop.blocked("read_file:{\"path\":\"a/b.txt\"}"))
    }

    @Test fun `unknown tool variants are exact only and plain text never class blocks`() {
        val loop = DeterministicToolFailureLoop()
        // Invented names: a new name may be valid, so no class block;
        // the identical invented name still blocks exactly.
        for (name in listOf("frobnicate", "fileinfo", "readfile"))
            loop.record("$name:{}", ToolResult(false, "Unknown tool: $name",
                error = ToolError("unknown_tool", ToolRetryability.AFTER_CHANGE)))
        assertNull(loop.blocked("grep:{}"))
        loop.record("frobnicate:{}", ToolResult(false, "Unknown tool: frobnicate",
            error = ToolError("unknown_tool", ToolRetryability.AFTER_CHANGE)))
        assertNotNull(loop.blocked("frobnicate:{}"))
        // Plain-text failures (shell stderr can say anything) do not
        // accumulate a class streak across varied calls.
        val plain = DeterministicToolFailureLoop()
        for (cmd in listOf("a", "b", "c"))
            plain.record("shell:{\"command\":\"$cmd\"}",
                ToolResult(false, "exit code: 1\nstderr: request timed out"))
        assertNull(plain.blocked("shell:{\"command\":\"d\"}"))
    }

    @Test fun `read only recovery allowed while class tripped exact still blocked`() {
        val loop = DeterministicToolFailureLoop()
        fun fail(cmd: String) = ToolResult(false, "exit code: 1\nstderr: boom",
            error = ToolError("shell_exit", ToolRetryability.AFTER_CHANGE, "change it"))
        for (cmd in listOf("make a", "make b", "make c"))
            loop.record("shell:{\"command\":\"$cmd\"}", fail(cmd))
        // Varied read-only recovery call passes the class breaker.
        assertNull(loop.blockedAttempt("shell:{\"command\":\"ls -la\"}",
            allowReadOnlyRecovery = true))
        // Varied mutating call is blocked.
        assertNotNull(loop.blockedAttempt("shell:{\"command\":\"make d\"}"))
        // Successful different-tool recovery resets breaker and global count.
        loop.record("list_dir:{\"path\":\".\"}", ToolResult(true, "entries"))
        assertNull(loop.blocked("shell:{\"command\":\"make d\"}"))
        assertEquals(0, loop.globalFailureCount())
    }

    @Test fun `global retry cap is hard bounded and resets on different tool success`() {
        val loop = DeterministicToolFailureLoop()
        // Varied tools/classes so only the global cap can trip.
        repeat(DeterministicToolFailureLoop.MAX_GLOBAL_FAILURES) { i ->
            loop.record("tool$i:{\"n\":$i}", ToolResult(false, "failure $i",
                error = ToolError("class_$i", ToolRetryability.AFTER_CHANGE)))
        }
        assertEquals(DeterministicToolFailureLoop.MAX_GLOBAL_FAILURES, loop.globalFailureCount())
        val blocked = loop.blockedAttempt("shell:{\"command\":\"make\"}")!!
        assertEquals("global_retry_cap", blocked.errorClass)
        assertTrue(DeterministicToolFailureLoop.blockedResult("shell", blocked).output
            .contains("already failed ${DeterministicToolFailureLoop.MAX_GLOBAL_FAILURES} times"))
        // Read-only recovery still allowed at the cap.
        assertNull(loop.blockedAttempt("list_dir:{\"path\":\".\"}",
            allowReadOnlyRecovery = true))
        loop.record("list_dir:{\"path\":\".\"}", ToolResult(true, "entries"))
        assertEquals(0, loop.globalFailureCount())
        assertNull(loop.blockedAttempt("shell:{\"command\":\"make\"}"))
    }

    @Test fun `same command new failure signature is a new streak`() {
        val loop = DeterministicToolFailureLoop()
        val sig = "shell:{\"command\":\"make\"}"
        fun fail(text: String) = ToolResult(false, text,
            error = ToolError("shell_exit", ToolRetryability.AFTER_CHANGE))
        assertEquals(1, loop.record(sig, fail("exit code: 1\nstderr: first"))?.count)
        assertEquals(1, loop.record(sig, fail("exit code: 2\nstderr: second"))?.count)
        assertEquals(2, loop.record(sig, fail("exit code: 2\nstderr: second"))?.count)
    }


    @Test fun `previous_text guard names exact same-turn recovery`() {
        val hint = deterministicToolFailureHint(ToolResult(false,
            "Memory changed or previous_text is missing. Recall it again before updating.",
            error = ToolError("tool_error", ToolRetryability.AFTER_CHANGE)))
        assertTrue(hint != null)
        assertTrue(hint!!.contains("recall the exact memory"))
        assertTrue(hint.contains("verbatim into previous_text"))
        assertTrue(hint.contains("Do not create a duplicate"))
    }
}
