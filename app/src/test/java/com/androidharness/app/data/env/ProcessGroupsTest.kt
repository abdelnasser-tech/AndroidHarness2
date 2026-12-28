package com.androidharness.app.data.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.File
import java.io.PipedOutputStream
import java.nio.file.Files
import org.junit.Assume.assumeTrue

class ProcessGroupsTest {
    @Test fun `gobble caps head and tail counts total and never splits a surrogate pair`() {
        val text = "x".repeat(99) + "🙂" + "y".repeat(1_000)
        val into = StringBuffer()
        val state = GobbleState()
        gobbleStream(
            ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
            into, max = 100, state = state,
        )
        // Head+tail capture: pair in the dropped middle is gone
        // whole, never halved at either cut.
        assertTrue(into.toString().startsWith("x".repeat(50)))
        assertTrue(into.toString().endsWith("y".repeat(50)))
        assertTrue(into.toString().contains(
            "[output capped: showing first 50 and last 50 of 1101 chars; middle omitted]"))
        assertFalse(into.toString().contains("\uD83D"))
        assertEquals(text.length.toLong(), state.totalChars)
        assertTrue(state.truncated)

        val exact = StringBuffer()
        val exactState = GobbleState()
        gobbleStream(
            ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8)),
            exact, max = 100, state = exactState,
        )
        assertEquals("hello", exact.toString())
        assertEquals(5L, exactState.totalChars)
        assertFalse(exactState.truncated)
    }

    @Test fun `joinGobblers waits for a draining pipe instead of a fixed cut`() {
        val input = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(input)
        val into = StringBuffer()
        val state = GobbleState()
        val gobbler = Thread { gobbleStream(input, into, max = 100_000, state = state) }
        gobbler.isDaemon = true
        gobbler.start()
        // Slow drip past the old fixed 300ms join: every chunk must
        // still be captured, so the snapshot is not scheduler-cut.
        val writer = Thread {
            repeat(10) {
                output.write("chunk-$it ".toByteArray(Charsets.UTF_8))
                output.flush()
                Thread.sleep(80)
            }
            output.close()
        }
        writer.isDaemon = true
        writer.start()
        joinGobblers(listOf(gobbler to state))
        assertEquals((0..9).joinToString("") { "chunk-$it " }, into.toString())
        assertFalse(state.truncated)
    }

    @Test fun `joinGobblers gives up on a silent pipe held open`() {
        val input = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(input)
        val into = StringBuffer()
        val state = GobbleState()
        val gobbler = Thread { gobbleStream(input, into, max = 100_000, state = state) }
        gobbler.isDaemon = true
        gobbler.start()
        output.write("partial".toByteArray(Charsets.UTF_8))
        output.flush()
        val started = System.currentTimeMillis()
        joinGobblers(listOf(gobbler to state), idleMs = 200, maxMs = 5_000)
        val elapsed = System.currentTimeMillis() - started
        assertEquals("partial", into.toString())
        assertTrue("silent pipe must not stall the result: ${elapsed}ms", elapsed < 2_000)
        output.close()
    }

    @Test fun `wrapper ignores SIGINT and stop reaps group with no orphan`() {
        val setsid = listOf("/usr/bin/setsid", "/bin/setsid").firstOrNull { File(it).exists() }
        assumeTrue("setsid required", setsid != null)
        val dir = Files.createTempDirectory("ah2-shell-isolation").toFile()
        val childPidFile = File(dir, "child.pid")
        val outFile = File(dir, "out.log")
        // Child sleep in the same group; wrapper shell then SIGINTs its
        // whole group. Ignored disposition must keep it alive.
        val script = "sleep 30 & echo \$! > '${childPidFile.absolutePath}'; " +
            "kill -INT -\$\$; echo alive; wait"
        val argv = ShellIsolation.argv(setsid, "/bin/sh", "",
            listOf("/bin/sh", "-c", script))
        assertTrue(argv.toString(), argv[3].startsWith("trap '' INT;"))
        val process = ProcessBuilder(argv)
            .redirectOutput(outFile).redirectErrorStream(true).start()
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline &&
                !(childPidFile.exists() && outFile.exists() &&
                    outFile.readText().contains("alive"))) {
                Thread.sleep(25)
            }
            assertTrue("wrapper must survive group SIGINT: ${runCatching { outFile.readText() }.getOrDefault("")}",
                outFile.exists() && outFile.readText().contains("alive"))
            assertTrue(process.isAlive)
            val childPid = childPidFile.readText().trim().toInt()
            assertTrue(File("/proc/$childPid").exists())
            // Stop signals -pgid. Derive the pgid from the sleep child:
            // the host JDK may make the ProcessBuilder child a group
            // leader, in which case setsid forks and the session leader
            // pid differs from the tracked outer pid.
            val pid = File("/proc/$childPid/stat").readText()
                .substringAfterLast(") ").split(' ')[2].toInt()
            assertTrue(pid > 0)
            val childStatBefore = File("/proc/$childPid/stat").readText()
            assertTrue("group must be live before Stop pgid=$pid childStat=$childStatBefore",
                HangGuard.groupHasLive(pid))
            // Stop: SIGTERM -pgid, 300-500ms grace, SIGKILL survivors.
            killProcessGroup(pid, graceMs = 400)
            val exited = process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!exited) {
                val probe = ProcessBuilder("kill", "-0", "--", "-$pid")
                    .redirectErrorStream(true).start()
                val probeOut = probe.inputStream.readBytes().decodeToString()
                val probeExit = probe.waitFor()
                assertTrue(
                    "outer process must exit after Stop pgid=$pid childPid=$childPid " +
                        "groupLive=${HangGuard.groupHasLive(pid)} " +
                        "childStat=${runCatching { File("/proc/$childPid/stat").readText() }.getOrDefault("gone")} " +
                        "leaderStat=${runCatching { File("/proc/$pid/stat").readText() }.getOrDefault("gone")} " +
                        "killProbeExit=$probeExit killProbeOut=$probeOut",
                    false,
                )
            }
            val reapDeadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < reapDeadline &&
                (HangGuard.groupHasLive(pid) || File("/proc/$childPid/stat").let {
                    it.exists() && it.readText().substringAfterLast(") ").split(' ').firstOrNull() != "Z"
                })) {
                Thread.sleep(25)
            }
            assertFalse("no live group member after Stop", HangGuard.groupHasLive(pid))
            val childStat = File("/proc/$childPid/stat")
            assertTrue("sleep child must not be orphaned",
                !childStat.exists() ||
                    childStat.readText().substringAfterLast(") ").split(' ').firstOrNull() == "Z")
        } finally {
            runCatching { process.destroyForcibly() }
            dir.deleteRecursively()
        }
    }

    @Test fun `toybox fallback without setsid still ignores SIGINT`() {
        val argv = ShellIsolation.toyboxArgv(null, "echo hi")
        assertEquals(listOf("sh", "-c", "trap '' INT; exec sh -c \"\$@\"", "sh", "echo hi"), argv)
    }

    @Test fun `joinGobblers bounded even when pipe keeps producing`() {
        val input = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(input)
        val into = StringBuffer()
        val state = GobbleState()
        val gobbler = Thread { gobbleStream(input, into, max = 100_000, state = state) }
        gobbler.isDaemon = true
        gobbler.start()
        val writer = Thread {
            runCatching {
                while (true) {
                    output.write("tick ".toByteArray(Charsets.UTF_8))
                    output.flush()
                    Thread.sleep(50)
                }
            }
        }
        writer.isDaemon = true
        writer.start()
        val started = System.currentTimeMillis()
        joinGobblers(listOf(gobbler to state))
        val elapsed = System.currentTimeMillis() - started
        assertTrue("producing pipe must not hang result: ${elapsed}ms", elapsed < 3_000)
        runCatching { output.close() }
    }
}
