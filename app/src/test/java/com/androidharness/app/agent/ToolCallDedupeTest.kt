package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallDedupeTest {
    private fun call(name: String, args: String) = ToolCallData(id = "1", name = name, argumentsJson = args)

    @Test fun signatureIgnoresKeyOrder() {
        assertEquals(
            ReadOnlyToolCallPolicy.signature(call("read_file", """{"path":"a","offset":1}""")),
            ReadOnlyToolCallPolicy.signature(call("read_file", """{"offset":1,"path":"a"}""")),
        )
    }

    @Test fun readOnlyToolsEligibleMutatingNot() {
        assertTrue(ReadOnlyToolCallPolicy.eligible(call("skill_view", """{"name":"study-guard"}"""), true))
        assertTrue(ReadOnlyToolCallPolicy.eligible(call("read_file", """{"path":"a"}"""), true))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("write_file", """{"path":"a"}"""), false))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("ask_user", """{"question":"x"}"""), true))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("read_screen", "{}"), true))
        // Time-varying and network reads are never cached.
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("web_search", """{"query":"x"}"""), true))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("web_fetch", """{"url":"https://example.com"}"""), true))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("browser_read", "{}"), true))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("env_status", "{}"), true))
        assertFalse(ReadOnlyToolCallPolicy.eligible(call("github_search", """{"query":"x"}"""), true))
    }

    @Test fun shellStatusScriptsAndReadsEligible() {
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("sh .harness/skills/study-guard/app-state.sh"))
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("python3 scripts/app-state.py --json"))
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("cat notes.md | grep -i amboss | head -20"))
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("git status --short && git diff --stat"))
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("ls -la && wc -l app-state.sh"))
        assertTrue(ReadOnlyToolCallPolicy.eligible(
            call("shell", """{"command":"sh app-state.sh"}"""), false))
    }

    @Test fun shellMutationsRejected() {
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("rm -rf build"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("python3 -c 'print(1)'"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("cat a > b"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("sh deploy.sh"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("sh app-state.sh --fix"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("find . -name '*.tmp' -delete"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("git checkout -- ."))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("cat \$(pwd)/secret"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("ls; rm x"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("date"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("python3 scripts/check_status.py"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("sh status.sh"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("ps aux"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("dumpsys activity"))
    }

    @Test fun secondCachedThirdLoopGuarded() {
        val cache = TurnToolCallCache()
        val first = cache.begin("sig") as TurnToolCallCache.Decision.Execute
        cache.finish("sig", first.claim, ToolResult(true, "state"))
        val second = cache.begin("sig") as TurnToolCallCache.Decision.Cached
        assertEquals(2, second.count)
        assertEquals("state", second.result.output)
        val third = cache.begin("sig") as TurnToolCallCache.Decision.Cached
        assertEquals(3, third.count)
        assertTrue(TurnToolCallCache.repeatNote("shell", 3).contains("Loop guard"))
        assertTrue(TurnToolCallCache.repeatNote("shell", 2).contains("Deduped"))
        // History bytes: repeat refusals stay byte-identical as the
        // count rises, no count baked into the prefix.
        assertEquals(TurnToolCallCache.repeatNote("shell", 3),
            TurnToolCallCache.repeatNote("shell", 9))
    }

    @Test fun parallelDuplicateWaitsForFirst() = runBlocking {
        val cache = TurnToolCallCache()
        val first = cache.begin("sig") as TurnToolCallCache.Decision.Execute
        val second = cache.begin("sig") as TurnToolCallCache.Decision.Wait
        assertEquals(2, second.count)
        cache.finish("sig", first.claim, ToolResult(true, "state"))
        assertEquals("state", second.claim.await().output)
    }

    @Test fun mutationInvalidatesAndFailureNotCached() {
        val cache = TurnToolCallCache()
        val first = cache.begin("sig") as TurnToolCallCache.Decision.Execute
        cache.finish("sig", first.claim, ToolResult(true, "state"))
        cache.invalidate()
        assertTrue(cache.begin("sig") is TurnToolCallCache.Decision.Execute)

        val failed = TurnToolCallCache()
        val attempt = failed.begin("sig") as TurnToolCallCache.Decision.Execute
        failed.finish("sig", attempt.claim, ToolResult(false, "nope"))
        assertTrue(failed.begin("sig") is TurnToolCallCache.Decision.Execute)
    }

    @Test fun appStateSnapshotExpires() {
        val cache = TurnToolCallCache()
        val first = cache.begin("sig", validityMs = 10_000, nowMs = 0) as TurnToolCallCache.Decision.Execute
        cache.finish("sig", first.claim, ToolResult(true, "state"))
        val at = System.currentTimeMillis()
        assertTrue(cache.begin("sig", validityMs = 10_000, nowMs = at + 5_000)
            is TurnToolCallCache.Decision.Cached)
        assertTrue(cache.begin("sig", validityMs = 10_000, nowMs = at + 20_000)
            is TurnToolCallCache.Decision.Execute)
        assertEquals(10_000L, ReadOnlyToolCallPolicy.validityMs(
            call("shell", """{"command":"sh app-state.sh"}""")))
    }

    @Test fun shellSignatureNormalizesWhitespaceAndComments() {
        val a = ReadOnlyToolCallPolicy.signature(call("shell",
            """{"command":"ls  -la   # list files\ncat x;","timeout_seconds":30}"""))
        val b = ReadOnlyToolCallPolicy.signature(call("shell",
            """{"command":"ls -la\ncat x","timeout_seconds":600}"""))
        assertEquals(a, b)
        // Quoted whitespace and # are data, not normalization targets.
        assertEquals("echo 'a  # b'", ReadOnlyToolCallPolicy.normalizeShellCommand("echo   'a  # b'  # note"))
        assertEquals("echo \${#arr[@]}", ReadOnlyToolCallPolicy.normalizeShellCommand("echo \${#arr[@]} # count"))
    }

    @Test fun readOnlyRecoveryRejectsChainedAndPipedWrites() {
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("cat x | tee out.txt"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("ls && cp a b"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("cat x | grep y && rm z"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("sed -n 'w out.txt' x"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("sed -n 's/a/b/w out.txt' x"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("git diff --output=out.patch"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("./cat x"))
        assertFalse(ReadOnlyToolCallPolicy.shellReadOnly("LD_PRELOAD=/tmp/evil.so cat x"))
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("cat x | grep y | head -5"))
    }

}
