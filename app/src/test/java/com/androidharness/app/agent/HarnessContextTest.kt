package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessContextTest {

    @Test
    fun `stable context commits once and appends only on change`() {
        val history = mutableListOf(ChatMessage(Role.USER, "hi"))
        val first = HarnessContext.appendIfChanged(history, "environment", "env v1")
        assertNotNull(first)
        assertEquals(Role.SYSTEM, first!!.role)
        assertTrue(HarnessContext.isCommitted(first))
        history += first
        history += ChatMessage(Role.ASSISTANT, "hello")
        // Identical bytes: no new version, however many rounds pass.
        assertNull(HarnessContext.appendIfChanged(history, "environment", "env v1"))
        assertNull(HarnessContext.appendIfChanged(history, "environment", "  env v1  "))
        // Changed state appends exactly one new version at the end.
        val second = HarnessContext.appendIfChanged(history, "environment", "env v2")
        assertNotNull(second)
        history += second!!
        assertNull(HarnessContext.appendIfChanged(history, "environment", "env v2"))
        // Sections version independently of each other.
        assertNotNull(HarnessContext.appendIfChanged(history, "memory", "env v2"))
        // Toggling back is a change relative to the latest version.
        assertNotNull(HarnessContext.appendIfChanged(history, "environment", "env v1"))
    }

    @Test
    fun `blank stable text commits nothing and compaction loss recommits`() {
        assertNull(HarnessContext.appendIfChanged(emptyList(), "environment", ""))
        assertNull(HarnessContext.appendIfChanged(emptyList(), "environment", "   "))
        // After compaction drops the committed row, the same text must
        // be committed again or the model loses the environment.
        val compacted = listOf(
            ChatMessage(Role.SYSTEM, "[Auto-compacted context: summary of the earlier conversation]\n\nsummary"),
            ChatMessage(Role.USER, "next"),
        )
        assertNotNull(HarnessContext.appendIfChanged(compacted, "environment", "env v1"))
    }

    @Test
    fun `render is deterministic and self describing`() {
        assertEquals(HarnessContext.render("environment", "env"), HarnessContext.render("environment", " env "))
        assertTrue(HarnessContext.render("environment", "env").contains("newer one wins"))
    }
}
