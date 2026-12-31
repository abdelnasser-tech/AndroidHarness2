package com.androidharness.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitCodeExplanationTest {
    @Test fun knownCodesExplainedPlainly() {
        assertTrue(exitCodeExplanation(126)!!.contains("not executable"))
        assertTrue(exitCodeExplanation(127)!!.contains("command not found"))
        assertTrue(exitCodeExplanation(130)!!.contains("SIGINT"))
        assertTrue(exitCodeExplanation(137)!!.contains("SIGKILL"))
        // Device case: dumpsys | head exit 141 is the consumer closing
        // the pipe, not the producer failing.
        val pipe = exitCodeExplanation(141)!!
        assertTrue(pipe.contains("SIGPIPE"))
        assertTrue(pipe.contains("did not necessarily fail"))
        assertTrue(pipe.contains("redirect to a file"))
    }

    @Test fun genericCodesAudited() {
        assertTrue(exitCodeExplanation(2)!!.contains("misuse"))
        assertTrue(exitCodeExplanation(124)!!.contains("timeout"))
        assertTrue(exitCodeExplanation(125)!!.contains("wrapper itself failed"))
        assertTrue(exitCodeExplanation(128)!!.contains("git fatal"))
    }

    @Test fun ordinaryCodesStayLean() {
        // Bare 1 and 255 are too ambiguous to gloss without context.
        for (code in listOf(0, 1, 255, -1, 42)) {
            assertNull("code $code", exitCodeExplanation(code))
        }
        // A real failure keeps no softening gloss.
        assertNull(exitCodeExplanation(1, "make test", ""))
        assertNull(exitCodeExplanation(255, "frobnicate --all", ""))
        assertTrue(exitCodeExplanation(2, "ls --bogus", "ls: bad option")!!
            .contains("misuse"))
    }

    @Test fun finalGrepNoMatchIsInformational() {
        // Device case: output before the final grep was fine, the grep
        // matched nothing, and a raw "exit code: 2" read as failure.
        val note = exitCodeExplanation(2, "ls -la; grep needle file.txt", "")!!
        assertTrue(note.contains("likely no matches found"))
        assertTrue(note.contains("informational, not a failure"))
        assertTrue(note.contains("pipefail"))
        for ((command, code) in listOf(
            "grep -rn needle src" to 1,
            "grep -rn needle src" to 2,
            "ls -la; grep needle file.txt" to 2,
            "cat file.txt | grep needle" to 2,
            "false || grep needle file.txt" to 1,
            "grep 'a; b' file.txt" to 1,
            "FOO=1 /usr/bin/grep needle file.txt" to 1,
            "sudo grep needle file.txt" to 1,
            "timeout 5 grep needle file.txt" to 1,
            "busybox grep needle file.txt" to 1,
            "git grep needle" to 1,
            "git -c safe.directory='*' grep needle" to 1,
            "grep needle <<<\"haystack\"" to 1,
            "cat <<EOF\nhello\nEOF\ngrep needle file.txt" to 1,
            "cat <<EOF; grep needle file.txt\nhello\nEOF" to 1,
        )) {
            assertTrue(command, shellExitNoMatchInformational(command, code, "", false))
            assertTrue(command, exitCodeExplanation(code, command, "")!!
                .contains("no matches"))
        }
    }

    @Test fun grepErrorsAndNonFinalGrepStayFailures() {
        for ((command, code, stderr) in listOf(
            // A grep error writes to stderr: a real failure.
            Triple("grep needle missing.txt", 2, "grep: missing.txt: No such file"),
            Triple("ls; grep needle missing.txt", 2, "grep: missing.txt: No such file"),
            Triple("grep '[invalid' file.txt", 2, "grep: Invalid regular expression"),
            // Stderr redirected away hides the error: cannot tell.
            Triple("grep needle file.txt 2>/dev/null", 2, ""),
            Triple("grep needle file.txt 2>&1", 2, ""),
            // Negation inverts the meaning.
            Triple("! grep needle file.txt", 1, ""),
            // Grep is not the final command/stage.
            Triple("grep needle file.txt || echo none", 1, ""),
            Triple("grep needle file.txt; echo done", 1, ""),
            Triple("grep needle file.txt | wc -l", 1, ""),
            Triple("echo \$(grep needle file.txt)", 1, ""),
            Triple("echo 'a; grep needle'", 1, ""),
            Triple("echo hi # ; grep needle", 1, ""),
            // Grep inside a heredoc body is script text, not a stage.
            Triple("python3 <<'EOF'\ngrep needle\nEOF", 1, ""),
            Triple("python3 <<'PY'\nprint('grep')\nPY", 2, ""),
        )) {
            assertFalse(command, shellExitNoMatchInformational(command, code, stderr, false))
        }
        assertFalse(shellExitNoMatchInformational("grep needle file.txt", 1, "", true))
        assertFalse(shellExitNoMatchInformational("grep needle file.txt", 3, "", false))
        val error = exitCodeExplanation(
            2, "grep needle missing.txt", "grep: missing.txt: No such file")!!
        assertTrue(error.contains("grep/rg error"))
        assertTrue(error.contains("not merely no matches"))
        val hidden = exitCodeExplanation(2, "grep needle file.txt 2>/dev/null", "")!!
        assertTrue(hidden.contains("redirected"))
        assertTrue(hidden.contains("not treated as"))
    }

    @Test fun contextualExitOneAndTwo() {
        assertTrue(exitCodeExplanation(1, "diff a.txt b.txt", "")!!
            .contains("differences found"))
        assertTrue(exitCodeExplanation(1, "cmp a.bin b.bin", "")!!
            .contains("differences found"))
        assertTrue(exitCodeExplanation(1, "git diff --stat", "")!!
            .contains("differences found"))
        assertTrue(exitCodeExplanation(2, "diff a.txt missing.txt", "diff: missing")!!
            .contains("trouble"))
        assertTrue(exitCodeExplanation(1, "test -f file.txt", "")!!
            .contains("condition is false"))
        assertTrue(exitCodeExplanation(1, "[ -f file.txt ]", "")!!
            .contains("condition is false"))
        assertTrue(exitCodeExplanation(2, "test -f", "test: argument expected")!!
            .contains("syntax/usage"))
        // diff/test/pidof exit 1 is informational when attributable.
        assertTrue(shellExitNoMatchInformational("diff a.txt b.txt", 1, "", false))
        assertTrue(shellExitNoMatchInformational("test -f file.txt", 1, "", false))
        assertTrue(shellExitNoMatchInformational("pidof com.example", 1, "", false))
        assertFalse(shellExitNoMatchInformational("diff a.txt b.txt", 2, "", false))
        assertFalse(shellExitNoMatchInformational("false; diff a.txt b.txt", 1, "", false))
        assertFalse(shellExitNoMatchInformational("./build.sh && rg needle src", 1, "", false))
        assertFalse(shellExitNoMatchInformational("false | grep needle", 1, "", false))
    }

    @Test fun contextualGitAndSshCodes() {
        assertTrue(exitCodeExplanation(128, "git push origin main", "fatal: auth")!!
            .contains("git fatal error"))
        assertTrue(exitCodeExplanation(
            128, "git -c safe.directory='*' -c gc.auto=0 push", "fatal: auth")!!
            .contains("git fatal error"))
        assertTrue(exitCodeExplanation(255, "ssh host uptime", "Permission denied")!!
            .contains("ssh connection itself failed"))
        assertTrue(exitCodeExplanation(255, "scp file host:/tmp/", "lost connection")!!
            .contains("ssh connection itself failed"))
        assertTrue(exitCodeExplanation(255, "git fetch origin", "ssh: connect failed")!!
            .contains("ssh connection itself failed"))
        assertTrue(exitCodeExplanation(124, "timeout 5 sleep 60", "")!!
            .contains("timeout"))
    }

    @Test fun chainFailureAfterHeredocCrashIsNamed() {
        // Device incident: python heredoc crashed, chained ls/head
        // then ran on the file it never wrote (1 failure -> 3).
        val command = "python3 <<'PY'\nraise ValueError('x')\nPY\nls -l out.txt\nhead out.txt"
        val stderr = "Traceback (most recent call last):\nValueError: x\n" +
            "ls: out.txt: No such file or directory\n" +
            "head: cannot open 'out.txt' for reading: No such file or directory"
        val note = shellChainFailureNote(command, 1, stderr)!!
        assertTrue(note.contains("run unconditionally"))
        assertTrue(note.contains("Likely failed stage: 1 of 3"))
        assertTrue(note.contains("python3"))
        assertTrue(note.contains("compound that first failure"))
        assertTrue(note.contains("join dependent stages with &&"))
    }

    @Test fun maskedChainFailureWithExitZeroIsNamed() {
        // Later stage succeeds on a stale file: exit 0 masks crash.
        val note = shellChainFailureNote(
            "python3 gen.py; ls -l out.txt", 0,
            "Traceback (most recent call last):\nValueError: bad input")!!
        assertTrue(note.contains("masked"))
        assertTrue(note.contains("missing or stale"))
        assertTrue(note.contains("Likely failed stage: 1 of 2"))
        // Semicolon chain whose final stage reports the missing file.
        val missing = shellChainFailureNote(
            "python3 gen.py\nhead out.txt", 1,
            "head: cannot open 'out.txt': No such file or directory")!!
        assertTrue(missing.contains("Likely failed stage: 2 of 2"))
    }

    @Test fun intentionalChainsStayLean() {
        // && is already fail-fast, || is intentional fallback.
        assertNull(shellChainFailureNote(
            "python3 gen.py && ls out.txt", 1, "ValueError: x"))
        assertNull(shellChainFailureNote(
            "python3 gen.py || echo failed", 0, "ValueError: x"))
        assertNull(shellChainFailureNote(
            "python3 gen.py || true; ls out.txt", 0, "ValueError: x"))
        // Already fail-fast, or status captured by the caller.
        assertNull(shellChainFailureNote(
            "set -e; python3 gen.py; ls out.txt", 1, "ValueError: x"))
        assertNull(shellChainFailureNote(
            "python3 gen.py; echo exit:\$?", 0, "ValueError: x"))
        // Single stage, clean chain, silent two-stage failure.
        assertNull(shellChainFailureNote("python3 gen.py", 1, "ValueError: x"))
        assertNull(shellChainFailureNote("ls; pwd", 0, ""))
        assertNull(shellChainFailureNote("id; df -h; cat missing", 1, "No such file"))
        org.junit.Assert.assertNotNull(shellChainFailureNote(
            "dumpsys battery set level 1; cat missing", 1, "No such file"))
        assertNull(shellChainFailureNote("make; ls out", 1, ""))
        // Separators inside quotes/heredoc bodies are not stages.
        assertNull(shellChainFailureNote(
            "python3 <<'PY'\nprint('a; b')\nPY", 1, "ValueError: x"))
        assertNull(shellChainFailureNote(
            "echo 'a; b'", 0, "ValueError: not a real crash"))
    }

    @Test fun ghBadInterpreterPermissionRelativePathExactRegression() {
        val note = exitCodeExplanation(
            126, "./tools/gh runs list",
            "bash: ./tools/gh: /usr/bin/python3: bad interpreter: Permission denied",
            "/workspace/project")!!
        assertTrue(note.contains("bad interpreter"))
        assertTrue(note.contains("cwd /workspace/project"))
        assertTrue(note.contains("python3 path/to/gh"))
        assertTrue(note.contains("do not assume chmod"))
    }

    @Test fun ghBadInterpreterChainExitMaskingExactRegression() {
        val note = shellChainFailureNote(
            "./tools/gh runs list; echo done", 0,
            "bash: ./tools/gh: bad interpreter: Permission denied")!!
        assertTrue(note.contains("masked"))
        assertTrue(note.contains("final stage"))
    }

    @Test fun pilMissingPreflightFallbackExactRegression() {
        val note = exitCodeExplanation(
            1, "python3 analyze.py image.png",
            "ModuleNotFoundError: No module named 'PIL'")!!
        assertTrue(note.contains("Preflight"))
        assertTrue(note.contains("built-in"))
        assertTrue(note.contains("do not retry"))
    }

    @Test fun silentTrailingEchoTrueColonExitZeroMaskUnknownStage() {
        for (command in listOf(
            "false; echo ok", "python3 gen.py; true", "make; :",
            "make; exit 0", "false & echo ok",
        )) {
            val note = shellChainFailureNote(command, 0, "")!!
            assertTrue(command, note.contains("masked"))
            assertTrue(command, note.contains("unknown"))
        }
        assertNull(shellChainFailureNote("ls; echo done", 0, ""))
        assertNull(shellChainFailureNote("make && echo done", 0, ""))
        assertNull(shellChainFailureNote("make; echo exit:\$?", 0, ""))
    }

    @Test fun ffmpegMissingPreflightGuidance() {
        val note = exitCodeExplanation(
            0, "python3 frames.py video.mp4; echo SHELL_DONE",
            "FileNotFoundError: [Errno 2] No such file or directory: 'ffprobe'")!!
        assertTrue(note.contains("pkg_install"))
        assertTrue(note.contains("shutil.which"))
        assertTrue(note.contains("without extracted frames"))
    }
    @Test fun unicodeDecodeErrorsReplaceGuidance() {
        val note = exitCodeExplanation(
            0, "python3 probe.py; echo SHELL_DONE",
            "UnicodeDecodeError: 'utf-8' codec can't decode byte 0xc0 in position 1644895: invalid start byte")!!
        assertTrue(note.contains("errors='replace'"))
        assertTrue(note.contains("decode('utf-8', 'replace')"))
        assertTrue(note.contains("before decoding"))
        assertTrue(note.contains("logcat -d -t"))
    }

    @Test fun findWriteFlagsAreNotReadOnly() {
        for (flag in listOf("-delete", "-exec rm {} \\", "-execdir rm {} \\",
            "-ok rm {} \\", "-fprintf /tmp/out %p", "-fls /tmp/out")) {
            assertFalse(flag, shellStageReadOnlyOrHarmless("find /tmp/x $flag"))
        }
        assertTrue(shellStageReadOnlyOrHarmless("find /tmp/x -name '*.jpg' -print"))
    }

    @Test fun auditSemicolonReadOnlyStagesNeedNoChainWarning() {
        // Audit sweep shape: independent dumpsys/content/pidof/cat/
        // grep/head stages joined by semicolons. One stage reporting
        // a missing file must not turn the sweep into a chain warning.
        val stderr = "cat: /sys/missing: No such file or directory"
        for (command in listOf(
            "dumpsys battery; content query --uri content://media/external/file --projection _id; pidof com.example; cat /proc/uptime; grep needle file.txt; head -n 5 file.txt",
            "echo ==battery==; dumpsys battery 2>/dev/null | grep -E 'level|status'; dumpsys power | grep -i wake; pidof com.example",
            "dumpsys bluetooth_manager | head -n 40; content query --uri content://media/external/images/media | grep -c Row; cat /sys/class/power_supply/battery/store_mode 2>&1 | head",
            "cmd content query --uri content://media/external/file; dumpsys thermalservice | head -n 20; pidof com.android.bluetooth; cat /proc/uptime",
            "su -c 'dumpsys battery'; content query --uri content://media/external/file; pidof com.example; grep needle file.txt",
            "echo pid=\$(pidof com.example); dumpsys battery; cat /proc/uptime; head -n 5 file.txt",
            "timeout 5 dumpsys battery; content query --uri content://media/external/file; cat /proc/uptime",
            "dumpsys batterystats --charged | grep -i bluetooth; settings get global bluetooth_on; pm list packages | grep example; cat /proc/uptime",
        )) {
            assertNull(command, shellChainFailureNote(command, 0, stderr))
            assertNull(command, shellChainFailureNote(command, 1, stderr))
        }
        // Direct classification, mutating forms excluded.
        assertTrue(shellStageReadOnlyOrHarmless(
            "content query --uri content://media/external/file --projection _id"))
        assertTrue(shellStageReadOnlyOrHarmless("cmd content query --uri content://x"))
        assertTrue(shellStageReadOnlyOrHarmless("dumpsys battery | grep level"))
        assertTrue(shellStageReadOnlyOrHarmless("cat /proc/uptime 2>&1"))
        assertTrue(shellStageReadOnlyOrHarmless("cat /proc/uptime 2>/dev/null"))
        assertFalse(shellStageReadOnlyOrHarmless(
            "content delete --uri content://media/external/file/1"))
        assertFalse(shellStageReadOnlyOrHarmless("content insert --uri content://x"))
        assertFalse(shellStageReadOnlyOrHarmless("cmd content delete --uri content://x"))
        assertFalse(shellStageReadOnlyOrHarmless("dumpsys battery set level 1"))
        assertFalse(shellStageReadOnlyOrHarmless("dumpsys batterystats --reset"))
        assertFalse(shellStageReadOnlyOrHarmless("settings put global bluetooth_on 0"))
        assertFalse(shellStageReadOnlyOrHarmless("pm disable com.example"))
        assertFalse(shellStageReadOnlyOrHarmless("cat /proc/uptime > /tmp/out"))
        assertFalse(shellStageReadOnlyOrHarmless("su -c 'content delete --uri content://x'"))
        assertFalse(shellStageReadOnlyOrHarmless("echo \$(rm /tmp/x)"))
    }

    @Test fun mutatingAndDependentChainsStillWarn() {
        val stderr = "cat: /missing: No such file or directory"
        for (command in listOf(
            // Mutating stage in an otherwise read-only sweep.
            "content delete --uri content://media/external/file/1; cat /missing; head file.txt",
            "dumpsys battery set level 1; cat /missing; head file.txt",
            "settings put global bluetooth_on 0; dumpsys battery; cat /missing",
            // Dependent stage expands a variable assigned earlier.
            "OUT=/missing; cat \$OUT; head file.txt",
            "pid=\$(pidof com.example); cat /proc/\$pid/status; head file.txt",
            // Shell-state stage makes later stages dependent.
            "cd /missing; cat file.txt; head file.txt",
            "export OUT=/missing; cat file.txt; head file.txt",
            // Producer stage is unknown/mutating by shape.
            "python3 gen.py; head out.txt; cat /missing",
        )) {
            org.junit.Assert.assertNotNull(command,
                shellChainFailureNote(command, 0, stderr))
        }
    }

    @Test fun advisoryOnlyStderrStaysClean() {
        val advisory = "[note: Python JSON fields are nullable; guard before str " +
            "methods. Unguarded null crashes with AttributeError: 'NoneType' " +
            "object has no attribute.]"
        // Advisory-only stderr at exit 0: no chain note, no footer,
        // result stays ok. The note contains AttributeError verbatim.
        assertNull(shellChainFailureNote(
            "python3 parse.py; echo done; date", 0, advisory))
        assertNull(stderrErrorFooter(0, advisory))
        assertTrue(shellResultOk(false, 0, false, false, false, false, advisory))
        assertNull(ShellErrorClassifier.classify(
            "python3 parse.py", 0, "ok", advisory))
        assertNull(ShellErrorClassifier.maskedChildFailure(
            0, "ok", advisory, "python3 parse.py"))
    }

    @Test fun realFailurePlusAdvisoryStillFlags() {
        val advisory = "[note: Python JSON fields are nullable; " +
            "AttributeError: 'NoneType' object has no attribute.]"
        val real = advisory + "\nTraceback (most recent call last):\n" +
            "AttributeError: 'NoneType' object has no attribute 'strip'"
        assertTrue(shellChainFailureNote(
            "python3 parse.py; echo done; date", 0, real) != null)
        assertTrue(stderrErrorFooter(0, real) != null)
        assertFalse(shellResultOk(false, 0, false, false, false, false, real))
        val c = ShellErrorClassifier.classify("python3 parse.py", 1, "", real)
        assertTrue(c != null && c.kind == ShellErrorClassifier.Kind.TERMINAL)
    }

    @Test fun maskedGrepChainStillFlags() {
        val note = shellChainFailureNote(
            "grep -n clip missing.txt; cp a.txt b.txt; date", 0,
            "grep: missing.txt: No such file or directory")
        assertTrue(note != null && note.contains("masked"))
    }

    @Test fun expectedProbeExit1CleanExit2Flags() {
        val diffOut = "1c1\n< old\n---\n> new"
        // Diff differing, exit 1, empty stderr, hunk header: clean.
        assertTrue(expectedProbeExit1("diff a.txt b.txt", 1, diffOut, ""))
        assertTrue(expectedProbeExit1("diff -u a.txt b.txt", 1,
            "@@ -1 +1 @@\n-old\n+new", ""))
        assertNull(ShellErrorClassifier.classify(
            "diff a.txt b.txt", 1, diffOut, ""))
        assertNull(shellChainFailureNote(
            "ls; diff a.txt b.txt", 1, "", diffOut))
        // Diff without hunk header or with stderr: not informational.
        assertFalse(expectedProbeExit1("diff a.txt b.txt", 1, "files differ", ""))
        assertFalse(expectedProbeExit1("diff a.txt b.txt", 1, diffOut,
            "diff: a.txt: No such file or directory"))
        // Diff missing file exit 2 still flags.
        assertFalse(expectedProbeExit1("diff missing.txt b.txt", 2, "",
            "diff: missing.txt: No such file or directory"))
        assertTrue(ShellErrorClassifier.classify(
            "diff missing.txt b.txt", 2, "",
            "diff: missing.txt: No such file or directory") != null)
        // Grep no match captured explicitly: clean, no chain note.
        assertTrue(expectedProbeExit1(
            "grep -n clip file.txt; echo rc=$?", 0, "rc=1", ""))
        assertNull(shellChainFailureNote(
            "grep -n clip file.txt; echo rc=$?", 0, "", "rc=1"))
        // Cmp differ exit 1 clean.
        assertTrue(expectedProbeExit1("cmp a.bin b.bin", 1,
            "a.bin b.bin differ: byte 3, line 1", ""))
    }

    @Test fun nonzeroChainNamesExactFinalStage() {
        // Dec 30, 2026 strict-rule edit shape: mutation and verify
        // passed in stdout, hidden final stage exited 1. The note
        // names the final stage exactly, not "one of N stages".
        val note = shellChainFailureNote(
            "python3 edit.py; echo verify:; grep -F -c strict-rule entries.json; test -f missing.flag",
            1, "", "worldbook written\njson valid\nverify:\n1")
        assertTrue(note != null)
        assertTrue(note!!.contains("final stage"))
        assertTrue(note.contains("test -f missing.flag"))
        assertTrue(!note.contains("One of the"))
    }

    @Test fun expectedProbePipelineProducerExit1Clean() {
        // grep zero matches piped to head under pipefail: exit 1,
        // clean stderr, expected empty probe, not unknown failure.
        assertTrue(expectedProbeExit1(
            "grep -o 'console-error' out.txt | head -n 10", 1, "", ""))
        assertNull(ShellErrorClassifier.classify(
            "grep -o 'console-error' out.txt | head -n 10", 1, "", ""))
        // Earlier chain output does not defeat the producer check.
        assertTrue(expectedProbeExit1(
            "echo section; grep -o 'console-error' out.txt | head -n 10",
            1, "section", ""))
        assertNull(shellChainFailureNote(
            "echo a; echo b; grep -o 'console-error' out.txt | head -n 10",
            1, "", "a\nb"))
        // Other benign filters and producer variants.
        assertTrue(expectedProbeExit1(
            "rg -n clip file.txt | tail -n 5", 1, "", ""))
        assertTrue(expectedProbeExit1(
            "git grep -n clip | sort | uniq | head -n 10", 1, "", ""))
        assertTrue(expectedProbeExit1(
            "egrep -n clip file.txt | cut -c1-80", 1, "", ""))
        // Missing file: grep exit 2 with stderr still flags.
        assertFalse(expectedProbeExit1(
            "grep -n clip missing.txt | head -n 10", 2, "",
            "grep: missing.txt: No such file or directory"))
        assertTrue(ShellErrorClassifier.classify(
            "grep -n clip missing.txt | head -n 10", 2, "",
            "grep: missing.txt: No such file or directory") != null)
        // Stderr redirected away or negated producer: not clean.
        assertFalse(expectedProbeExit1(
            "grep -n clip missing.txt 2>/dev/null | head -n 10", 1, "", ""))
        assertFalse(expectedProbeExit1(
            "! grep -n clip file.txt | head -n 10", 1, "", ""))
        // Non-benign downstream stage does not get the lookback.
        assertFalse(expectedProbeExit1(
            "grep -n clip file.txt | python3 parse.py", 1, "", ""))
    }

    @Test fun chainNoteEmptyStderrWording() {
        val note = shellChainFailureNote(
            "python3 gen.py; head out.txt; cat other.txt", 1, "")
        assertTrue(note != null)
        assertFalse(note!!.contains("stderr above says which"))
        // Nonzero exit names the exact final stage (4.1-173).
        assertTrue(note.contains("final stage"))
        assertTrue(note.contains("cat other.txt"))
        assertTrue(note.contains("check stdout"))
    }

    @Test fun livenessGrepExit1NotExpectedProbe() {
        assertFalse(expectedProbeExit1(
            "ps -A | grep daemon | head -n 10", 1, "", ""))
        assertFalse(expectedProbeExit1(
            "dumpsys thermalservice | grep siop | head", 1, "", ""))
        assertTrue(expectedProbeExit1(
            "grep daemon notes.txt | head -n 10", 1, "", ""))
    }
}
