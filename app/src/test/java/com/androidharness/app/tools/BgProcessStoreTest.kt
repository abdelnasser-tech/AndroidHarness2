package com.androidharness.app.tools

import com.androidharness.app.data.BgProcessEntry
import com.androidharness.app.data.BgProcessStore
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BgProcessStoreTest {
    @Test fun `chat and workspace job scopes retain legacy records without mixing owners`() {
        val root = tmp.newFolder("workspace")
        val ctx = ToolContext(com.androidharness.app.workspace.FileFs(root), sessionId = "current")
        val entry = BgProcessEntry(1, "server", root.path, "log", ownerSessionId = "other")
        assertFalse(backgroundJobMatches(entry, "chat", ctx))
        assertTrue(backgroundJobMatches(entry, "chat", ctx.copy(sessionId = "other")))
        assertTrue(backgroundJobMatches(entry, "workspace", ctx))
        assertFalse(backgroundJobMatches(entry.copy(cwd = root.path + "-other"), "workspace", ctx))
        assertFalse(backgroundJobMatches(entry.copy(ownerSessionId = null), "chat", ctx))
        assertTrue(backgroundJobMatches(entry.copy(ownerSessionId = null), "all", ctx))
    }

    @Test fun `background monitor records success explicit failure exec and syntax error`() {
        val cases = listOf("echo hello; echo error >&2; exit 3" to 3,
            "echo done" to 0, "exec /bin/sh -c 'exit 7'" to 7, "if then" to 2)
        for ((command, expected) in cases) {
            val status = File(tmp.root, "job '${expected}.exit")
            val process = ProcessBuilder("/bin/sh", "-c", com.androidharness.app.data.backgroundCommand(command, status.path))
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(output, expected, process.exitValue())
            assertEquals(expected.toString(), status.readText().trim())
        }
    }

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `tail filters bare heartbeat ticks but keeps heartbeat sentences`() {
        val text = "tick1\nbg heartbeat 20\ntick2\nheartbeat 40/60\n" +
            "ERROR heartbeat failed: connection refused\ntick3\n[bg heartbeat 80]"
        assertEquals(
            "tick1\ntick2\nERROR heartbeat failed: connection refused\ntick3",
            com.androidharness.app.data.bgLogTailText(text, 4000, headTruncated = false),
        )
        assertTrue(com.androidharness.app.data.isBgHeartbeatLine("heartbeat"))
        assertFalse(com.androidharness.app.data.isBgHeartbeatLine("heartbeat: lost"))
    }

    @Test
    fun `log tail cut never splits a surrogate pair`() {
        val text = "x".repeat(10) + "😀" + "y".repeat(10)
        // A naive takeLast(11) would start on the emoji's low surrogate.
        val tail = com.androidharness.app.data.bgLogTailText(text, 11, headTruncated = true)
        assertFalse(tail.removePrefix("…\n").first().isLowSurrogate())
        assertEquals("", com.androidharness.app.data.bgLogTailText(text, 0, headTruncated = false))
    }

    @Test fun `explicit id matches regardless of scope or owner`() {
        val root = tmp.newFolder("workspace2")
        val ctx = ToolContext(com.androidharness.app.workspace.FileFs(root), sessionId = "current")
        val entry = BgProcessEntry(7, "server", "/elsewhere", "log", ownerSessionId = "other")
        assertFalse(backgroundJobMatches(entry, "chat", ctx))
        assertTrue(bgListMatches(entry, "chat", ctx, id = 7))
        assertFalse(bgListMatches(entry, "all", ctx, id = 8))
        assertFalse(bgListMatches(entry, "chat", ctx, id = null))
    }

    @Test fun `unverified jobs are not waitable`() {
        val entry = BgProcessEntry(1, "server", "/x", "log", source = "SHIZUKU")
        assertTrue(bgWaitable(entry, alive = true))
        assertFalse(bgWaitable(entry.copy(termination = "unverified"), alive = true))
        assertFalse(bgWaitable(entry, alive = false))
    }

    @Test fun `log tail budget is shared newest first`() {
        assertEquals(listOf(4000), bgLogTailAllocations(4000, 1))
        assertEquals(listOf(0, 0, 0, 0, 4000, 4000, 4000, 4000, 4000, 4000),
            bgLogTailAllocations(4000, 10))
        assertEquals(listOf(0, 0, 0), bgLogTailAllocations(0, 3))
        assertEquals(emptyList<Int>(), bgLogTailAllocations(4000, 0))
        assertTrue(bgLogTailAllocations(20_000, 100).sum() <= BG_LIST_LOG_BUDGET)
    }

    @Test fun `integer args accept numeric strings and reject garbage loudly`() {
        assertEquals(5, bgIntArg(buildJsonObject { put("id", 5) }, "id"))
        assertEquals(5, bgIntArg(buildJsonObject { put("id", "5") }, "id"))
        assertNull(bgIntArg(buildJsonObject { }, "id"))
        for (bad in listOf<kotlinx.serialization.json.JsonElement>(
            JsonPrimitive("five"), JsonPrimitive(1.5), JsonPrimitive(true),
            buildJsonObject { put("x", 1) },
        )) {
            try {
                bgIntArg(buildJsonObject { put("id", bad) }, "id")
                fail("expected ToolFailure for $bad")
            } catch (expected: ToolFailure) {
                assertTrue(expected.message!!.contains("id must be an integer"))
            }
        }
    }

    @Test fun `string args reject non-string JSON instead of coercing`() {
        assertEquals("all", bgStringArg(buildJsonObject { put("scope", "all") }, "scope"))
        try {
            bgStringArg(buildJsonObject { put("scope", 3) }, "scope")
            fail("expected ToolFailure")
        } catch (expected: ToolFailure) {
            assertTrue(expected.message!!.contains("scope must be a string"))
        }
    }

    @Test fun `registry write replaces existing file and leaves no temp`() {
        val file = File(tmp.root, "bg-processes.json")
        file.writeText("old")
        assertTrue(com.androidharness.app.data.writeBgRegistryAtomically(file, "new"))
        assertEquals("new", file.readText())
        assertFalse(File(tmp.root, "bg-processes.json.tmp").exists())
    }

    @Test fun `corrupt registry is quarantined not erased`() {
        val file = File(tmp.root, "bg-processes.json")
        file.writeText("{not json")
        val moved = com.androidharness.app.data.quarantineCorruptBgRegistry(file, 123L)
        assertEquals("bg-processes.json.corrupt-123", moved?.name)
        assertEquals("{not json", moved?.readText())
        assertFalse(file.exists())
        assertNull(com.androidharness.app.data.quarantineCorruptBgRegistry(file, 124L))
    }

    @Test fun `ssh start script chains success echo and list script guards missing id`() {
        val start = com.androidharness.app.workspace.sshJobStartScript(
            42, ".harness/ssh-jobs/42", "echo hi")
        assertTrue(start.contains("} && echo 'Remote job 42 started"))
        assertFalse(start.contains("}; echo 'Remote job"))
        val list = com.androidharness.app.workspace.sshJobListScript(
            id = 99, waitSeconds = 300, logTailChars = 4000)
        // Guard comes before the wait loop: a missing job fails fast.
        assertTrue(list.indexOf("No remote job with id 99") < list.indexOf("while"))
        assertTrue(list.contains("tail -c 4000"))
        val statusOnly = com.androidharness.app.workspace.sshJobListScript(
            id = null, waitSeconds = 0, logTailChars = 0)
        assertFalse(statusOnly.contains("tail -c"))
    }
}
