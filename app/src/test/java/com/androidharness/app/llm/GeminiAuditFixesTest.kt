package com.androidharness.app.llm

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAuditFixesTest {

    @Test fun `downgrade expires and re-probes instead of lasting the process`() {
        val model = "gemini-audit-expiry-model"
        PromptCachePolicy.recordDowngrade(model, "chat", 2, nowMs = 1_000L)
        assertEquals(2, PromptCachePolicy.downgradeLevel(model, "chat", nowMs = 2_000L))
        val afterTtl = 1_000L + PromptCachePolicy.DOWNGRADE_TTL_MS
        assertEquals(0, PromptCachePolicy.downgradeLevel(model, "chat", nowMs = afterTtl))
        // A fresh rejection after expiry re-records at the new level.
        PromptCachePolicy.recordDowngrade(model, "chat", 1, nowMs = afterTtl)
        assertEquals(1, PromptCachePolicy.downgradeLevel(model, "chat", nowMs = afterTtl + 1))
    }

    @Test fun `fallback estimator does not undercount dense code`() {
        val code = "fun f(x:Int)=x*2+listOf(1,2,3).sum()".repeat(100)
        val estimate = FallbackCostGuard.estimateInputTokens(
            "", listOf(ChatMessage(role = Role.USER, text = code)), emptyList(),
        )
        // chars/3 ceiling, strictly above the old chars/4 undercount.
        assertEquals(((code.length + 2) / 3).toLong(), estimate)
        assertTrue(estimate > code.length / 4)
    }

    @Test fun `safety fallback is stable within the process`() {
        PromptCachePolicy.clearSafetySecretForTest()
        val first = PromptCachePolicy.safetyIdentifier
        assertEquals(first, PromptCachePolicy.safetyIdentifier)
        assertEquals(32, first.length)
    }
}
