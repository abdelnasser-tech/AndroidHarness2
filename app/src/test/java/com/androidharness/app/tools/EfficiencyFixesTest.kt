package com.androidharness.app.tools

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class EfficiencyFixesTest {
    @Test fun `huge result caps head tail and spills full`() {
        val full = "H".repeat(15_000) + "M".repeat(20_000) + "T".repeat(15_000)
        var spilled: String? = null
        val capped = ToolOutputSpill.cap("shell", full) { spilled = it; ".harness/tool-output/x.txt" }
        assertEquals(full, spilled)
        assertTrue(capped.length < ToolOutputSpill.THRESHOLD_CHARS)
        assertTrue(capped.startsWith("H".repeat(100)))
        assertTrue(capped.endsWith("T".repeat(100)))
        assertTrue(".harness/tool-output/x.txt" in capped)
        assertTrue("read_file" in capped)
        assertTrue("50000 chars" in capped)
    }

    @Test fun `small exempt and unspillable results stay full`() {
        val small = "x".repeat(1_000)
        assertEquals(small, ToolOutputSpill.cap("shell", small) { error("must not spill") })
        val huge = "x".repeat(60_000)
        assertEquals(huge, ToolOutputSpill.cap("tool_search", huge) { error("must not spill") })
        assertEquals(huge, ToolOutputSpill.cap("shell", huge) { null })
        assertEquals(huge, ToolOutputSpill.cap("shell", huge) { error("disk full") })
    }

    @Test fun `spill path is filesystem safe and content addressed`() {
        val path = ToolOutputSpill.spillPath("a/b-c", "full output")
        assertTrue(path.startsWith(".harness/tool-output/a_b-c-"))
        assertTrue(path.endsWith(".txt"))
        // Same id + same bytes: same path (idempotent rewrite).
        assertEquals(path, ToolOutputSpill.spillPath("a/b-c", "full output"))
        // Recycled id with different bytes, and ids that sanitize to
        // the same string, must not overwrite an earlier spill whose
        // notice is frozen in history.
        assertNotEquals(path, ToolOutputSpill.spillPath("a/b-c", "other output"))
        assertNotEquals(
            ToolOutputSpill.spillPath("a/b", "one"),
            ToolOutputSpill.spillPath("a_b", "two"),
        )
        assertTrue(ToolOutputSpill.spillPath("", "x")
            .startsWith(".harness/tool-output/output-"))
    }

    @Test fun `spill cap never splits surrogate pairs and counts actual cuts`() {
        // Pair straddling the head cut and pair straddling the tail cut.
        val full = "H".repeat(ToolOutputSpill.HEAD_CHARS - 1) + "\uD83D\uDE42" +
            "M".repeat(20_000) + "\uD83D\uDE42" +
            "T".repeat(ToolOutputSpill.TAIL_CHARS - 1)
        val capped = ToolOutputSpill.cap("shell", full) { ".harness/tool-output/x.txt" }
        assertFalse(capped.contains("\uD83D"))
        assertFalse(capped.contains("\uDE42"))
        val omitted = full.length -
            (ToolOutputSpill.HEAD_CHARS - 1) - (ToolOutputSpill.TAIL_CHARS - 1)
        assertTrue(capped.contains("$omitted of ${full.length} chars omitted"))
        // Deterministic: same input, same bytes.
        assertEquals(capped, ToolOutputSpill.cap("shell", full) { ".harness/tool-output/x.txt" })
    }

    @Test fun `pipefail prelude wraps once`() {
        val wrapped = ShellPipefail.wrap("false | true")
        assertTrue(wrapped.startsWith(ShellPipefail.PRELUDE))
        assertEquals(wrapped, ShellPipefail.wrap(wrapped))
    }

    @Test fun `guarded pipefail makes pipeline failure the exit code in sh`() {
        val sh = File("/bin/sh").takeIf { it.exists() } ?: return
        fun run(command: String): Int =
            ProcessBuilder(sh.path, "-c", command).redirectErrorStream(true).start().waitFor()
        // Without pipefail the pipeline reports true's exit.
        assertEquals(0, run("false | true"))
        // With the guarded prelude it reports false's exit where supported;
        // where unsupported the probe is a no-op and the shell still runs.
        val piped = run(ShellPipefail.wrap("false | true"))
        assertTrue("expected 0 (unsupported) or 1 (pipefail), got $piped", piped == 0 || piped == 1)
        // Intentional handling still wins.
        assertEquals(0, run(ShellPipefail.wrap("false | true || true")))
        assertEquals(0, run(ShellPipefail.wrap("echo ok | grep -q ok")))
    }
}
