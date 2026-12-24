package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the chat-agent extraction slice: startChatAgent and
 * canRecallChat live in ChatAgentSetup.kt as AppContainer extensions,
 * the container only delegates, and the behavior-bearing literals
 * (profile validation, session creation, model initialization,
 * last-active bookkeeping, ChatHistoryPolicy read check) moved
 * verbatim — no session, recall-access, prompt, or cache-prefix
 * change may ride along with the extraction.
 */
class ChatAgentSetupExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAndKeepsCallSites() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains(
            "suspend fun startChatAgent(profile: com.androidharness.app.data.ChatAgentProfile): String =\n" +
                "        startChatAgentSession(profile)"))
        assertTrue(app.contains(
            "internal suspend fun canRecallChat(from: String?, target: String): Boolean =\n" +
                "        canRecallChatSession(from, target)"))
        // Delegate definitions only; external call sites are unchanged.
        assertEquals(1, Regex("fun startChatAgent\\(").findAll(app).count())
        assertEquals(1, Regex("fun canRecallChat\\(").findAll(app).count())
        assertFalse(app.contains("profile.validated()"))
        assertFalse(app.contains("ChatHistoryPolicy.canRead"))
    }

    @Test
    fun movedSetupIsVerbatim() {
        val moved = source("ChatAgentSetup.kt")
        for (literal in listOf(
            "internal suspend fun AppContainer.startChatAgentSession(",
            "internal suspend fun AppContainer.canRecallChatSession(from: String?, target: String): Boolean {",
            "profile.validated()",
            "sessions.createSession(profile.name, workspace.currentProjectOnce().id,",
            "ConversationKind.CHAT, agent = profile",
            "chatModels.initialize(id)",
            "settings.setLastActiveSessionId(id)",
            "val source = from?.let { sessions.session(it) } ?: return false",
            "val destination = sessions.session(target) ?: return false",
            "ChatHistoryPolicy.canRead(config,",
            "settings.settings.first())",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }
}
