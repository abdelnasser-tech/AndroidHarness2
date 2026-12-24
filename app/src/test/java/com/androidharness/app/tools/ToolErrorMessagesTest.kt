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
}
