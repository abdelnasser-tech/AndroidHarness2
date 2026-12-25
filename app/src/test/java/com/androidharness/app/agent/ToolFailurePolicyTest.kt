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
}
