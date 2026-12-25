package com.androidharness.app.tools

import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class ToolErrorMessagesTest {
    @Test fun `curated terse failures gain a next step, classification prefixes kept`() {
        val missing = plainToolError("read_file", ToolFailure("Missing required argument: path"))
        assertTrue(missing, missing.startsWith("Missing required argument: path"))
        assertTrue(missing, "Next:" in missing)
        val notFound = plainToolError("file_info", ToolFailure("File does not exist: notes.md"))
        assertTrue(notFound, "does not exist" in notFound && "verify the path" in notFound)
        val notFile = plainToolError("read_file", ToolFailure("Not a file: src"))
        assertTrue(notFile, notFile.startsWith("Not a file:") && "list the directory" in notFile)
        // Already-actionable messages pass through unchanged.
        val good = "Every web search provider is turned off in Web search settings. Turn one on, or use web_fetch with a known URL."
        assertEquals(good, plainToolError("web_search", ToolFailure(good)))
    }

    @Test fun `raw exceptions map to plain cause and next step without codes`() {
        val cases = listOf(
            plainToolError("read_file", FileNotFoundException("/x/notes.md (No such file or directory)")),
            plainToolError("web_fetch", UnknownHostException("nope.invalid")),
            plainToolError("http_request", SocketTimeoutException("timeout")),
            plainToolError("http_request", ConnectException("Connection refused")),
            plainToolError("write_file", SecurityException("Permission denied")),
            plainToolError("shell", IOException("java.io.IOException: open failed: EACCES (Permission denied) errno=13")),
            plainToolError("grep", IllegalArgumentException("bad value")),
            plainToolError("browser_click", RuntimeException("android.view.ViewRootImpl\$CalledFromWrongThreadException: wrong thread")),
        )
        for (message in cases) {
            assertTrue(message, "Next:" in message)
            assertFalse(message, "Exception" in message)
            assertFalse(message, "errno" in message.lowercase())
            assertFalse(message, "EACCES" in message)
            assertFalse(message, "java." in message || "android." in message)
        }
        assertTrue(cases[0], "does not exist" in cases[0])
        assertTrue(cases[1], "did not resolve" in cases[1])
        assertTrue(cases[2], "timed out" in cases[2])
        assertTrue(cases[4], "Permission denied" in cases[4])
    }

    @Test fun `blank and detail-free failures still say what to do`() {
        assertTrue(plainToolError("shell", ToolFailure("")).contains("Next:"))
        assertTrue(plainToolError("shell", RuntimeException()).contains("Next:"))
        assertNull(sanitizedDetail(RuntimeException("12345")))
    }

    @Test fun `structured error infers typed code retryable next action and target`() {
        // Anchored producer shapes keep the class the bare text had,
        // instead of collapsing to generic tool_error.
        val notFile = structuredToolError(ToolFailure("Not a file: src/Main.kt"))
        assertEquals("not_a_file", notFile.code)
        assertEquals(ToolRetryability.AFTER_CHANGE, notFile.retryable)
        assertTrue(notFile.nextAction!!.contains("list the directory"))
        assertEquals("src/Main.kt", notFile.targetPath)
        val missing = structuredToolError(ToolFailure("Missing required argument: path"))
        assertEquals("missing_argument", missing.code)
        assertEquals(ToolRetryability.AFTER_CHANGE, missing.retryable)
        assertNotNull(missing.nextAction)
        assertNull(missing.targetPath)
        val denied = structuredToolError(ToolFailure("The user denied permission to run shell."))
        assertEquals("user_denied", denied.code)
        assertEquals(ToolRetryability.NEVER, denied.retryable)
        // Explicit producer fields win over defaults; code spelling folds.
        val explicit = structuredToolError(ToolFailure("boom", code = " Shell-Exit ",
            retryable = ToolRetryability.TRANSIENT, nextAction = "wait and retry smaller"))
        assertEquals("shell_exit", explicit.code)
        assertEquals(ToolRetryability.TRANSIENT, explicit.retryable)
        assertEquals("wait and retry smaller", explicit.nextAction)
        // Code named, typed fields unset: defaults fill in.
        val defaults = structuredToolError(ToolFailure("boom", code = "dns"))
        assertEquals(ToolRetryability.AFTER_CHANGE, defaults.retryable)
        assertTrue(defaults.nextAction!!.contains("device is online"))
        // Blank code is the generic class, never unclassifiable.
        assertEquals("tool_error", structuredToolError(ToolFailure("boom", code = "  ")).code)
        // Exception mapping carries target path where it named one.
        val fnf = structuredToolError(FileNotFoundException("/x/notes.md (No such file or directory)"))
        assertEquals("not_found", fnf.code)
        assertEquals("/x/notes.md", fnf.targetPath)
        val sock = structuredToolError(java.net.SocketException("Connection reset"))
        assertEquals("connect", sock.code)
        assertEquals(ToolRetryability.AFTER_CHANGE, sock.retryable)
    }

    @Test fun `structured twin leaves model facing bytes unchanged`() {
        val e = ToolFailure("Not a file: src")
        assertEquals(plainToolError("read_file", e), plainToolErrorResult("read_file", e).output)
        assertEquals("not_a_file", plainToolErrorResult("read_file", e).error?.code)
    }
}
