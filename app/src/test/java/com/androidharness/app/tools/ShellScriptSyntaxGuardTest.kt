package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ShellScriptSyntaxGuardTest {

    private fun prepare(command: String, cwd: File? = null): String =
        ShellScriptSyntaxGuard.prepare(command, cwd)

    @Test
    fun `incident shape - interpreter run of patched script is guarded`() {
        val out = prepare("sh /data/adb/study-guard-run.sh")
        assertTrue(out.startsWith("{ [ -f /data/adb/study-guard-run.sh ] || { echo '[note: script file missing before syntax check:"))
        assertTrue(out.contains("}; sh -n /data/adb/study-guard-run.sh || { echo '[note: blocked before execution:"))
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
        assertTrue(out.contains("}; bash -n deploy.sh ||"))
        assertTrue(out.endsWith("} && bash -x deploy.sh prod"))
        val sys = prepare("/system/bin/sh /data/adb/x.sh")
        assertTrue(sys.contains("}; /system/bin/sh -n /data/adb/x.sh ||"))
    }

    @Test
    fun `edit then exec in one command checks after the edit`() {
        val cmd = "sed -i 's/old/new/' x.sh && sh x.sh"
        val out = prepare(cmd)
        assertTrue(out.startsWith("sed -i 's/old/new/' x.sh && { [ -f x.sh ]"))
        assertTrue(out.endsWith("} && sh x.sh"))
    }

    @Test
    fun `every execution segment is guarded`() {
        val out = prepare("sh a.sh; bash b.sh")
        assertTrue(out.contains("}; sh -n a.sh ||"))
        assertTrue(out.contains("}; bash -n b.sh ||"))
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
        assertTrue(first.contains("}; sh -n x.sh ||"))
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
        assertTrue(arm.contains("a) { [ -f x.sh ]"))
    }

    @Test
    fun `wrappers prefix the check so privilege and env match`() {
        assertTrue(prepare("sudo sh /data/adb/x.sh")
            .contains("}; sudo sh -n /data/adb/x.sh ||"))
        assertTrue(prepare("env FOO=1 bash x.sh")
            .contains("}; env FOO=1 bash -n x.sh ||"))
        assertTrue(prepare("timeout 30 sh x.sh")
            .contains("}; timeout 30 sh -n x.sh ||"))
        assertTrue(prepare("FOO=bar sh x.sh")
            .contains("}; FOO=bar sh -n x.sh ||"))
        val exec = prepare("exec sh x.sh")
        assertTrue(exec.contains("}; sh -n x.sh ||"))
        assertTrue(exec.endsWith("} && exec sh x.sh"))
        val execNamed = prepare("exec -a guard sh x.sh")
        assertTrue(execNamed.contains("}; sh -n x.sh ||"))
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
        assertTrue(prepare("source ./x.bash").contains("}; bash -n ./x.bash ||"))
    }

    @Test
    fun `shebang decides for readable scripts`() {
        val dir = Files.createTempDirectory("guard-test").toFile()
        try {
            File(dir, "tool").writeText("#!/bin/bash\necho hi\n")
            assertTrue(prepare("./tool", dir).contains("}; bash -n ./tool ||"))

            File(dir, "a.sh").writeText("#!/system/bin/sh\necho hi\n")
            val shOut = prepare("./a.sh", dir)
            assertTrue(shOut.contains("}; sh -n ./a.sh ||"))
            assertTrue(!shOut.contains("bash -n"))

            File(dir, "b.sh").writeText("#!/usr/bin/env python3\nprint(1)\n")
            assertEquals("./b.sh", prepare("./b.sh", dir))

            File(dir, "c.sh").writeText("echo hi\n")
            assertTrue(prepare("./c.sh", dir).contains("}; sh -n ./c.sh ||"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `extension decides when shebang unreadable, bare names skipped`() {
        assertTrue(prepare("./x.bash").contains("}; bash -n ./x.bash ||"))
        assertTrue(prepare("./x.zsh").contains("}; zsh -n ./x.zsh ||"))
        assertEquals("x.sh", prepare("x.sh")) // PATH lookup: -n would check cwd
        assertEquals("./x.py", prepare("./x.py"))
        assertEquals("./tool", prepare("./tool")) // extensionless, unreadable
    }

    @Test
    fun `quoted and variable script paths are reused verbatim`() {
        assertTrue(prepare("sh \"my script.sh\"").contains("sh -n \"my script.sh\""))
        assertTrue(prepare("sh \$SCRIPT").contains("sh -n \$SCRIPT"))
        val loop = prepare("for f in a.sh b.sh; do sh \$f; done")
        assertTrue(loop.contains("do { [ -f \$f ]"))
    }

    @Test
    fun `condition execution keeps keyword before the check`() {
        val out = prepare("if sh x.sh; then echo ok; fi")
        assertTrue(out.startsWith("if { [ -f x.sh ]"))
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
        assertTrue(doas.contains("}; doas -u root sh -n /tmp/a.sh ||"))
        assertTrue(doas.endsWith("} && doas -u root sh /tmp/a.sh"))

        val flock = prepare("flock -n /tmp/a.lock bash /tmp/a.sh")
        assertTrue(flock.contains("}; flock -n /tmp/a.lock bash -n /tmp/a.sh ||"))
        assertTrue(flock.endsWith("} && flock -n /tmp/a.lock bash /tmp/a.sh"))

        val runuser = prepare("runuser -u root -- sh /tmp/a.sh")
        assertTrue(runuser.contains("}; runuser -u root -- sh -n /tmp/a.sh ||"))
        assertTrue(runuser.endsWith("} && runuser -u root -- sh /tmp/a.sh"))

        assertEquals("runuser -u root -c 'sh /tmp/a.sh'", prepare("runuser -u root -c 'sh /tmp/a.sh'"))
        assertEquals("flock -n", prepare("flock -n"))
    }

    @Test
    fun `valid python heredoc gets compile preflight, original preserved`() {
        val cmd = "python3 - <<'PY'\nprint('hi')\nPY"
        val out = prepare(cmd)
        assertTrue(out.startsWith(
            "{ python3 -c 'import sys; compile(sys.argv[1] if sys.version_info[0]<3 else sys.argv[1].encode(\"utf-8\",\"surrogateescape\"),\"<stdin>\",\"exec\")' "))
        // Body rides as one single-quoted argv string, quotes escaped '\''.
        assertTrue(out.contains("""'print('\''hi'\'')""" + "\n' || " +
            "{ echo '[note: blocked before execution: python syntax check failed " +
            "for python3 heredoc (python3 compile); the script did not run."))
        assertTrue(out.endsWith("} && $cmd"))
        // Idempotent: the marker stops a second insertion.
        assertEquals(out, prepare(out))
    }

    @Test
    fun `invalid python heredoc gets same preflight so compile blocks it`() {
        val cmd = "python - <<'PY'\ndef broken(:\n    pass\nPY"
        val out = prepare(cmd)
        assertTrue(out.startsWith("{ python -c 'import sys; compile("))
        assertTrue(out.contains("'def broken(:\n    pass\n'"))
        assertTrue(out.contains("python syntax check failed for python heredoc"))
        assertTrue(out.endsWith("} && $cmd"))
    }

    @Test
    fun `python heredoc variants - strip tabs, args, wrapper, double-quoted delim`() {
        val stripTabs = prepare("python3 - <<-\"PY\"\n\tprint(1)\n\tPY")
        assertTrue(stripTabs.contains("'print(1)\n'")) // leading tab stripped for the check
        assertTrue(stripTabs.endsWith("} && python3 - <<-\"PY\"\n\tprint(1)\n\tPY"))

        val withArgs = prepare("python3 - arg1 <<'PY'\nimport sys; print(sys.argv)\nPY")
        assertTrue(withArgs.startsWith("{ python3 -c 'import sys;"))
        assertTrue(withArgs.endsWith("} && python3 - arg1 <<'PY'\nimport sys; print(sys.argv)\nPY"))

        val wrapped = prepare("timeout 30 python3 - <<'PY'\nprint(1)\nPY")
        assertTrue(wrapped.startsWith("{ timeout 30 python3 -c 'import sys;"))

        val afterEdit = prepare("sed -i 's/old/new/' x.py && python3 - <<'PY'\nprint(1)\nPY")
        assertTrue(afterEdit.startsWith("sed -i 's/old/new/' x.py && { python3 -c 'import sys;"))

        // Two heredocs on one line: the check embeds the Python body (the
        // second body), not the cat body that precedes it.
        val multi = prepare("cat <<'A' && python3 - <<'PY'\nhello\nA\nprint(5)\nPY")
        assertTrue(multi.contains("'print(5)\n'"))
        assertFalse(multi.contains("'hello\n'"))
    }

    @Test
    fun `non-python and unquoted heredocs unchanged`() {
        val cat = "cat > x.py <<'PY'\ndef broken(:\nPY"
        assertEquals(cat, prepare(cat))
        val shHeredoc = "sh - <<'EOF'\necho hi\nEOF"
        assertEquals(shHeredoc, prepare(shHeredoc))
        // Unquoted delimiter: shell expansion happens first, raw body is not
        // the Python source, so no check.
        val unquoted = "python3 - <<PY\nprint(\$HOME)\nPY"
        assertEquals(unquoted, prepare(unquoted))
        // Other Python shapes are out of scope and untouched.
        assertEquals("python3 -c 'print(1)'", prepare("python3 -c 'print(1)'"))
        assertEquals("python3 script.py", prepare("python3 script.py"))
        val noDash = "python3 <<'PY'\nprint(1)\nPY"
        assertEquals(noDash, prepare(noDash))
        val stdinRedirect = "python3 - < script.py <<'PY'\nprint(1)\nPY"
        assertEquals(stdinRedirect, prepare(stdinRedirect))
        val unterminated = "python3 - <<'PY'\nprint(1)"
        assertEquals(unterminated, prepare(unterminated))
        // Fallback / pipeline-stage semantics preserved, as for scripts.
        val fallback = "false || python3 - <<'PY'\nprint(1)\nPY"
        assertEquals(fallback, prepare(fallback))
        val concat = "python3 - <<'PY'x\nprint(1)\nPY\nprint(2)\nPYx"
        assertEquals(concat, prepare(concat))
    }

    @Test
    fun `prepared python heredoc runs when valid and is blocked when invalid`() {
        val pythonAvailable = runCatching {
            ProcessBuilder("sh", "-c", "python3 --version").redirectErrorStream(true)
                .start().waitFor() == 0
        }.getOrDefault(false)
        assumeTrue("sh/python3 not available in this test environment", pythonAvailable)

        fun run(command: String): Pair<Int, String> {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            return process.waitFor() to output
        }

        val (validExit, validOut) = run(prepare("python3 - <<'PY'\nprint('ran-valid')\nPY"))
        assertEquals(0, validExit)
        assertTrue(validOut.contains("ran-valid"))
        assertFalse(validOut.contains("blocked before execution"))

        val (invalidExit, invalidOut) =
            run(prepare("python3 - <<'PY'\nprint('ran-invalid')\ndef broken(:\nPY"))
        assertTrue(invalidExit != 0)
        assertTrue(invalidOut.contains(
            "[note: blocked before execution: python syntax check failed"))
        assertFalse(invalidOut.contains("ran-invalid"))
        val (stageExit, stageOut) = run(prepare("python3 - <<'PY'\nprint('ran-stage')\nreturn 1\nPY"))
        assertTrue(stageExit != 0)
        assertFalse(stageOut.contains("ran-stage"))
    }

    @Test
    fun `missing file diagnostic precedes syntax check`() {
        val out = prepare("sh /data/adb/nope.sh")
        assertTrue(out.indexOf("script file missing before syntax check") in 0 until out.indexOf("sh -n"))
        assertTrue(out.contains("[ -f /data/adb/nope.sh ]"))
    }

    @Test
    fun `mksh fd flock warns and suggests file plus command`() {
        val out = prepare("exec 9>/tmp/a.lock; flock -n 9; sh /tmp/a.sh")
        assertTrue(out.contains("flock on FD 9 is unreliable under mksh"))
        assertTrue(out.contains("flock /path/to/lock command"))
    }

    @Test
    fun `exec flock setsid background inheritance warns, clean scoped flock silent`() {
        val bg = prepare("exec flock /tmp/a.lock sh /tmp/a.sh &")
        assertTrue(bg.contains("children inherit the lock FD"))
        val setsid = prepare("setsid exec flock /tmp/a.lock sh /tmp/a.sh")
        assertTrue(setsid.contains("children inherit the lock FD"))
        val clean = prepare("flock -n /tmp/a.lock bash /tmp/a.sh")
        assertFalse(clean.contains("flock on FD"))
        assertFalse(clean.contains("inherit the lock FD"))
    }

    @Test
    fun `boot dir backup and self match scanner warn, clean forms silent`() {
        assertTrue(prepare("cp /data/adb/x.sh /data/adb/service.d/x.sh.bak")
            .contains("backup/temp file into a boot-script dir"))
        assertTrue(prepare("cp a.sh /data/adb/post-fs-data.d/a.tmp.sh")
            .contains("may execute it at boot"))
        assertFalse(prepare("cp /data/adb/x.sh /data/adb/service.d/x.sh")
            .contains("backup/temp file"))
        assertTrue(prepare("pgrep -f study-guard").contains("self-matching scanner"))
        assertTrue(prepare("grep -l study-guard /proc/*/cmdline").contains("self-matching scanner"))
        assertFalse(prepare("pgrep -f '[s]tudy-guard'").contains("self-matching scanner"))
        assertFalse(prepare("pgrep -f study-guard | grep -v $$").contains("self-matching scanner"))
    }

    @Test
    fun `proc cmdline argv0 scanner warns, full cmdline silent`() {
        val bytesForm = prepare(
            "python3 - <<'PY'\n" +
                "import os,re\n" +
                "for pid in os.listdir('/proc'):\n" +
                "    cmd=open(f'/proc/{pid}/cmdline','rb').read()" +
                ".split(b'\\x00')[0].decode(errors='ignore')\n" +
                "    if re.search(r'ig-screen-time-daemon',cmd): print(pid,cmd)\n" +
                "PY"
        )
        assertTrue(bytesForm.contains("argv0 is the interpreter"))
        assertTrue(bytesForm.contains("script path is argv1"))
        assertTrue(bytesForm.contains("replace null bytes with spaces"))
        assertTrue(bytesForm.contains("exclude your own PID"))

        val textForm = prepare(
            "python3 -c \"cmd=open('/proc/1/cmdline').read().split('\\0')[0]; " +
                "print('daemon.sh' in cmd)\""
        )
        assertTrue(textForm.contains("argv0 is the interpreter"))

        val clean = prepare(
            "python3 - <<'PY'\n" +
                "import os,re\n" +
                "for pid in os.listdir('/proc'):\n" +
                "    if int(pid)==os.getpid(): continue\n" +
                "    cmd=open(f'/proc/{pid}/cmdline','rb').read()" +
                ".replace(b'\\x00',b' ').decode(errors='ignore')\n" +
                "    if re.search(r'ig-screen-time-daemon',cmd): print(pid,cmd)\n" +
                "PY"
        )
        assertFalse(clean.contains("argv0 is the interpreter"))
    }

    @Test
    fun `stderr footer warns on exit zero hard errors only`() {
        assertTrue(stderrErrorFooter(0, "Traceback (most recent call last)")!!.contains("stderr warning"))
        assertTrue(stderrErrorFooter(0, "sh: x: No such file or directory")!!.contains("No such file"))
        assertTrue(stderrErrorFooter(0, "Permission denied") != null)
        assertTrue(stderrErrorFooter(0, "CANNOT LINK EXECUTABLE") != null)
        assertNull(stderrErrorFooter(0, "warning: deprecated"))
        assertNull(stderrErrorFooter(1, "Traceback"))
        assertNull(stderrErrorFooter(0, ""))
    }

    @Test
    fun `shellOk keeps exit zero expected missing file but fails hard crashes`() {
        fun ok(exit: Int, stderr: String) = shellResultOk(
            timedOut = false, exitCode = exit, sigpipeTruncated = false,
            noMatch = false, hasSymlinkError = false,
            maskedChainFailure = false, stderr = stderr)
        // Intentional confirmation check: retired file is gone.
        assertTrue(ok(0, "ls: /x/retired.sh: No such file or directory"))
        assertTrue(stderrErrorFooter(0, "No such file or directory") != null)
        assertTrue(ok(0, "Permission denied"))
        assertTrue(ok(0, ""))
        // Hard crashes still flip exit 0 to failure.
        assertFalse(ok(0, "Traceback (most recent call last)"))
        assertFalse(ok(0, "CANNOT LINK EXECUTABLE"))
        // Nonzero exit unchanged.
        assertFalse(ok(1, "No such file or directory"))
        assertFalse(ok(2, ""))
        // Prose mentioning Traceback mid-line is not a crash.
        assertTrue(ok(0, "note: the Traceback word in prose"))
        assertNull(stderrErrorFooter(0, "note: the Traceback word in prose"))
    }

    @Test
    fun `media store content delete warning matches wrapped quoted forms`() {
        val forms = listOf(
            "content delete --uri content://media/external/images/media/1",
            "cmd content delete --user 0 --uri content://media/external/file/2",
            "su -c 'content delete --uri content://media/external/images/media/1'",
            "su -c \"cmd content delete --uri=\\\"content://media/external/file/3\\\"\"",
            "sh -c 'content delete --uri content://media%2Fexternal%2Ffile%2F4'",
        )
        for (form in forms) {
            val warning = ShellScriptSyntaxGuard.mediaStoreContentDeleteWarning(form)
            assertTrue(form, warning != null && warning.contains("deletes the real file"))
            assertTrue(form, warning!!.contains("never index-only"))
            // Runtime stderr insertion before the segment, not prompt text.
            val prepared = prepare(form)
            assertTrue(form, prepared.contains(">&2;"))
            assertTrue(form, prepared.indexOf("deletes the real file") <
                prepared.lastIndexOf("content delete"))
        }
        assertNull(ShellScriptSyntaxGuard.mediaStoreContentDeleteWarning(
            "content query --uri content://media/external/images/media"))
        assertNull(ShellScriptSyntaxGuard.mediaStoreContentDeleteWarning(
            "content delete --uri content://com.example.provider/items/1"))
    }

    @Test
    fun `sqlite trigger guard warns before mutation on any database`() {
        val cmd = "python3 -c \"import sqlite3; c=sqlite3.connect('/data/x/other.db'); " +
            "c.execute('delete from files where id=1')\""
        val warning = ShellScriptSyntaxGuard.sqliteTriggerGuardWarning(cmd)!!
        assertTrue(warning, warning.contains("sqlite_master"))
        assertTrue(warning, warning.contains("_INSERT/_UPDATE/_DELETE"))
        assertTrue(warning, warning.contains("create_function"))
        assertTrue(warning, warning.contains("stock sqlite3 CLI cannot"))
        assertTrue(warning, warning.contains("offline copy"))
        val prepared = prepare(cmd)
        assertTrue(prepared, prepared.contains("sqlite_master"))
        assertTrue(prepared, prepared.contains("mode=ro"))
        assertTrue(prepared.indexOf("trigger guard") < prepared.indexOf("delete from"))
        // Relative-path database and UPDATE form also guard.
        assertTrue(ShellScriptSyntaxGuard.sqliteTriggerGuardWarning(
            "sqlite3 notes.db \"update t set x=1\"") != null)
        // Read-only inspection does not warn.
        assertNull(ShellScriptSyntaxGuard.sqliteTriggerGuardWarning(
            "sqlite3 /data/x/other.db \"select name from sqlite_master where type='trigger'\""))
    }

    @Test
    fun `dependent chain guard prefers explicit and chaining over pipefail`() {
        val simple = ShellScriptSyntaxGuard.withDependentChainGuard(
            "#!/system/bin/sh\nmkdir -p out\ncp a out/a\nchmod 755 out/a\n")
        assertEquals("#!/system/bin/sh\nmkdir -p out &&\ncp a out/a &&\nchmod 755 out/a\n", simple)
        assertFalse(simple.contains("pipefail"))
        val complex = ShellScriptSyntaxGuard.withDependentChainGuard(
            "#!/system/bin/sh\nif [ -f x ]; then\n  cp x y\nfi\ncp y z\n")
        assertTrue(complex, complex.startsWith("#!/system/bin/sh\nset -e\n"))
        assertFalse(complex.contains("pipefail"))
        // Already guarded / single stage / exit-capturing scripts unchanged.
        assertEquals("set -e\ncp a b\ncp c d\n",
            ShellScriptSyntaxGuard.withDependentChainGuard("set -e\ncp a b\ncp c d\n"))
        assertEquals("cp a b\n",
            ShellScriptSyntaxGuard.withDependentChainGuard("cp a b\n"))
        assertEquals("cp a b\necho \$?\n",
            ShellScriptSyntaxGuard.withDependentChainGuard("cp a b\necho \$?\n"))
    }


    @Test fun arithmeticAndPidGuardWarnsOnCommandSubstitutionValues() {
        org.junit.Assert.assertNotNull(ShellScriptSyntaxGuard.arithmeticGuardNote(
            "pid=\$(pidof app); kill \$pid"))
        org.junit.Assert.assertNotNull(ShellScriptSyntaxGuard.arithmeticGuardNote(
            "x=\$(grep -c a file); echo \$((x + 1))"))
        org.junit.Assert.assertNull(ShellScriptSyntaxGuard.arithmeticGuardNote(
            "x=3; echo \$((x + 1))"))
    }

    @Test fun arithmeticPidGuardValidatedNumericCasePatterns() {
        // Validated: reject branch covers empty AND non-digits and
        // leaves the path. No false fire for kill, arithmetic, test.
        for (command in listOf(
            "pid=\$(pidof app); case \"\$pid\" in ''|*[!0-9]*) echo bad pid >&2; exit 1;; esac; kill \"\$pid\"",
            "pid=\$(pidof app); case \"\$pid\" in *[!0-9]*|\"\") return 1;; esac; echo \$((pid + 1))",
            "x=\$(grep -c a file); case \$x in ''|*[!0-9]*) exit 1;; esac; [ \"\$x\" -gt 0 ] && echo \$((x + 1))",
            "pid=\$(pidof app); case \"\$pid\" in ''|*[!0-9]*) exit 1;; *) kill \"\$pid\";; esac",
            "pid=\$(pidof app); case \"\$pid\" in ''|*[!0-9]*) echo bad;; *) kill \"\$pid\";; esac",
            "i=1; i=\$((i + 1)); echo \$((i + 1))",
        )) {
            org.junit.Assert.assertNull(command,
                ShellScriptSyntaxGuard.arithmeticGuardNote(command))
        }
        // Prepare inserts no warning for the validated shape.
        val validated =
            "pid=\$(pidof app); case \"\$pid\" in ''|*[!0-9]*) exit 1;; esac; kill \"\$pid\""
        assertEquals(validated, prepare(validated))
        // Still warn: empty-risk and other unvalidated shapes.
        for (command in listOf(
            // No empty alternative: empty matches no non-digit.
            "pid=\$(pidof app); case \"\$pid\" in *[!0-9]*) exit 1;; esac; kill \"\$pid\"",
            // Reject branch does not leave the path.
            "pid=\$(pidof app); case \"\$pid\" in ''|*[!0-9]*) echo bad;; esac; kill \"\$pid\"",
            // Validation after the use.
            "pid=\$(pidof app); kill \"\$pid\"; case \"\$pid\" in ''|*[!0-9]*) exit 1;; esac",
            // Validation for a different variable.
            "pid=\$(pidof app); other=\$(pidof other); case \"\$other\" in ''|*[!0-9]*) exit 1;; esac; kill \"\$pid\"",
            // Reassigned from a substitution after validation.
            "pid=\$(pidof app); case \"\$pid\" in ''|*[!0-9]*) exit 1;; esac; pid=\$(pidof app); kill \"\$pid\"",
            // No validation at all, and direct substitution kill.
            "pid=\$(pidof app); kill \$pid",
            "kill \$(pidof app)",
            "x=\$(grep -c a file); echo \$((x + 1))",
        )) {
            org.junit.Assert.assertNotNull(command,
                ShellScriptSyntaxGuard.arithmeticGuardNote(command))
        }
    }

    @Test fun pythonNullableJsonGuard() {
        for (command in listOf(
            "python3 - <<'PY'\nimport json\nd=json.load(open('x.json'))\nprint(d.get('name').endswith('.png'))\nPY",
            "python3 -c \"import json,sys; d=json.load(sys.stdin); print(d['name'].strip())\"",
            "python3 - <<'PY'\nname = row.get('name')\nprint(name.strip())\nPY",
        )) {
            org.junit.Assert.assertNotNull(command,
                ShellScriptSyntaxGuard.pythonNullableNote(command))
        }
        for (command in listOf(
            "python3 - <<'PY'\nname = row.get('name') or ''\nprint(name.strip())\nPY",
            "python3 - <<'PY'\nname = row.get('name')\nif isinstance(name, str): print(name.strip())\nPY",
            "python3 - <<'PY'\nprint((row.get('name') or '').endswith('.png'))\nPY",
            "echo hello.strip()",
            // Chained .get with a non-null default is guarded.
            "python3 - <<'PY'\nprint(row.get('name', '').strip())\nPY",
            // Variable assignment with non-null default is guarded
            // (Dec 30, 2026 worldbook edit false positive).
            "python3 - <<'PY'\nc = e.get(\"content\", \"\")\nprint(c.rstrip())\nPY",
        )) {
            org.junit.Assert.assertNull(command,
                ShellScriptSyntaxGuard.pythonNullableNote(command))
        }
        org.junit.Assert.assertNotNull(
            ShellScriptSyntaxGuard.pythonNullableNote(
                "python3 - <<'PY'\nprint(row.get('name', None).strip())\nPY"))
        org.junit.Assert.assertNotNull(
            ShellScriptSyntaxGuard.pythonNullableNote(
                "python3 - <<'PY'\nc = e.get(\"content\", None)\nprint(c.rstrip())\nPY"))
        // A guard that only appears after the unguarded use does not
        // silence the note (beforeUse scope).
        org.junit.Assert.assertNotNull(
            ShellScriptSyntaxGuard.pythonNullableNote(
                "python3 - <<'PY'\nname = row.get('name')\nprint(name.strip())\n" +
                    "safe = (name or '')\nPY"))
    }
}
