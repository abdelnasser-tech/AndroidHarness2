package com.androidharness.app.tools

import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogcatToolTest {

    private class FakeLogcatRunner(
        var response: LogcatRunResult = LogcatRunResult(ok = true, output = ""),
    ) : LogcatRunner {
        var lastQuery: LogcatQuery? = null

        override suspend fun runLogcat(query: LogcatQuery): LogcatRunResult {
            lastQuery = query
            return response
        }
    }

    private class StubWorkspace : WorkspaceFs {
        override val displayPath = "/test/workspace"
        override val shellRoot: File? = null
        override val isSaf: Boolean = false
        override fun resolve(path: String) = throw UnsupportedOperationException()
        override fun walk(path: String) = emptySequence<com.androidharness.app.workspace.FsNode>()
    }

    private val stubContext = ToolContext(workspace = StubWorkspace())

    @Test fun `large requests report the cap and invalid levels never become verbose`() = runBlocking {
        val runner = FakeLogcatRunner(LogcatRunResult(ok = true, output = "one log line"))
        val tool = ReadLogcatTool(runner = runner)
        val output = tool.execute(buildJsonObject { put("lines", 5000) }, stubContext).output
        assertEquals(1000, runner.lastQuery?.lines)
        assertTrue(output, output.contains("Requested 5000 lines; limited to 1000"))
        for (input in listOf(buildJsonObject { put("level", "Z") }, buildJsonObject { put("lines", 0) })) {
            try { tool.execute(input, stubContext); org.junit.Assert.fail("Invalid argument accepted") }
            catch (e: ToolFailure) { assertTrue(e.message.orEmpty().contains("Invalid log level") || e.message.orEmpty().contains("greater than 0")) }
        }
    }

    @Test
    fun `tool metadata is correct and read-only`() {
        val tool = ReadLogcatTool()
        assertEquals("read_logcat", tool.name)
        assertTrue(tool.isReadOnly)
        assertTrue(tool.parametersSchema.containsKey("properties"))
    }

    @Test
    fun `default arguments execute with expected query parameters`() = runBlocking {
        val runner = FakeLogcatRunner(
            response = LogcatRunResult(ok = true, output = "09-03 12:00:00.000 123 123 I TestTag: Hello logcat\n"),
        )
        val tool = ReadLogcatTool(runner = runner)

        val res = tool.execute(buildJsonObject {}, stubContext)
        assertTrue(res.ok)
        assertTrue(res.output.contains("Hello logcat"))

        val query = runner.lastQuery
        assertEquals(100, query?.lines)
        assertEquals("V", query?.level)
        assertEquals(null, query?.tag)
        assertEquals(null, query?.packageName)
        assertEquals(null, query?.filter)
    }

    @Test
    fun `level parsing maps uppercase and common aliases`() = runBlocking {
        val runner = FakeLogcatRunner(
            response = LogcatRunResult(ok = true, output = "09-03 12:00:00.000 123 123 E Crash: NullPointerException\n"),
        )
        val tool = ReadLogcatTool(runner = runner)

        val res = tool.execute(
            buildJsonObject {
                put("level", "error")
                put("lines", 50)
                put("tag", "Crash")
            },
            stubContext,
        )

        assertTrue(res.ok)
        assertEquals(50, runner.lastQuery?.lines)
        assertEquals("E", runner.lastQuery?.level)
        assertEquals("Crash", runner.lastQuery?.tag)
    }

    @Test
    fun `filter trims output to matching lines`() = runBlocking {
        val logData = """
            09-03 12:00:00.000 123 123 D TagA: line 1
            09-03 12:00:01.000 123 123 E TagB: FATAL EXCEPTION happened
            09-03 12:00:02.000 123 123 I TagC: line 3
        """.trimIndent()
        val runner = FakeLogcatRunner(response = LogcatRunResult(ok = true, output = logData))
        val tool = ReadLogcatTool(runner = runner)

        val res = tool.execute(
            buildJsonObject {
                put("filter", "fatal exception")
            },
            stubContext,
        )

        assertTrue(res.ok)
        assertTrue(res.output.contains("FATAL EXCEPTION"))
        assertFalse(res.output.contains("line 1"))
        assertFalse(res.output.contains("line 3"))
    }

    @Test
    fun `package filtering matches process pid when resolved`() = runBlocking {
        val logData = "09-03 12:00:01.000 456 456 E AndroidRuntime: crash\n"
        val runner = FakeLogcatRunner(
            response = LogcatRunResult(ok = true, output = logData, pid = "456"),
        )
        val tool = ReadLogcatTool(runner = runner)

        val res = tool.execute(
            buildJsonObject {
                put("package_name", "com.androidharness.app")
            },
            stubContext,
        )

        assertTrue(res.ok)
        assertTrue(res.output.contains("[filtered by PID 456 for package com.androidharness.app]"))
        assertTrue(res.output.contains("crash"))
    }

    @Test
    fun `package filtering matches text occurrences when pid cannot be resolved`() = runBlocking {
        val logData = """
            09-03 12:00:01.000 100 100 I System: Unrelated line
            09-03 12:00:02.000 101 101 I ActivityManager: Start proc 123:com.example.test/u0a123
        """.trimIndent()
        val runner = FakeLogcatRunner(
            response = LogcatRunResult(ok = true, output = logData, pid = null),
        )
        val tool = ReadLogcatTool(runner = runner)

        val res = tool.execute(
            buildJsonObject {
                put("package_name", "com.example.test")
            },
            stubContext,
        )

        assertTrue(res.ok)
        assertTrue(res.output.contains("[package com.example.test is not currently running; matched text occurrences]"))
        assertTrue(res.output.contains("com.example.test"))
        assertFalse(res.output.contains("Unrelated line"))
    }

    @Test
    fun `runner failure propagates failure output`() = runBlocking {
        val runner = FakeLogcatRunner(
            response = LogcatRunResult(ok = false, output = "logcat: unknown buffer 'invalid'"),
        )
        val tool = ReadLogcatTool(runner = runner)

        val res = tool.execute(
            buildJsonObject {
                put("buffer", "invalid")
            },
            stubContext,
        )

        assertFalse(res.ok)
        assertEquals("logcat: unknown buffer 'invalid'", res.output)
    }

    @Test
    fun `buildLogcatArgs without filters uses direct logcat with -d and -t`() {
        val runner = DefaultLogcatRunner(null)
        val query = LogcatQuery(lines = 50, level = "V")
        val args = runner.buildLogcatArgs(query, pid = null)
        assertEquals(listOf("/system/bin/logcat", "-d", "-t", "50"), args)
    }

    @Test
    fun `buildLogcatArgs with tag uses shell pipeline with tail and filterspec`() {
        val runner = DefaultLogcatRunner(null)
        val query = LogcatQuery(lines = 25, level = "V", tag = "StressTest3")
        val args = runner.buildLogcatArgs(query, pid = null)
        assertEquals("/system/bin/sh", args[0])
        assertEquals("-c", args[1])
        assertTrue(args[2].contains("tail -n \"\$lines\""))
        assertEquals("_", args[3])
        assertEquals("25", args[4])
        assertEquals("", args[5])
        assertEquals("", args[6])
        assertEquals("/system/bin/logcat", args[7])
        assertEquals("-d", args[8])
        assertEquals("StressTest3:V", args[9])
        assertEquals("*:S", args[10])
    }

    @Test
    fun `buildLogcatArgs with filter uses shell pipeline with grep and tail`() {
        val runner = DefaultLogcatRunner(null)
        val query = LogcatQuery(lines = 100, level = "V", filter = "fresh-marker")
        val args = runner.buildLogcatArgs(query, pid = null)
        assertEquals("/system/bin/sh", args[0])
        assertEquals("-c", args[1])
        assertTrue(args[2].contains("grep -F -i -- \"\$f1\""))
        assertEquals("_", args[3])
        assertEquals("100", args[4])
        assertEquals("fresh-marker", args[5])
        assertEquals("", args[6])
        assertEquals("/system/bin/logcat", args[7])
        assertEquals("-d", args[8])
    }

    @Test
    fun `buildLogcatArgs with level above verbose uses shell pipeline with tail and level filterspec`() {
        val runner = DefaultLogcatRunner(null)
        val query = LogcatQuery(lines = 100, level = "W", buffer = "system")
        val args = runner.buildLogcatArgs(query, pid = null)
        assertEquals("/system/bin/sh", args[0])
        assertEquals("-c", args[1])
        assertTrue(args[2].contains("tail -n \"\$lines\""))
        assertEquals("_", args[3])
        assertEquals("100", args[4])
        assertEquals("", args[5])
        assertEquals("", args[6])
        assertEquals("/system/bin/logcat", args[7])
        assertEquals("-d", args[8])
        assertEquals("-b", args[9])
        assertEquals("system", args[10])
        assertEquals("*:W", args[11])
    }

    // --- 4.1-101 exit honesty: per-stage pipeline status ---

    private fun fakeBinDir(
        logcatExit: Int = 0, grepExit: Int? = null, tailExit: Int? = null,
    ): File? {
        val realGrep = listOf("/usr/bin/grep", "/bin/grep").firstOrNull { File(it).exists() }
            ?: return null
        val realTail = listOf("/usr/bin/tail", "/bin/tail").firstOrNull { File(it).exists() }
            ?: return null
        val dir = java.nio.file.Files.createTempDirectory("fake-logcat-bin").toFile()
        fun script(name: String, body: String) =
            File(dir, name).apply { writeText(body); setExecutable(true) }
        script("logcat", "#!/bin/sh\n" +
            "printf '%s\n' 'I Tag: needle com.example.app' 'I Tag: other line'\n" +
            "exit $logcatExit\n")
        script("grep", "#!/bin/sh\n\"$realGrep\" \"\$@\"; code=\$?\n" +
            "exit ${grepExit?.toString() ?: "\$code"}\n")
        script("tail", "#!/bin/sh\n\"$realTail\" \"\$@\"; code=\$?\n" +
            "exit ${tailExit?.toString() ?: "\$code"}\n")
        return dir
    }

    private fun runPipeline(query: LogcatQuery, binDir: File): LocalProcessResult {
        val bash = File("/bin/bash").takeIf { it.exists() }
            ?: org.junit.Assume.assumeTrue("no bash", false).let { error("unreachable") }
        val args = DefaultLogcatRunner(null).buildLogcatArgs(query, pid = null, binDir = binDir.path)
            .toMutableList().also { it[0] = bash.path }
        return runLocalProcessBounded(args, timeoutMs = 5_000, maxChars = 10_000)
    }

    private fun verdictOf(run: LocalProcessResult): LogcatRunResult = logcatRunResult(
        exitCode = run.exitCode ?: -1, timedOut = run.timedOut,
        stdout = run.stdout, stderr = run.stderr,
        pid = null, pidProblem = null, tierNote = null, expectedPipeline = true)

    @Test fun `grep no-match is informational, other stage failures are partial`() {
        val bin = fakeBinDir() ?: return
        // grep exit 1: no matches, still ok, marker names every stage.
        val noMatch = runPipeline(LogcatQuery(100, "V", filter = "absent-xyz"), bin)
        assertEquals(noMatch.stderr, 0, noMatch.exitCode)
        assertTrue(noMatch.stderr, noMatch.stderr.contains("logcat:0 grep:1 tail:0"))
        assertTrue(verdictOf(noMatch).ok)
        // Matching grep: ok and output survives.
        val match = runPipeline(LogcatQuery(100, "V", filter = "needle"), bin)
        assertEquals(0, match.exitCode)
        assertTrue(verdictOf(match).ok)
        assertTrue(match.stdout, match.stdout.contains("needle"))
        assertFalse(match.stdout.contains("other line"))
    }

    @Test fun `grep error logcat failure and tail failure each fail per-stage`() {
        val query = LogcatQuery(100, "V", filter = "needle")
        val grepError = runPipeline(query, fakeBinDir(grepExit = 2) ?: return)
        assertEquals(grepError.stderr, 2, grepError.exitCode)
        val grepVerdict = verdictOf(grepError)
        assertFalse(grepVerdict.ok)
        assertTrue(grepVerdict.output, grepVerdict.output.contains("grep=2"))
        assertTrue(grepVerdict.output.contains("[partial:"))

        val logcatError = runPipeline(query, fakeBinDir(logcatExit = 3) ?: return)
        assertEquals(logcatError.stderr, 3, logcatError.exitCode)
        val logcatVerdict = verdictOf(logcatError)
        assertFalse(logcatVerdict.ok)
        assertTrue(logcatVerdict.output, logcatVerdict.output.contains("logcat=3"))

        val tailError = runPipeline(query, fakeBinDir(tailExit = 1) ?: return)
        assertEquals(tailError.stderr, 1, tailError.exitCode)
        val tailVerdict = verdictOf(tailError)
        assertFalse(tailVerdict.ok)
        assertTrue(tailVerdict.output, tailVerdict.output.contains("tail=1"))
    }

    @Test fun `second grep no-match is informational, first grep error is not`() {
        val bin = fakeBinDir() ?: return
        val secondNoMatch = runPipeline(
            LogcatQuery(100, "V", filter = "needle", packageName = "com.absent.app"), bin)
        assertEquals(secondNoMatch.stderr, 0, secondNoMatch.exitCode)
        assertTrue(secondNoMatch.stderr,
            secondNoMatch.stderr.contains("logcat:0 grep:0 grep:1 tail:0"))
        assertTrue(verdictOf(secondNoMatch).ok)
        // Tag-only pipeline has no grep stage.
        val tagOnly = runPipeline(LogcatQuery(100, "V", tag = "Tag"), bin)
        assertTrue(tagOnly.stderr, tagOnly.stderr.contains("logcat:0 tail:0"))
        assertTrue(verdictOf(tagOnly).ok)
    }

    @Test fun `pidof exit handling separates running not-running and unknown`() {
        assertEquals("456", logcatPidofVerdict(0, false, "456\n", "").pid)
        val notRunning = logcatPidofVerdict(1, false, "", "")
        assertEquals(null, notRunning.pid)
        assertEquals(null, notRunning.problem)
        for (verdict in listOf(
            logcatPidofVerdict(2, false, "", "pidof: bad option"),
            logcatPidofVerdict(127, false, "", ""),
            logcatPidofVerdict(0, false, "", ""),
            logcatPidofVerdict(1, false, "456", ""),
            logcatPidofVerdict(-1, true, "", ""),
        )) {
            assertEquals(null, verdict.pid)
            assertTrue(verdict.problem.orEmpty(),
                verdict.problem.orEmpty().contains("package PID unknown"))
        }
    }

    @Test fun `missing stage marker and timeout are partial, stderr is kept`() {
        val missing = logcatRunResult(
            exitCode = 0, timedOut = false, stdout = "line", stderr = "",
            pid = null, pidProblem = null, tierNote = null, expectedPipeline = true)
        assertFalse(missing.ok)
        assertTrue(missing.output, missing.output.contains("stage status unknown"))
        val timedOut = logcatRunResult(
            exitCode = 0, timedOut = true, stdout = "line",
            stderr = "logcat: permission denied",
            pid = null, pidProblem = null, tierNote = null, expectedPipeline = false)
        assertFalse(timedOut.ok)
        assertTrue(timedOut.output, timedOut.output.contains("timed out"))
        assertTrue(timedOut.output, timedOut.output.contains("permission denied"))
        assertTrue(timedOut.output, timedOut.output.contains("line"))
        // Direct (no pipeline) success needs no marker; truncation is noted, not silent.
        val direct = logcatRunResult(
            exitCode = 0, timedOut = false, stdout = "line", stderr = "",
            pid = null, pidProblem = null, tierNote = null,
            expectedPipeline = false, captureTruncated = true)
        assertTrue(direct.ok)
        assertTrue(direct.tierNote.orEmpty(), direct.tierNote.orEmpty().contains("capped"))
        // Unknown PID alone makes an otherwise clean run partial.
        val pidUnknown = logcatRunResult(
            exitCode = 0, timedOut = false, stdout = "line",
            stderr = "$LOGCAT_STAGE_MARKER logcat:0 grep:0 tail:0",
            pid = null, pidProblem = "pidof exited 2; package PID unknown",
            tierNote = null, expectedPipeline = true)
        assertFalse(pidUnknown.ok)
        assertTrue(pidUnknown.output, pidUnknown.output.contains("package PID unknown"))
        assertFalse(pidUnknown.output.contains(LOGCAT_STAGE_MARKER))
    }

    @Test fun `local process drains both streams past the cap and destroys on timeout`() {
        val sh = File("/bin/sh").takeIf { it.exists() } ?: return
        val chatty = runLocalProcessBounded(
            listOf(sh.path, "-c",
                "i=0; while [ \$i -lt 2000 ]; do echo stdout-line-\$i; " +
                    "echo stderr-line-\$i >&2; i=\$((i+1)); done; exit 3"),
            timeoutMs = 10_000, maxChars = 1_000)
        assertEquals(3, chatty.exitCode)
        assertFalse(chatty.timedOut)
        assertEquals(1_000, chatty.stdout.length)
        assertEquals(1_000, chatty.stderr.length)
        assertTrue(chatty.stdoutTruncated)
        assertTrue(chatty.stderrTruncated)
        val started = System.currentTimeMillis()
        val hung = runLocalProcessBounded(
            listOf(sh.path, "-c", "echo before; sleep 30"),
            timeoutMs = 300, maxChars = 1_000)
        assertTrue(hung.timedOut)
        assertEquals(null, hung.exitCode)
        assertTrue(hung.stdout, hung.stdout.contains("before"))
        assertTrue("destroy was not bounded",
            System.currentTimeMillis() - started < 5_000)
    }
}
