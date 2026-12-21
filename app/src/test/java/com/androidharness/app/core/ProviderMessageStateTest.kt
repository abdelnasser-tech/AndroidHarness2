package com.androidharness.app.core

import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderMessageStateTest {
    private val config = ProviderConfig(
        "p", "P", ProviderType.OPENAI_RESPONSES, "https://api.meta.ai/v1", "muse-ember-1.1",
    )
    private val message = ChatMessage(role = Role.ASSISTANT, text = "answer")

    @Test fun `bound state matches only the message it was bound to`() {
        val state = ProviderMessageState.of(config, "responses", emptyList()).boundTo(message)
        assertTrue(state.matches(config, "responses", message))
        assertFalse(state.matches(config, "responses", message.copy(text = "edited by compaction")))
        assertFalse(state.matches(config, "chat_completions", message))
    }

    @Test fun `legacy state without a digest is not replayed onto a message`() {
        val legacy = ProviderMessageState.of(config, "responses", emptyList())
        assertFalse(legacy.matches(config, "responses", message))
        // Identity-only checks without a message keep working.
        assertTrue(legacy.matches(config, "responses"))
    }
}
