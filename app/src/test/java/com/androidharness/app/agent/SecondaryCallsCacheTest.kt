package com.androidharness.app.agent

import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.PromptCachePolicy
import com.androidharness.app.llm.RequestOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryCallsCacheTest {
    @Test fun hookVerdictDoesNotInheritMainTurnOptions() {
        val main = RequestOptions(
            maxOutputTokens = 32_768,
            thinking = ThinkingLevel.HIGH,
            cacheKey = "session-1",
            cacheClass = "code",
            cacheRoutingClass = "code",
            metaCacheRetention24h = true,
            debugGroup = "turn-1",
            debugAttempt = 3,
        )
        val hook = AgentEngine.hookOptions(main)
        assertEquals("hook", hook.cacheClass)
        assertNull(hook.cacheRoutingClass)
        assertNull(hook.cacheKey)
        assertEquals(ThinkingLevel.OFF, hook.thinking)
        assertEquals(512, hook.maxOutputTokens)
        assertFalse(hook.metaCacheRetention24h)
        assertNull(hook.debugGroup)
        assertEquals(1, hook.debugAttempt)
    }

    @Test fun hookAndProbeAreColdOneOffsWithoutRetention() {
        for (cls in listOf("hook", "probe")) {
            val options = RequestOptions(cacheClass = cls, metaCacheRetention24h = true)
            assertTrue(PromptCachePolicy.isColdOneOff(options))
            assertFalse(PromptCachePolicy.wantsRetention(options))
            assertEquals(cls, CacheDiagnostics(cacheClass = cls).sanitized().cacheClass)
        }
        // Warm aside still reads the main prefix with retention.
        val warm = RequestOptions(cacheClass = "aside", cacheRoutingClass = "main")
        assertFalse(PromptCachePolicy.isColdOneOff(warm))
        assertTrue(PromptCachePolicy.wantsRetention(warm))
    }
}
