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

    @Test fun `bg wait is checkpoint capped with loud note`() {
        assertEquals(90, bgEffectiveWaitSeconds(300))
        assertEquals(60, bgEffectiveWaitSeconds(60))
        assertEquals(0, bgEffectiveWaitSeconds(null))
        assertEquals(0, bgEffectiveWaitSeconds(-5))
        val note = bgWaitCapNote(300, 90)!!
        assertTrue(note, note.contains("capped to a 90s checkpoint"))
        assertTrue(note, note.contains("not a 300s blind wait"))
        assertTrue(note, note.contains("re-wait 30-60s"))
        assertNull(bgWaitCapNote(60, 60))
        assertTrue(bgWaitCapNote(-5, 0)!!.contains("clamped to 0"))
    }

    @Test fun `bg wait heartbeat tracks growth rotation and stall`() {
        val heartbeat = BgWaitHeartbeat(startedAtMs = 0L)
        heartbeat.sample(listOf(BgLogSample(1, 100L, 1_000L, 0L)), nowMs = 0L)
        assertEquals(0L, heartbeat.growthBytes)
        assertFalse(heartbeat.stalled(44_000L))
        assertTrue(heartbeat.stalled(45_000L))
        // Growth is activity and resets the stall clock.
        heartbeat.sample(listOf(BgLogSample(1, 350L, 10_000L, 0L)), nowMs = 10_000L)
        assertEquals(250L, heartbeat.growthBytes)
        assertFalse(heartbeat.stalled(54_000L))
        // Rotation shrink plus dropped bytes is progress, not a stall.
        heartbeat.sample(listOf(BgLogSample(1, 120L, 20_000L, 500L)), nowMs = 20_000L)
        assertEquals(750L, heartbeat.growthBytes)
        assertEquals(120L, heartbeat.totalLogBytes)
        assertFalse(heartbeat.stalled(64_000L))
        assertTrue(heartbeat.stalled(65_000L))
        assertEquals(45L, heartbeat.silentSeconds(65_000L))
    }

    @Test fun `bg wait result note warns against racing a running job`() {
        val heartbeat = BgWaitHeartbeat(startedAtMs = 0L)
        heartbeat.sample(listOf(BgLogSample(1, 100L, 1_000L, 0L)), nowMs = 0L)
        heartbeat.sample(listOf(BgLogSample(1, 600L, 90_000L, 0L)), nowMs = 90_000L)
        val active = bgWaitResultNote(
            waitedSeconds = 90, requestedWait = 300, effectiveWait = 90,
            noMatchingJob = false, stillRunning = true, unknown = false,
            stallSuspected = false, heartbeat = heartbeat, nowMs = 92_000L)
        assertTrue(active, active.contains("waited 90s of requested 300s (checkpoint cap)"))
        assertTrue(active, active.contains("log +500 bytes during wait"))
        assertTrue(active, active.contains("(active)"))
        assertTrue(active, active.contains("do not verify or mutate state"))
        assertTrue(active, active.contains("wait again 30-60s"))
        val stalled = bgWaitResultNote(
            waitedSeconds = 46, requestedWait = 300, effectiveWait = 90,
            noMatchingJob = false, stillRunning = true, unknown = false,
            stallSuspected = true, heartbeat = heartbeat, nowMs = 136_000L)
        assertTrue(stalled, stalled.contains("no log growth for 46s"))
        assertTrue(stalled, stalled.contains("possible stall or silent phase"))
        val finished = bgWaitResultNote(
            waitedSeconds = 12, requestedWait = 60, effectiveWait = 60,
            noMatchingJob = false, stillRunning = false, unknown = false,
            stallSuspected = false, heartbeat = heartbeat, nowMs = 92_000L)
        assertTrue(finished, finished.contains("finished, log +500 bytes"))
        assertFalse(finished, finished.contains("do not verify"))
        // SSH text warning: running/daemonized only, never unverified.
        assertEquals(BG_STILL_RUNNING_WARNING,
            bgRemoteStillRunningWarning("[7] running\nlog"))
        assertEquals(BG_STILL_RUNNING_WARNING,
            bgRemoteStillRunningWarning("[7] daemonized: launcher exited 0"))
        assertNull(bgRemoteStillRunningWarning("[7] daemonized?: launcher exited 0"))
        assertNull(bgRemoteStillRunningWarning("[7] exited 0"))
    }

    @Test fun `ssh bg wait returns early on no log growth with heartbeat`() {
        val dir = sshJobDir(888).apply {
            File(this, "pid").writeText(File("/proc/self").canonicalFile.name + "\n")
            File(this, "output.log").writeText("started\n")
        }
        assertTrue(dir.exists())
        val output = runSshList(com.androidharness.app.workspace.sshJobListScript(
            id = 888, waitSeconds = 30, logTailChars = 4000, stallSeconds = 2))
        assertTrue(output, output.contains("[waited 2s; log bytes 8 -> 8"))
        assertTrue(output, output.contains("no log growth for 2s"))
        assertTrue(output, output.contains("possible stall or silent phase"))
        assertTrue(output, output.contains("[888] running"))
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
        assertTrue(list.contains("tail -c \$alloc"))
        assertTrue(list.contains("budget=24000"))
        val statusOnly = com.androidharness.app.workspace.sshJobListScript(
            id = null, waitSeconds = 0, logTailChars = 0)
        assertFalse(statusOnly.contains("tail -c \$alloc"))
    }

    @Test fun `log rotation keeps marker head and tail and accumulates dropped bytes`() {
        val log = File(tmp.root, "1-test.log")
        val head = "FIRST-LINE\n" + "h".repeat(2000) + "\n"
        val tail = "t".repeat(2000) + "\nLAST-LINE\n"
        log.writeText(head + "m".repeat(6000) + "\n" + tail)
        val rotation = com.androidharness.app.data.rotateBgLogIfNeeded(
            log, capBytes = 4096, keepBytes = 2048, headBytes = 512)!!
        val text = log.readText()
        assertTrue(text.lineSequence().first().startsWith("[log rotated: dropped "))
        assertEquals(rotation.droppedTotalBytes,
            com.androidharness.app.data.bgLogDroppedBytes(text.lineSequence().first()))
        assertTrue(text.contains("FIRST-LINE"))
        assertTrue(text.contains("LAST-LINE"))
        assertTrue(text.contains("[log rotated: middle dropped]"))
        assertTrue(log.length() <= 2048 + 256)
        // Under the cap now: no second rotation, file untouched.
        assertNull(com.androidharness.app.data.rotateBgLogIfNeeded(
            log, capBytes = 4096, keepBytes = 2048, headBytes = 512))
        // Grow past the cap again: dropped total accumulates.
        log.appendText("x".repeat(6000) + "\nNEW-LAST\n")
        val second = com.androidharness.app.data.rotateBgLogIfNeeded(
            log, capBytes = 4096, keepBytes = 2048, headBytes = 512)!!
        assertTrue(second.droppedTotalBytes > rotation.droppedTotalBytes)
        assertTrue(log.readText().contains("NEW-LAST"))
        assertNull(com.androidharness.app.data.bgLogRotationNotice("ordinary first line"))
    }

    @Test fun `quarantine and orphan pruning respect retention and referenced logs`() {
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000
        val oldQuarantine = File(tmp.root, "bg-processes.json.corrupt-1").apply {
            writeText("x"); setLastModified(now - 31 * day) }
        val newQuarantine = File(tmp.root, "bg-processes.json.corrupt-2").apply {
            writeText("x"); setLastModified(now - day) }
        val notes = com.androidharness.app.data.pruneQuarantinedBgRegistries(tmp.root, now)
        assertEquals(1, notes.size)
        assertFalse(oldQuarantine.exists()); assertTrue(newQuarantine.exists())

        val dir = tmp.newFolder("bg")
        val referenced = File(dir, "1-abc.log").apply {
            writeText("x"); setLastModified(now - 30 * day) }
        val orphan = File(dir, "2-def.log").apply {
            writeText("x"); setLastModified(now - 8 * day) }
        val recentOrphan = File(dir, "3-ghi.log").apply {
            writeText("x"); setLastModified(now - day) }
        val userFile = File(dir, "notes.log").apply {
            writeText("x"); setLastModified(now - 30 * day) }
        val orphanNotes = com.androidharness.app.data.pruneOrphanedBgLogs(
            dir, setOf(referenced.canonicalPath), now)
        assertEquals(1, orphanNotes.size)
        assertTrue(referenced.exists()); assertFalse(orphan.exists())
        assertTrue(recentOrphan.exists()); assertTrue(userFile.exists())
    }

    @Test fun `in-shell monitor caps a running job log and appends still land`() {
        val log = File(tmp.root, "9-test.log").apply { createNewFile() }
        val status = File(tmp.root, "9-test.log.exit")
        val command = "printf '%s\\n' 'FIRST-LINE'; i=0; " +
            "while [ \$i -lt 300 ]; do printf 'filler-%s-xxxxxxxxxxxxxxxxxxxxxxxx\\n' \$i; " +
            "i=\$((i+1)); done; sleep 3; echo LAST-LINE"
        val process = ProcessBuilder("/bin/sh", "-c",
            com.androidharness.app.data.backgroundCommand(command, status.path,
                logPath = log.path, logCapBytes = 4096, logKeepBytes = 2048,
                logHeadBytes = 512, rotatePollSeconds = 1))
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .redirectErrorStream(true).start()
        assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        assertEquals("0", status.readText().trim())
        val text = log.readText()
        assertTrue(text, text.lineSequence().first().startsWith("[log rotated: dropped "))
        assertTrue(text.contains("FIRST-LINE"))
        // Written after rotation through the O_APPEND fd: must be at EOF,
        // not lost and not behind a sparse hole.
        assertTrue(text.trimEnd().endsWith("LAST-LINE"))
        assertTrue("log size ${log.length()}", log.length() <= 2048 + 512)
    }

    @Test fun `generated monitor shell is posix and probes its tools`() {
        val script = com.androidharness.app.data.backgroundCommand(
            "echo hi", "/tmp/job.log.exit", logPath = "/tmp/job.log")
        // mksh/toybox hardening: no bashisms, no sed, no tr \t dependence,
        // stat size with wc fallback, tool probes before any truncation.
        for (bashism in listOf("[[", "local ", "function ", "sed ", "tr -d ' \\t'")) {
            assertFalse("bashism/tool dependence: $bashism", script.contains(bashism))
        }
        for (pin in listOf("stat -c %s", "stat -f %z", "command -v sleep",
            "command -v \"\$_c\"", "harness_bg_holders", "grep -F -e \" -> \$1\"",
            ".daemon", "pwd -P")) {
            assertTrue("missing pin: $pin", script.contains(pin))
        }
        val scripts = listOf(script,
            com.androidharness.app.workspace.sshJobListScript(id = 1, waitSeconds = 5, logTailChars = 100),
            com.androidharness.app.workspace.sshJobStopScript(".harness/ssh-jobs/1"))
        for (generated in scripts) {
            val check = ProcessBuilder("/bin/sh", "-n", "-c", generated)
                .redirectErrorStream(true).start()
            val output = check.inputStream.bufferedReader().readText()
            assertTrue(check.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(output, 0, check.exitValue())
        }
        // Daemonized with a fresh heartbeat is waitable; stale is not.
        val entry = BgProcessEntry(1, "server", "/x", "log", source = "SHIZUKU")
        assertTrue(bgWaitable(entry.copy(termination = "daemonized"), alive = true))
        assertFalse(bgWaitable(entry.copy(termination = "daemonized-unverified"), alive = true))
    }

    @Test fun `daemonized job keeps monitor and marker until daemon ends`() {
        val log = File(tmp.root, "10-test.log").apply { createNewFile() }
        val status = File(tmp.root, "10-test.log.exit")
        val marker = File(tmp.root, "10-test.log.daemon")
        val process = ProcessBuilder("/bin/sh", "-c",
            com.androidharness.app.data.backgroundCommand(
                "(sleep 4; echo DAEMON-DONE) & echo launcher; exit 0",
                status.path, logPath = log.path, rotatePollSeconds = 1))
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .redirectErrorStream(true).start()
        // Launcher exits immediately; the daemon child still holds the log.
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        assertEquals("0", status.readText().trim())
        val markerDeadline = System.currentTimeMillis() + 5_000
        while (!marker.exists() && System.currentTimeMillis() < markerDeadline) Thread.sleep(100)
        assertTrue("daemon marker should appear while daemon holds log", marker.exists())
        // Marker is removed once the daemon ends and releases the log.
        val endDeadline = System.currentTimeMillis() + 15_000
        while (marker.exists() && System.currentTimeMillis() < endDeadline) Thread.sleep(200)
        assertFalse("daemon marker should be removed after daemon ends", marker.exists())
        val text = log.readText()
        assertTrue(text, text.contains("launcher"))
        assertTrue(text, text.contains("DAEMON-DONE"))
    }

    @Test fun `monitor without tools leaves oversized log intact`() {
        val log = File(tmp.root, "11-test.log")
        log.writeText("ORIGINAL\n" + "x".repeat(8000) + "\nEND\n")
        val status = File(tmp.root, "11-test.log.exit")
        val builder = ProcessBuilder("/bin/sh", "-c",
            com.androidharness.app.data.backgroundCommand(
                "echo hi", status.path, logPath = log.path,
                logCapBytes = 4096, logKeepBytes = 2048, logHeadBytes = 512,
                rotatePollSeconds = 1))
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .redirectErrorStream(true)
        // No stat/wc/head/tail/cat/sleep on PATH: rotation must abort
        // before truncating, and the monitor must not spin.
        builder.environment()["PATH"] = "/nonexistent"
        val process = builder.start()
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        assertEquals("0", status.readText().trim())
        val text = log.readText()
        assertTrue(text.take(100), text.startsWith("ORIGINAL\n"))
        assertTrue(text.contains("END"))
        assertFalse(text.contains("[log rotated:"))
    }

    @Test fun `orphaned daemon marker is pruned with other bg files`() {
        val now = System.currentTimeMillis()
        val dir = tmp.newFolder("bg-daemon")
        val marker = File(dir, "5-abc.log.daemon").apply {
            writeText("daemonized\n"); setLastModified(now - 8L * 24 * 60 * 60 * 1000) }
        val notes = com.androidharness.app.data.pruneOrphanedBgLogs(dir, emptySet(), now)
        assertEquals(1, notes.size)
        assertFalse(marker.exists())
    }

    @Test fun `ssh list reports daemonized fresh and stale and stop kills holder`() {
        val fresh = sshJobDir(777).apply {
            File(this, "pid").writeText("4194303\n")
            File(this, "exit").writeText("0\n")
            File(this, "output.log").writeText("launcher\n")
            File(this, "output.log.daemon").writeText("daemonized\n") }
        val output = runSshList(com.androidharness.app.workspace.sshJobListScript(
            id = 777, waitSeconds = 0, logTailChars = 4000))
        assertTrue(output, output.contains("[777] daemonized: launcher exited 0"))
        assertTrue(output, output.contains("a process still holds the log"))
        assertTrue(fresh.exists())
        // Stale heartbeat: may have ended, never plain exited/running.
        File(fresh, "output.log.daemon")
            .setLastModified(System.currentTimeMillis() - 10 * 60_000L)
        val stale = runSshList(com.androidharness.app.workspace.sshJobListScript(
            id = 777, waitSeconds = 0, logTailChars = 4000))
        assertTrue(stale, stale.contains("[777] daemonized?: launcher exited 0"))
        // Stop signals the daemon holding the log, not the dead launcher.
        val log = File(fresh, "output.log")
        val daemon = ProcessBuilder("/bin/sh", "-c", "exec sleep 30")
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .redirectErrorStream(true).start()
        try {
            val stop = ProcessBuilder("/bin/sh", "-c",
                com.androidharness.app.workspace.sshJobStopScript(".harness/ssh-jobs/777"))
                .directory(tmp.root).redirectErrorStream(true).start()
            val stopOutput = stop.inputStream.bufferedReader().readText()
            assertTrue(stop.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(stopOutput, 0, stop.exitValue())
            assertTrue(stopOutput, stopOutput.contains("daemonized log holder"))
            assertTrue("daemon should be stopped",
                daemon.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            daemon.destroyForcibly()
        }
    }

    private fun sshJobDir(id: Int): File =
        File(tmp.root, ".harness/ssh-jobs/$id").apply { mkdirs() }

    private fun runSshList(script: String): String {
        val process = ProcessBuilder("/bin/sh", "-c", script)
            .directory(tmp.root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(output, 0, process.exitValue())
        return output
    }

    @Test fun `ssh list prunes stale jobs rotates finished logs and keeps running`() {
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000
        val oldExited = sshJobDir(111).apply {
            File(this, "exit").apply { writeText("0\n"); setLastModified(now - 8 * day) }
            File(this, "output.log").writeText("old\n") }
        val recentExited = sshJobDir(222).apply {
            File(this, "exit").writeText("3\n")
            File(this, "output.log").writeText("recent output\n") }
        val dead = sshJobDir(333).apply {
            File(this, "pid").apply { writeText("4194303\n"); setLastModified(now - 2 * day) }
            File(this, "output.log").writeText("dead\n") }
        val orphan = sshJobDir(444).apply {
            File(this, "run.sh").writeText("echo hi\n")
            setLastModified(now - 2 * day) }
        val running = sshJobDir(555).apply {
            File(this, "pid").apply {
                // java.lang.ProcessHandle is not in the Android API surface
                // these tests compile against; /proc/self resolves to
                // /proc/<pid> of this test JVM (the test already assumes a
                // Linux host: it runs the script via /bin/sh).
                val selfPid = File("/proc/self").canonicalFile.name
                assertTrue("self pid $selfPid", selfPid.toIntOrNull() != null)
                writeText("$selfPid\n")
                setLastModified(now - 2 * day) }
            File(this, "output.log").writeText("running output\n") }
        val bigLog = sshJobDir(666).apply {
            File(this, "exit").writeText("0\n")
            File(this, "output.log").writeText(
                "BIG-FIRST\n" + "y".repeat(1_100_000) + "\nBIG-LAST\n") }
        val notOurs = File(tmp.root, ".harness/ssh-jobs/keepme").apply {
            mkdirs(); setLastModified(now - 30 * day) }

        val output = runSshList(com.androidharness.app.workspace.sshJobListScript(
            id = null, waitSeconds = 0, logTailChars = 4000))
        assertTrue(output, output.contains("[pruned remote job 111: exited over 7 days ago]"))
        assertTrue(output, output.contains("pruned remote job 333: dead pid 4194303"))
        assertTrue(output, output.contains("[pruned remote job 444: orphaned job dir"))
        assertFalse(oldExited.exists()); assertFalse(dead.exists()); assertFalse(orphan.exists())
        assertTrue(recentExited.exists()); assertTrue(running.exists()); assertTrue(notOurs.exists())
        assertTrue(output, output.contains("[222] exited 3"))
        assertTrue(output, output.contains("[555] running"))
        // Finished oversized log rotated in place with disclosure.
        val rotated = File(bigLog, "output.log")
        assertTrue(rotated.readLines().first().startsWith("[log rotated: dropped "))
        assertTrue(rotated.length() <= 524_288 + 512)
        assertTrue(output, output.contains("[log rotated: dropped "))
    }

    @Test fun `ssh list prunes exited beyond retained count and never the requested id`() {
        val now = System.currentTimeMillis()
        val dirs = listOf(11, 22, 33).mapIndexed { index, id ->
            sshJobDir(id).apply {
                File(this, "exit").writeText("0\n")
                File(this, "output.log").writeText("job $id\n")
                setLastModified(now - (index + 1) * 60_000L) } }
        val output = runSshList(com.androidharness.app.workspace.sshJobListScript(
            id = null, waitSeconds = 0, logTailChars = 0, retainedExited = 1))
        assertTrue(output, output.contains("beyond newest 1 retained"))
        assertTrue(dirs[0].exists()); assertFalse(dirs[1].exists()); assertFalse(dirs[2].exists())
        // A named listing never prunes the job it was asked about.
        val old = sshJobDir(44).apply {
            File(this, "exit").apply {
                writeText("0\n")
                setLastModified(now - 30L * 24 * 60 * 60 * 1000) }
            File(this, "output.log").writeText("ancient\n") }
        val named = runSshList(com.androidharness.app.workspace.sshJobListScript(
            id = 44, waitSeconds = 0, logTailChars = 4000))
        assertTrue(named, named.contains("[44] exited 0"))
        assertTrue(old.exists())
    }

    @Test fun `ssh start appends log and list shares aggregate budget`() {
        val start = com.androidharness.app.workspace.sshJobStartScript(
            42, ".harness/ssh-jobs/42", "echo hi")
        assertTrue(start.contains(">> '.harness/ssh-jobs/42/output.log'"))
        val list = com.androidharness.app.workspace.sshJobListScript(
            id = null, waitSeconds = 0, logTailChars = 20_000)
        assertTrue(list.contains("remaining=\$budget"))
        assertTrue(list.contains("log tails trimmed to a 24000-char total"))
    }
}
