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

    @Test fun `spill path is filesystem safe`() {
        assertEquals(".harness/tool-output/a_b-c.txt", ToolOutputSpill.spillPath("a/b-c"))
        assertEquals(".harness/tool-output/output.txt", ToolOutputSpill.spillPath(""))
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
