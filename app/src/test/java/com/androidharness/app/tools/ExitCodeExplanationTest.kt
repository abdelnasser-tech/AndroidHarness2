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
            "./build.sh && rg needle src" to 1,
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
        // diff/test results are explained, never flipped to success
        // by the no-match path.
        assertFalse(shellExitNoMatchInformational("diff a.txt b.txt", 1, "", false))
        assertFalse(shellExitNoMatchInformational("test -f file.txt", 1, "", false))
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
}
