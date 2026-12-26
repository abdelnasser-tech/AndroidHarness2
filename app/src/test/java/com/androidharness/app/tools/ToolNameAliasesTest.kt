package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolNameAliasesTest {
    private val available = setOf("search_chats", "recent_chats", "read_chat_snippet", "tool_search", "env_status", "shell")

    @Test fun guessedRecallNamesResolveToExactTool() {
        for (guess in listOf("chat_search", "search_history", "history_search", "search_chat",
            "Search-Chats", "functions.chat_search", "conversation_search")) {
            assertEquals(guess, "search_chats", ToolNameAliases.resolve(guess, available))
        }
        assertEquals("recent_chats", ToolNameAliases.resolve("list_chats", available))
        assertEquals("read_chat_snippet", ToolNameAliases.resolve("read_chat", available))
        assertEquals("tool_search", ToolNameAliases.resolve("load_tools", available))
    }

    @Test fun aliasNeverWidensAvailability() {
        // Personalization-off session: recall tools are not in the
        // registry, so the alias resolves to nothing and the error
        // names the unavailable exact tool instead of inviting retries.
        val withoutRecall = available - setOf("search_chats", "recent_chats", "read_chat_snippet")
        assertNull(ToolNameAliases.resolve("chat_search", withoutRecall))
        val message = ToolNameAliases.unknownMessage("chat_search", withoutRecall)
        assertTrue(message.contains("search_chats"))
        assertTrue(message.contains("not available in this session"))
    }

    @Test fun colonPackageAndLoadableSuggestionsAreExact() {
        assertEquals("search_chats", ToolNameAliases.resolve("functions:chat_search", available))
        assertTrue(ToolNameAliases.unknownMessage("search", available).contains("package/group name"))
        val loadable = ToolNameAliases.unknownMessage("serach_chats", setOf("shell"), setOf("search_chats"))
        assertTrue(loadable.contains("select:search_chats"))
    }

    @Test fun unknownMessageNamesClosestExactTool() {
        val message = ToolNameAliases.unknownMessage("serach_chats", available)
        assertTrue(message.contains("Did you mean search_chats"))
        assertEquals("search_chats", ToolNameAliases.suggestions("serach_chats", available).first())
    }
}
