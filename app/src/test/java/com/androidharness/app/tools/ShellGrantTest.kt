package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertEquals("shell#access=auto;cwd=.;ls -la /etc", ShellPolicy.grantKey("shell", "ls  -la   /etc"))
    }

    @Test fun `legacy grants without backend and cwd never match`() {
        // Pre-fix keys bound neither access nor cwd; they are dead and the
        // user is re-asked once, even for the identical command text.
        val legacy = setOf("shell#ls -la", "shell#git status")
        assertFalse(ShellPolicy.isGranted("shell", "ls -la", legacy))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la /etc", legacy))
        assertFalse(ShellPolicy.isGranted("shell", "git status", legacy))
    }

    @Test fun `grant binds backend access and cwd`() {
        val appGrant = setOf(ShellPolicy.grantKey("shell", "cat config.json"))
        assertTrue(ShellPolicy.isGranted("shell", "cat config.json", appGrant))
        assertTrue(ShellPolicy.isGranted("shell", "cat config.json", appGrant, access = "auto", cwd = "."))
        // Same text, stronger backend or different directory: re-ask.
        assertFalse(ShellPolicy.isGranted("shell", "cat config.json", appGrant, access = "root"))
        assertFalse(ShellPolicy.isGranted("shell", "cat config.json", appGrant, access = "shizuku"))
        assertFalse(ShellPolicy.isGranted("shell", "cat config.json", appGrant, cwd = "sub"))
        val rootGrant = setOf(ShellPolicy.grantKey("shell", "cat config.json", access = "root", cwd = "sub"))
        assertTrue(ShellPolicy.isGranted("shell", "cat config.json", rootGrant, access = "root", cwd = "./sub/"))
        assertFalse(ShellPolicy.isGranted("shell", "cat config.json", rootGrant))
        // Unknown backends are never grantable.
        assertTrue(ShellPolicy.grantKey("shell", "ls -la", access = "bogus").contains("#once:"))
    }

    @Test fun `once keys bind backend cwd and exact command`() {
        // Non-grantable command approved for this run as the app UID:
        // the same text as root, via Shizuku, or in another directory
        // is a different key and re-asks.
        val app = ShellPolicy.grantKey("shell", "rm build/out.bin")
        assertTrue(app.contains("#once:"))
        assertNotEquals(app, ShellPolicy.grantKey("shell", "rm build/out.bin", access = "root"))
        assertNotEquals(app, ShellPolicy.grantKey("shell", "rm build/out.bin", access = "shizuku"))
        assertNotEquals(app, ShellPolicy.grantKey("shell", "rm build/out.bin", cwd = "sub"))
        assertNotEquals(app, ShellPolicy.grantKey("shell", "rm build/other.bin"))
        assertEquals(app, ShellPolicy.grantKey("shell", "rm build/out.bin", access = "auto", cwd = "."))
        // Full SHA-256 digest, not a collision-prone 32-bit hash.
        assertEquals(64, app.substringAfter("#once:").length)
    }

    @Test fun `globs device tools and mutable absolute executables are never grantable`() {
        for (cmd in listOf(
            "cat *", "cat *.txt", "ls ?", "cat file[0-9]", "cat {a,b}.txt",
            "cat ~/secret", "cat ~user/secret", "echo ~",
            "/storage/emulated/0/proj/tool --check", "/data/local/tmp/tool",
            "/data/data/com.androidharness.app2/files/tool", "/sdcard/tool",
            "pm list packages", "am start -n x/y", "cmd package list packages",
            "settings get secure android_id", "content query --uri content://x",
            "input tap 100 200", "dumpsys package com.example", "logcat -d",
            "printenv", "run-as com.example id", "app_process /system/bin x",
            "sqlite3 app.db .tables", "aria2c https://example.com/x",
            "toybox ls -la", "/system/bin/toybox ls", "/system/bin/pm list",
        )) {
            assertFalse(cmd, ShellPolicy.isGrantableCommand(cmd))
            val key = ShellPolicy.grantKey("shell", cmd)
            assertTrue(cmd, key.contains("#once:"))
            assertFalse(cmd, ShellPolicy.isGranted("shell", cmd, setOf(key)))
        }
        // Quoted expansion characters are literal; system executables stay grantable.
        for (cmd in listOf(
            "echo '*'", "grep 'a*b' file.txt", "echo \"~\"",
            "/system/bin/ls -la", "/vendor/bin/id", "/apex/com.android.runtime/bin/ls",
            "/bin/ls -la", "/usr/bin/wc -l file.txt",
        )) {
            assertTrue(cmd, ShellPolicy.isGrantableCommand(cmd))
        }
    }

    @Test fun `grants stay namespaced by tool`() {
        val key = ShellPolicy.grantKey("shell", "ls -la")
        assertFalse(ShellPolicy.isGranted("shell_background", "ls -la", setOf(key)))
        assertFalse(ShellPolicy.isGranted("shell", "ls -la", setOf("shell")))
    }
}
