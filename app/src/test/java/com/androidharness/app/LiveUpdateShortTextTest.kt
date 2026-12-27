package com.androidharness.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveUpdateShortTextTest {

    @Test
    fun `known run states map to concise chip labels`() {
        assertEquals(R.string.ui_live_short_approval, liveUpdateShortLabel(AgentRunStatus.WaitingApproval))
        assertEquals(R.string.ui_live_short_answer, liveUpdateShortLabel(AgentRunStatus.WaitingAnswer))
        assertEquals(R.string.ui_live_short_installing, liveUpdateShortLabel(AgentRunStatus.InstallingEnvironment))
        assertEquals(R.string.ui_live_short_attention, liveUpdateShortLabel(AgentRunStatus.EnvironmentAttention))
        assertEquals(R.string.ui_live_short_retrying, liveUpdateShortLabel(AgentRunStatus.Retrying("Retrying in 5s (attempt 2): timeout")))
        assertEquals(R.string.ui_live_short_thinking, liveUpdateShortLabel(AgentRunStatus.Thinking))
        assertEquals(R.string.ui_live_short_writing, liveUpdateShortLabel(AgentRunStatus.WritingResponse))
        assertEquals(R.string.ui_live_short_generating, liveUpdateShortLabel(AgentRunStatus.GeneratingCode))
        assertEquals(R.string.ui_live_short_working, liveUpdateShortLabel(AgentRunStatus.Working))
        assertEquals(R.string.ui_live_short_running, liveUpdateShortLabel(AgentRunStatus.Idle))
    }

    @Test
    fun `display text is unchanged copy`() {
        assertEquals("Waiting for your approval", AgentRunStatus.WaitingApproval.displayText)
        assertEquals("Waiting for your answer", AgentRunStatus.WaitingAnswer.displayText)
        assertEquals("Installing Linux environment", AgentRunStatus.InstallingEnvironment.displayText)
        assertEquals("Linux environment needs your attention", AgentRunStatus.EnvironmentAttention.displayText)
        assertEquals("Thinking\u2026", AgentRunStatus.Thinking.displayText)
        assertEquals("Writing response\u2026", AgentRunStatus.WritingResponse.displayText)
        assertEquals("Generating code\u2026", AgentRunStatus.GeneratingCode.displayText)
        assertEquals("Working\u2026", AgentRunStatus.Working.displayText)
        assertEquals("Running in background", AgentRunStatus.Idle.displayText)
    }

    @Test
    fun `tool actions fall back to stable chip text`() {
        assertNull(liveUpdateShortLabel(AgentRunStatus.FreeForm("Reading build.gradle.kts")))
        // Free-form text that merely starts like a known state is not a state.
        assertNull(liveUpdateShortLabel(AgentRunStatus.FreeForm("Thinking about the design doc")))
        assertEquals("Working", liveUpdateFallbackText("Reading build.gradle.kts\nsecond line"))
        assertEquals("Working", liveUpdateFallbackText("123456789012345678901234567890"))
        assertEquals("Working", liveUpdateFallbackText(""))
    }
}

class NotificationIdAllocatorTest {

    @Test
    fun `hash-colliding session ids get distinct slots`() {
        // Classic String.hashCode collision pair.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val allocator = NotificationIdAllocator()
        assertNotEquals(allocator.slotFor("Aa"), allocator.slotFor("BB"))
        assertEquals(allocator.slotFor("Aa"), allocator.slotFor("Aa"))
    }

    @Test
    fun `slots survive restart via persisted state`() {
        var state: String? = null
        val first = NotificationIdAllocator(persist = { state = it })
        val a = first.slotFor("session-a")
        val b = first.slotFor("session-b:subagent-1")
        val restored = NotificationIdAllocator(initialState = state)
        assertEquals(a, restored.slotFor("session-a"))
        assertEquals(b, restored.slotFor("session-b:subagent-1"))
        assertTrue(restored.slotFor("session-c") > b)
    }

    @Test
    fun `map is LRU bounded and evicted slots are not reused`() {
        val allocator = NotificationIdAllocator(maxEntries = 3)
        val slots = (1..10).map { allocator.slotFor("session-$it") }
        assertEquals(3, allocator.rememberedCount())
        assertEquals(slots.distinct(), slots)
        // Re-allocating an evicted session mints a fresh, larger slot.
        assertTrue(allocator.slotFor("session-1") > slots.last())
        assertEquals(3, allocator.rememberedCount())
    }

    @Test
    fun `recently used sessions survive eviction`() {
        val allocator = NotificationIdAllocator(maxEntries = 2)
        val a = allocator.slotFor("a")
        allocator.slotFor("b")
        assertEquals(a, allocator.slotFor("a"))
        allocator.slotFor("c")
        assertEquals(a, allocator.slotFor("a"))
    }
}
