package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatTurnActionsTest {
    private fun user(turnId: String, text: String = "question") =
        ChatMessage(role = Role.USER, text = text, turnId = turnId, id = "u-$turnId")

    private fun assistant(turnId: String) =
        ChatMessage(role = Role.ASSISTANT, text = "answer", turnId = turnId, id = "a-$turnId")

    @Test fun findsTheUserMessageForTheTurn() {
        val messages = listOf(user("t1"), assistant("t1"), user("t2"), assistant("t2"))
        assertEquals("u-t2", ChatTurnActions.userMessageFor(messages, "t2")?.id)
    }

    @Test fun ignoresAssistantMessagesAndOtherTurns() {
        val messages = listOf(user("t1"), assistant("t2"))
        assertEquals("u-t1", ChatTurnActions.userMessageFor(messages, "t1")?.id)
        assertNull(ChatTurnActions.userMessageFor(messages, "missing"))
        assertNull(ChatTurnActions.userMessageFor(messages, null))
    }

    @Test fun nullTurnIdHasNoQuestion() {
        val messages = listOf(ChatMessage(role = Role.USER, text = "no turn", id = "u"))
        assertNull(ChatTurnActions.userMessageFor(messages, null))
    }
    @Test fun versionGroupsKeepRetriesTogetherButSeparateDifferentConversationPrefixes() {
        assertEquals(ChatTurnActions.answerVersionKey("prefix", "Question"), ChatTurnActions.answerVersionKey("prefix", "Question"))
        assertNotEquals(ChatTurnActions.answerVersionKey("prefix", "Question"), ChatTurnActions.answerVersionKey("other-prefix", "Question"))
        assertNotEquals(ChatTurnActions.answerVersionKey(null, "Question"), ChatTurnActions.answerVersionKey(null, "Edited question"))
    }

    @Test fun deleteFromPlanTruncatesFromUserMessageOnward() {
        val messages = listOf(user("t1"), assistant("t1"), user("t2"), assistant("t2"))
        assertEquals(2 to 2, ChatTurnActions.deleteFromPlan(messages, "u-t2"))
        assertEquals(0 to 4, ChatTurnActions.deleteFromPlan(messages, "u-t1"))
    }

    @Test fun assistantDeleteFromPlanTruncatesFromAssistantOnwardKeepingQuestion() {
        val messages = listOf(user("t1"), assistant("t1"), user("t2"), assistant("t2"))
        assertEquals(1 to 3, ChatTurnActions.assistantDeleteFromPlan(messages, "a-t1"))
        assertEquals(3 to 1, ChatTurnActions.assistantDeleteFromPlan(messages, "a-t2"))
    }

    @Test fun assistantDeleteFromPlanRejectsUserMissingAndNull() {
        val messages = listOf(user("t1"), assistant("t1"))
        assertNull(ChatTurnActions.assistantDeleteFromPlan(messages, "u-t1"))
        assertNull(ChatTurnActions.assistantDeleteFromPlan(messages, "missing"))
        assertNull(ChatTurnActions.assistantDeleteFromPlan(messages, null))
    }

    @Test fun deleteFromPlanRejectsAssistantMissingAndNull() {
        val messages = listOf(user("t1"), assistant("t1"))
        assertNull(ChatTurnActions.deleteFromPlan(messages, "a-t1"))
        assertNull(ChatTurnActions.deleteFromPlan(messages, "missing"))
        assertNull(ChatTurnActions.deleteFromPlan(messages, null))
    }
}
