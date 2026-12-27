package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ShellScriptSyntaxGuardTest {

    private fun prepare(command: String, cwd: File? = null): String =
        ShellScriptSyntaxGuard.prepare(command, cwd)

    @Test
    fun `incident shape - interpreter run of patched script is guarded`() {
        val out = prepare("sh /data/adb/study-guard-run.sh")
        assertTrue(out.startsWith("{ sh -n /data/adb/study-guard-run.sh || { echo '[note: blocked before execution:"))
        assertTrue(out.endsWith("} && sh /data/adb/study-guard-run.sh"))
        assertTrue(out.contains("the script did not run"))
        assertTrue(out.contains("inline # comment"))
        assertTrue(out.contains(";; or fi/done"))
    }

    @Test
    fun `direct exec of sh file with unknown shebang accepts either parser`() {
        val out = prepare("/data/adb/study-guard-run.sh --now")
        assertTrue(out.contains("bash -n /data/adb/study-guard-run.sh 2>/dev/null || sh -n /data/adb/study-guard-run.sh"))
        assertTrue(out.endsWith("} && /data/adb/study-guard-run.sh --now"))
    }

    @Test
    fun `interpreter flags and args stay, check uses same interpreter`() {
        val out = prepare("bash -x deploy.sh prod")
        assertTrue(out.contains("{ bash -n deploy.sh ||"))
        assertTrue(out.endsWith("} && bash -x deploy.sh prod"))
        val sys = prepare("/system/bin/sh /data/adb/x.sh")
        assertTrue(sys.contains("{ /system/bin/sh -n /data/adb/x.sh ||"))
    }

    @Test
    fun `edit then exec in one command checks after the edit`() {
        val cmd = "sed -i 's/old/new/' x.sh && sh x.sh"
        val out = prepare(cmd)
        assertTrue(out.startsWith("sed -i 's/old/new/' x.sh && { sh -n x.sh ||"))
        assertTrue(out.endsWith("} && sh x.sh"))
    }

    @Test
    fun `every execution segment is guarded`() {
        val out = prepare("sh a.sh; bash b.sh")
        assertTrue(out.contains("{ sh -n a.sh ||"))
        assertTrue(out.contains("{ bash -n b.sh ||"))
    }

    @Test
    fun `already checked manually is not double guarded`() {
        assertEquals("sh -n x.sh && sh x.sh", prepare("sh -n x.sh && sh x.sh"))
        val once = prepare("sh x.sh")
        assertEquals(once, prepare(once))
    }

    @Test
    fun `inline stdin and check-only invocations untouched`() {
        assertEquals("sh -c 'echo hi'", prepare("sh -c 'echo hi'"))
        assertEquals("bash -n x.sh", prepare("bash -n x.sh"))
        assertEquals("sh -", prepare("sh -"))
        assertEquals("sh /dev/stdin", prepare("sh /dev/stdin"))
        assertEquals("echo sh x.sh", prepare("echo sh x.sh"))
        assertEquals("grep -r 'sh x.sh' .", prepare("grep -r 'sh x.sh' ."))
    }

    @Test
    fun `fallback and pipeline-stage semantics preserved`() {
        assertEquals("false || sh x.sh", prepare("false || sh x.sh"))
        assertEquals("cat list | sh x.sh", prepare("cat list | sh x.sh"))
        assertEquals("! sh x.sh", prepare("! sh x.sh"))
        val first = prepare("sh x.sh | tee log")
        assertTrue(first.contains("{ sh -n x.sh ||"))
        assertTrue(first.endsWith("} && sh x.sh | tee log"))
    }

    @Test
    fun `heredoc bodies comments and substitutions are opaque`() {
        val heredoc = "cat > x.sh <<'EOF'\nsh inner.sh\nEOF"
        assertEquals(heredoc, prepare(heredoc))
        val after = prepare("$heredoc\nsh x.sh")
        assertTrue(after.endsWith("} && sh x.sh"))
        assertEquals("echo done # sh x.sh", prepare("echo done # sh x.sh"))
        assertEquals("echo \$(sh x.sh)", prepare("echo \$(sh x.sh)"))
    }

    @Test
    fun `case patterns untouched but case arm execution guarded`() {
        val pattern = "case \$f in *.sh) echo script;; *) echo other;; esac"
        assertEquals(pattern, prepare(pattern))
        val arm = prepare("case \$x in a) sh x.sh;; esac")
        assertTrue(arm.contains("a) { sh -n x.sh ||"))
    }

    @Test
    fun `wrappers prefix the check so privilege and env match`() {
        assertTrue(prepare("sudo sh /data/adb/x.sh")
            .contains("{ sudo sh -n /data/adb/x.sh ||"))
        assertTrue(prepare("env FOO=1 bash x.sh")
            .contains("{ env FOO=1 bash -n x.sh ||"))
        assertTrue(prepare("timeout 30 sh x.sh")
            .contains("{ timeout 30 sh -n x.sh ||"))
        assertTrue(prepare("FOO=bar sh x.sh")
            .contains("{ FOO=bar sh -n x.sh ||"))
        val exec = prepare("exec sh x.sh")
        assertTrue(exec.contains("{ sh -n x.sh ||"))
        assertTrue(exec.endsWith("} && exec sh x.sh"))
        val execNamed = prepare("exec -a guard sh x.sh")
        assertTrue(execNamed.contains("{ sh -n x.sh ||"))
        assertTrue(execNamed.endsWith("} && exec -a guard sh x.sh"))
    }

    @Test
    fun `unknown wrapper shapes bail out untouched`() {
        assertEquals("sudo --weird sh x.sh", prepare("sudo --weird sh x.sh"))
        assertEquals("command -v sh", prepare("command -v sh"))
        assertEquals("xargs sh x.sh", prepare("xargs sh x.sh"))
    }

    @Test
    fun `sourcing is guarded with parser matching extension`() {
        assertTrue(prepare(". ./x.sh").contains("bash -n ./x.sh 2>/dev/null || sh -n ./x.sh"))
        assertTrue(prepare("source ./x.bash").contains("{ bash -n ./x.bash ||"))
    }

    @Test
    fun `shebang decides for readable scripts`() {
        val dir = Files.createTempDirectory("guard-test").toFile()
        try {
            File(dir, "tool").writeText("#!/bin/bash\necho hi\n")
            assertTrue(prepare("./tool", dir).contains("{ bash -n ./tool ||"))

            File(dir, "a.sh").writeText("#!/system/bin/sh\necho hi\n")
            val shOut = prepare("./a.sh", dir)
            assertTrue(shOut.contains("{ sh -n ./a.sh ||"))
            assertTrue(!shOut.contains("bash -n"))

            File(dir, "b.sh").writeText("#!/usr/bin/env python3\nprint(1)\n")
            assertEquals("./b.sh", prepare("./b.sh", dir))

            File(dir, "c.sh").writeText("echo hi\n")
            assertTrue(prepare("./c.sh", dir).contains("{ sh -n ./c.sh ||"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `extension decides when shebang unreadable, bare names skipped`() {
        assertTrue(prepare("./x.bash").contains("{ bash -n ./x.bash ||"))
        assertTrue(prepare("./x.zsh").contains("{ zsh -n ./x.zsh ||"))
        assertEquals("x.sh", prepare("x.sh")) // PATH lookup: -n would check cwd
        assertEquals("./x.py", prepare("./x.py"))
        assertEquals("./tool", prepare("./tool")) // extensionless, unreadable
    }

    @Test
    fun `quoted and variable script paths are reused verbatim`() {
        assertTrue(prepare("sh \"my script.sh\"").contains("sh -n \"my script.sh\""))
        assertTrue(prepare("sh \$SCRIPT").contains("sh -n \$SCRIPT"))
        val loop = prepare("for f in a.sh b.sh; do sh \$f; done")
        assertTrue(loop.contains("do { sh -n \$f ||"))
    }

    @Test
    fun `condition execution keeps keyword before the check`() {
        val out = prepare("if sh x.sh; then echo ok; fi")
        assertTrue(out.startsWith("if { sh -n x.sh ||"))
        assertTrue(out.contains("} && sh x.sh; then echo ok; fi"))
    }

    @Test
    fun `edit note steers to syntax check for scripts only`() {
        val note = ShellScriptSyntaxGuard.scriptEditNote("x.sh", "#!/bin/sh")
        assertTrue(note!!.contains("sh -n x.sh"))
        assertTrue(note.contains("inline # comment"))
        assertTrue(ShellScriptSyntaxGuard.scriptEditNote("tool", "#!/usr/bin/env bash")!!
            .contains("bash -n tool"))
        assertNull(ShellScriptSyntaxGuard.scriptEditNote("Main.kt", "package x"))
        assertNull(ShellScriptSyntaxGuard.scriptEditNote("x.sh", "#!/usr/bin/env python3"))
    }

    @Test
    fun `shebang parsing`() {
        assertEquals("sh", ShellScriptSyntaxGuard.shebangInterpreter("#!/system/bin/sh"))
        assertEquals("bash", ShellScriptSyntaxGuard.shebangInterpreter("#!/usr/bin/env bash"))
        assertEquals("bash", ShellScriptSyntaxGuard.shebangInterpreter("#!/usr/bin/env -S bash -x"))
        assertEquals("python3", ShellScriptSyntaxGuard.shebangInterpreter("#!/usr/bin/python3"))
        assertNull(ShellScriptSyntaxGuard.shebangInterpreter("echo hi"))
        assertNull(ShellScriptSyntaxGuard.shebangInterpreter(null))
    }

    @Test
    fun `doas, flock, and runuser wrappers are guarded`() {
        val doas = prepare("doas -u root sh /tmp/a.sh")
        assertTrue(doas.startsWith("{ doas -u root sh -n /tmp/a.sh ||"))
        assertTrue(doas.endsWith("} && doas -u root sh /tmp/a.sh"))

        val flock = prepare("flock -n /tmp/a.lock bash /tmp/a.sh")
        assertTrue(flock.startsWith("{ flock -n /tmp/a.lock bash -n /tmp/a.sh ||"))
        assertTrue(flock.endsWith("} && flock -n /tmp/a.lock bash /tmp/a.sh"))

        val runuser = prepare("runuser -u root -- sh /tmp/a.sh")
        assertTrue(runuser.startsWith("{ runuser -u root -- sh -n /tmp/a.sh ||"))
        assertTrue(runuser.endsWith("} && runuser -u root -- sh /tmp/a.sh"))

        assertEquals("runuser -u root -c 'sh /tmp/a.sh'", prepare("runuser -u root -c 'sh /tmp/a.sh'"))
        assertEquals("flock -n", prepare("flock -n"))
    }
}
