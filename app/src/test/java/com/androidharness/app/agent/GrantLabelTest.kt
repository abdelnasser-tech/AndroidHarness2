package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantLabelTest {
    private val digest = "9f2c41aa" + "b".repeat(56)

    @Test fun exactKeyShowsToolAndShortFingerprintOnly() {
        val label = grantLabel("delete_file#args:$digest")
        assertEquals("Delete file", label.title)
        assertEquals(GrantLabel.Detail.ExactCall("9f2c41aa"), label.detail)
        assertNull(label.monospace)
        assertFalse(label.toString().contains(digest))
    }

    @Test fun exactKeysDifferOnlyInFingerprint() {
        val a = grantLabel("write_file#args:$digest")
        val b = grantLabel("write_file#args:" + "0".repeat(64))
        assertEquals(a.title, b.title)
        assertFalse(a.detail == b.detail)
    }

    @Test fun shellKeyShowsBackendCwdAndVerbatimCommand() {
        val label = grantLabel("shell#access=root;cwd=.;git status")
        assertEquals("Shell", label.title)
        assertEquals("root", label.backend)
        assertEquals(GrantLabel.Detail.Cwd("."), label.detail)
        assertEquals("git status", label.monospace)
    }

    @Test fun shellKeyDecodesCwdAndKeepsQuotedSemicolon() {
        val label = grantLabel("shell#access=shizuku;cwd=src%3Btest%23x;echo 'a;b'")
        assertEquals("shizuku", label.backend)
        assertEquals(GrantLabel.Detail.Cwd("src;test#x"), label.detail)
        assertEquals("echo 'a;b'", label.monospace)
    }

    @Test fun autoBackendDoesNotClaimPrivilege() {
        val label = grantLabel("shell_background#access=auto;cwd=.;ls")
        assertEquals("auto", label.backend)
        assertFalse(label.toString().contains("root"))
        assertFalse(label.toString().contains("shizuku"))
    }

    @Test fun onceKeyIsThisRunOnly() {
        val label = grantLabel("http_request#once:$digest")
        assertEquals("Http request", label.title)
        assertEquals(GrantLabel.Detail.OnceOnly, label.detail)
        assertFalse(label.toString().contains(digest))
    }

    @Test fun nameOnlyKeyIsTitleOnly() {
        val label = grantLabel("read_file")
        assertEquals("Read file", label.title)
        assertNull(label.detail)
        assertNull(label.backend)
        assertNull(label.monospace)
    }

    @Test fun workspacePrefixStrippedForEveryKind() {
        assertEquals("Delete file",
            grantLabel("workspace:abc123:delete_file#args:$digest").title)
        assertEquals("git status",
            grantLabel("workspace:abc123:shell#access=root;cwd=.;git status").monospace)
        assertEquals(GrantLabel.Detail.OnceOnly,
            grantLabel("workspace:abc123:http_request#once:$digest").detail)
        assertEquals("Read file", grantLabel("workspace:abc123:read_file").title)
    }

    @Test fun mcpKeyShowsServerAndTool() {
        val label = grantLabel("mcp__github__create_issue#args:$digest")
        assertEquals("Github · Create issue", label.title)
        assertEquals(GrantLabel.Detail.ExactCall("9f2c41aa"), label.detail)
    }

    @Test fun malformedKeysFallThroughRawAndNeverClaimExact() {
        val legacy = grantLabel("shell#git status")
        assertEquals(GrantLabel.Detail.Legacy, legacy.detail)
        assertEquals("git status", legacy.monospace)

        val badArgs = grantLabel("write_file#args:xyz")
        assertEquals(GrantLabel.Detail.Raw("args:xyz"), badArgs.detail)

        val badOnce = grantLabel("http_request#once:not-hex!")
        assertTrue(badOnce.detail is GrantLabel.Detail.Raw)

        val unknown = grantLabel("some_tool#weird:suffix")
        assertEquals(GrantLabel.Detail.Raw("weird:suffix"), unknown.detail)

        // Never crash.
        grantLabel("")
        grantLabel("#")
        grantLabel("workspace::")
        grantLabel("shell#access=banana;cwd=.;ls")
    }

    @Test fun labelDerivationDoesNotMutateKey() {
        val key = "workspace:abc123:shell#access=root;cwd=.;git status"
        grantLabel(key)
        assertEquals("workspace:abc123:shell#access=root;cwd=.;git status", key)
    }
}
