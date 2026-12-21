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
    }

    @Test fun shellStatusScriptsAndReadsEligible() {
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("sh .harness/skills/study-guard/app-state.sh"))
        assertTrue(ReadOnlyToolCallPolicy.shellReadOnly("python3 scripts/check_status.py --json"))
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
}
