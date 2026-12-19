package com.androidharness.app.agent

import com.androidharness.app.PendingPrompt
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.FallbackCostAssessment
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FallbackConfirmUiTest {
    private val ember = ProviderConfig("meta", "Meta", ProviderType.OPENAI_COMPAT,
        "https://api.meta.ai/v1", "muse-ember-1.1")
    private val spark = ember.copy(model = "muse-spark-1.3")
    private val assessment = FallbackCostAssessment(ember, spark, 343_158, 0.07, 1.25)

    @Test fun `request carries cost warning and is never a savable grant`() {
        val request = RunManager.expensiveFallbackApproval(assessment, "abc")
        assertTrue(request.isExpensiveFallback)
        assertEquals(EXPENSIVE_FALLBACK_TOOL, request.call.name)
        assertTrue(request.toolDescription.contains("Cost warning"))
        assertTrue(request.diffPreview!!.contains("muse-ember-1.1"))
        assertTrue(request.diffPreview!!.contains("muse-spark-1.3"))
        assertTrue(request.diffPreview!!.contains("343158"))
        assertTrue(request.diffPreview!!.contains("No answer within 5 min declines"))
        assertFalse(GrantPolicy.canSave(request.grantKey))
    }

    @Test fun `pending prompt headline names the expensive fallback`() {
        val request = RunManager.expensiveFallbackApproval(assessment, "abc")
        val state = RunManager.LiveRunState(sessionId = "s1", pendingApproval = request)
        val prompt = RunManager.pendingPromptsOf(state, "Chat").single()
        assertEquals(PendingPrompt.Kind.APPROVAL, prompt.kind)
        assertTrue(prompt.headline.startsWith("Expensive fallback model: Cost warning"))
        assertEquals(request.diffPreview, prompt.detail)
    }

    @Test fun `timeout fails closed and late approval cannot revive the hop`() = runBlocking {
        val request = RunManager.expensiveFallbackApproval(assessment, "t1")
        assertFalse(RunManager.awaitApprovalDecision(request, 30))
        // The decision was claimed as a decline; a late tap completes nothing.
        assertFalse(request.response.complete(true))
        assertFalse(request.response.await())
    }

    @Test fun `approval before timeout allows exactly that hop`() = runBlocking {
        val request = RunManager.expensiveFallbackApproval(assessment, "t2")
        val waiting = async { RunManager.awaitApprovalDecision(request, 5_000) }
        delay(20)
        assertTrue(request.response.complete(true))
        assertTrue(waiting.await())
    }

    @Test fun `denial before timeout blocks the hop`() = runBlocking {
        val request = RunManager.expensiveFallbackApproval(assessment, "t3")
        val waiting = async { RunManager.awaitApprovalDecision(request, 5_000) }
        delay(20)
        assertTrue(request.response.complete(false))
        assertFalse(waiting.await())
    }

    @Test fun `ordinary tool approval is not a fallback card`() {
        val request = ApprovalRequest(ToolCallData("x", "shell", "{}"), "Run a shell command")
        assertFalse(request.isExpensiveFallback)
    }
}
