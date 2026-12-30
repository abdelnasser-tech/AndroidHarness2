package com.androidharness.app.ui.chat

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsAutoSpeakGuardTest {
    private fun assistant(id: String, createdAt: Long) =
        ChatMessage(role = Role.ASSISTANT, text = "reply $id", id = id, createdAt = createdAt)

    private fun user(id: String, createdAt: Long) =
        ChatMessage(role = Role.USER, text = "ask $id", id = id, createdAt = createdAt)

    @Test
    fun initialLoadSeedsWithoutSpeaking() {
        val history = listOf(user("u1", 100), assistant("a1", 200))
        var decision = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = true, sessionId = "s1",
            isLoadingMessages = true, messages = history,
        )
        assertTrue(decision.speakIds.isEmpty())
        decision = TtsAutoSpeakGuard.onEmission(
            decision.state, enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = history,
        )
        assertTrue(decision.speakIds.isEmpty())
        assertTrue(decision.state.seeded)
        assertEquals(200L, decision.state.watermarkMs)
    }

    @Test
    fun olderHistoryArrivingAfterLoadDoesNotSpeak() {
        val history = listOf(user("u2", 300), assistant("a2", 400))
        val seeded = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = history,
        ).state
        // Pagination or restore delivers older messages later.
        val withOlder = listOf(assistant("a1", 200), user("u1", 100)) + history
        val decision = TtsAutoSpeakGuard.onEmission(
            seeded, enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = withOlder,
        )
        assertTrue(decision.speakIds.isEmpty())
    }

    @Test
    fun newAssistantMessageAfterLoadSpeaks() {
        val history = listOf(user("u1", 100), assistant("a1", 200))
        val seeded = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = history,
        ).state
        val decision = TtsAutoSpeakGuard.onEmission(
            seeded, enabled = true, sessionId = "s1",
            isLoadingMessages = false,
            messages = history + user("u2", 500) + assistant("a2", 600),
        )
        assertEquals(listOf("a2"), decision.speakIds)
        // Same emission again: already known, never repeats.
        val repeat = TtsAutoSpeakGuard.onEmission(
            decision.state, enabled = true, sessionId = "s1",
            isLoadingMessages = false,
            messages = history + user("u2", 500) + assistant("a2", 600),
        )
        assertTrue(repeat.speakIds.isEmpty())
    }

    @Test
    fun turningSettingOnWithChatOpenDoesNotReadHistory() {
        val history = listOf(user("u1", 100), assistant("a1", 200))
        val off = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = false, sessionId = "s1",
            isLoadingMessages = false, messages = history,
        ).state
        val on = TtsAutoSpeakGuard.onEmission(
            off, enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = history,
        )
        assertTrue(on.speakIds.isEmpty())
        val next = TtsAutoSpeakGuard.onEmission(
            on.state, enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = history + assistant("a2", 300),
        )
        assertEquals(listOf("a2"), next.speakIds)
    }

    @Test
    fun emptyLoadedEmissionThenHistoryDoesNotSpeak() {
        // Loaded empty first, restored history arrives after.
        var decision = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = emptyList(), nowMs = 1_000,
        )
        assertTrue(decision.speakIds.isEmpty())
        assertTrue(!decision.state.seeded)
        decision = TtsAutoSpeakGuard.onEmission(
            decision.state, enabled = true, sessionId = "s1",
            isLoadingMessages = false,
            messages = listOf(user("u1", 100), assistant("a1", 200)),
            nowMs = 1_100,
        )
        assertTrue(decision.speakIds.isEmpty())
        assertTrue(decision.state.seeded)
        // A genuinely new reply after seeding speaks.
        decision = TtsAutoSpeakGuard.onEmission(
            decision.state, enabled = true, sessionId = "s1",
            isLoadingMessages = false,
            messages = listOf(
                user("u1", 100), assistant("a1", 200),
                user("u2", 1_200), assistant("a2", 1_300)),
            nowMs = 1_400,
        )
        assertEquals(listOf("a2"), decision.speakIds)
    }

    @Test
    fun genuinelyEmptyNewChatFirstReplySpeaks() {
        var decision = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = emptyList(), nowMs = 1_000,
        )
        decision = TtsAutoSpeakGuard.onEmission(
            decision.state, enabled = true, sessionId = "s1",
            isLoadingMessages = false,
            messages = listOf(user("u1", 1_100), assistant("a1", 1_200)),
            nowMs = 1_300,
        )
        assertEquals(listOf("a1"), decision.speakIds)
    }

    @Test
    fun sessionSwitchReseeds() {
        val seeded = TtsAutoSpeakGuard.onEmission(
            TtsAutoSpeakGuard.State(), enabled = true, sessionId = "s1",
            isLoadingMessages = false, messages = listOf(assistant("a1", 100)),
        ).state
        val switched = TtsAutoSpeakGuard.onEmission(
            seeded, enabled = true, sessionId = "s2",
            isLoadingMessages = false, messages = listOf(assistant("b1", 900)),
        )
        assertTrue(switched.speakIds.isEmpty())
    }
}
