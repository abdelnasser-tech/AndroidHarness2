package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellGrantTest {

    @Test fun `grant binds the exact normalized command`() {
        val allowed = setOf(ShellPolicy.grantKey("shell", "ls -la /etc"))
        assertTrue(ShellPolicy.isGranted("shell", "ls -la /etc", allowed))
        assertTrue(ShellPolicy.isGranted("shell", "  ls   -la   /etc  ", allowed))
        // The old two-token key approved all of these; none may reuse it now.
        assertFalse(ShellPolicy.isGranted("shell", "ls -la /root", allowed))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la", allowed))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la /etc /root", allowed))
    }

    @Test fun `chaining and expansion are never grantable`() {
        for (cmd in listOf(
            "git status; rm -rf x",
            "ls -la && cat /etc/passwd",
            "ls -la || id",
            "ls -la | tee /tmp/x",
            "cat file > /tmp/x",
            "cat < /etc/passwd",
            "echo \$(cat secret)",
            "echo `cat secret`",
            "echo \$HOME",
            "echo \"\$HOME\"",
            "ls \${PWD}",
            "ls\nrm -rf x",
            "(ls -la)",
            "diff <(ls) <(ls -la)",
            "FOO=bar ls -la",
            "./script.sh --check",
            "scripts/run.sh",
            "ls 'unterminated",
        )) {
            assertFalse(cmd, ShellPolicy.isGrantableCommand(cmd))
            val key = ShellPolicy.grantKey("shell", cmd)
            assertTrue(cmd, key.contains("#once:"))
            assertFalse(cmd, ShellPolicy.isGranted("shell", cmd, setOf(key)))
        }
    }

    @Test fun `open-ended commands are never grantable`() {
        for (cmd in listOf(
            "git status", "git log --oneline", "make test", "npm test", "npx tsc",
            "find . -name x", "tar -cf a.tar .", "gradle test", "./gradlew test",
            "python3 main.py", "python3.11 main.py", "node server.js", "bash -c ls",
            "curl https://example.com", "rm file", "sed -i s/a/b/ file", "awk '{print}' file",
            "/usr/bin/git status", "cargo test", "docker ps", "ssh host", "cp a b",
        )) {
            assertFalse(cmd, ShellPolicy.isGrantableCommand(cmd))
        }
    }

    @Test fun `plain bounded commands stay grantable`() {
        for (cmd in listOf(
            "ls -la", "ls -la /etc", "cat README.md", "grep -rn TODO app/src",
            "echo 'a; b'", "echo 'price is \$5'", "wc -l file.txt", "id -u",
            "/bin/ls -la", "stat file", "sha256sum file",
        )) {
            assertTrue(cmd, ShellPolicy.isGrantableCommand(cmd))
        }
        assertEquals("shell#ls -la /etc", ShellPolicy.grantKey("shell", "ls  -la   /etc"))
    }

    @Test fun `old two-token grants only match the identical short command`() {
        val legacy = setOf("shell#ls -la", "shell#git status")
        assertTrue(ShellPolicy.isGranted("shell", "ls -la", legacy))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la /etc", legacy))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la; rm -rf x", legacy))
        // git is open-ended now: the legacy key is dead even for the same text.
        assertFalse(ShellPolicy.isGranted("shell", "git status", legacy))
        assertFalse(ShellPolicy.isGranted("shell", "git status; rm -rf x", legacy))
    }

    @Test fun `grants stay namespaced by tool`() {
        val key = ShellPolicy.grantKey("shell", "ls -la")
        assertFalse(ShellPolicy.isGranted("shell_background", "ls -la", setOf(key)))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la", setOf("shell")))
    }
}
