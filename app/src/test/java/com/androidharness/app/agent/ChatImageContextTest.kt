package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.Role
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChatImageContextTest {
    @Test fun `recent assistant pictures reach the follow up without mutating saved messages`() = runBlocking {
        val history = listOf(ChatMessage(Role.USER, "Show me"),
            ChatMessage(Role.ASSISTANT, "![first](https://example.com/1.png)\n![second](https://example.com/2.png)"),
            ChatMessage(Role.USER, "What color is the second?"))
        val result = ChatImageContext.attach(history) { ImageData("image/jpeg", it) }
        assertEquals(listOf("https://example.com/2.png", "https://example.com/1.png"), result.last().imageData.map { it.base64 })
        assertTrue(result.last().text.contains("pictures shown earlier"))
        assertTrue(history.last().imageData.isEmpty())
        assertEquals("What color is the second?", history.last().text)
    }

    @Test fun `user uploads take priority and failures are identified`() = runBlocking {
        val assistant = ChatMessage(Role.ASSISTANT, "![view](https://example.com/p.png)")
        val upload = ImageData("image/png", "user")
        val withUploads = listOf(assistant, ChatMessage(Role.USER, "Compare", imageData = listOf(upload, upload)))
        assertEquals(withUploads, ChatImageContext.attach(withUploads) { error("should not fetch") })
        val missing = ChatImageContext.attach(listOf(assistant, ChatMessage(Role.USER, "Describe it"))) { null }
        assertTrue(missing.last().text.contains("could not be loaded"))
        assertTrue(missing.last().imageData.isEmpty())
    }

    @Test fun `graft replays byte identical next turn instead of moving to the new user message`() = runBlocking {
        val turn1 = listOf(ChatMessage(Role.USER, "Show me"),
            ChatMessage(Role.ASSISTANT, "![first](https://example.com/1.png)\n![second](https://example.com/2.png)"),
            ChatMessage(Role.USER, "What color is the second?"))
        var loads = 0
        val load: suspend (String) -> ImageData? = { loads++; ImageData("image/jpeg", it) }
        val sent1 = ChatImageContext.attach(turn1, load = load)
        assertEquals(2, loads)
        assertEquals(listOf("chat_context", "chat_context"),
            sent1.last().images.map { it.origin })
        // Next turn reloads from the DB: no graft anywhere, plus the
        // assistant reply and a new user message.
        val turn2 = turn1 + ChatMessage(Role.ASSISTANT, "Blue.") +
            ChatMessage(Role.USER, "And the first?")
        val sent2 = ChatImageContext.attach(turn2, load = load)
        // The shared prefix is byte-identical, graft included; the
        // already-grafted pictures are not duplicated onto the new
        // user message and are not loaded again for it.
        assertEquals(sent1, sent2.take(sent1.size))
        assertEquals("And the first?", sent2.last().text)
        assertTrue(sent2.last().imageData.isEmpty())
        assertEquals(4, loads) // replay of the two grafted images only
    }

    @Test fun `only newly shown pictures graft onto later user messages`() = runBlocking {
        val history = listOf(
            ChatMessage(Role.ASSISTANT, "![a](https://example.com/a.png)"),
            ChatMessage(Role.USER, "one"),
            ChatMessage(Role.ASSISTANT, "![b](https://example.com/b.png)"),
            ChatMessage(Role.USER, "two"))
        val result = ChatImageContext.attach(history) { ImageData("image/jpeg", it) }
        assertEquals(listOf("https://example.com/a.png"),
            result[1].imageData.map { it.base64 })
        assertEquals(listOf("https://example.com/b.png"),
            result[3].imageData.map { it.base64 })
    }

    @Test fun `a failed load note replays on its own message and is not renoted later`() = runBlocking {
        val turn1 = listOf(
            ChatMessage(Role.ASSISTANT, "![a](https://example.com/a.png)"),
            ChatMessage(Role.USER, "one"))
        val sent1 = ChatImageContext.attach(turn1) { null }
        assertTrue(sent1.last().text.contains("could not be loaded"))
        var loads = 0
        val turn2 = turn1 + ChatMessage(Role.ASSISTANT, "sorry") +
            ChatMessage(Role.USER, "two")
        val sent2 = ChatImageContext.attach(turn2) { loads++; null }
        // Same load outcome, same bytes: the failure note stays on
        // the message that sent it and is not repeated on the new
        // user message.
        assertEquals(sent1, sent2.take(sent1.size))
        assertEquals("two", sent2.last().text)
        assertEquals(1, loads)
    }

    @Test fun `memoized loader freezes a failure flip across turns`() = runBlocking {
        // Production load path: ImageStore.remoteImage behind
        // GraftRemoteMemo. The host recovers between turns; the
        // already-sent failure note must not turn into image bytes.
        val memo = com.androidharness.app.data.GraftRemoteMemo()
        var hostUp = false
        val load: suspend (String) -> ImageData? = { url ->
            memo.load(url) { if (hostUp) ImageData("image/jpeg", "aaa") else null }
        }
        val turn1 = listOf(
            ChatMessage(Role.ASSISTANT, "![a](https://example.com/a.png)"),
            ChatMessage(Role.USER, "one"))
        val sent1 = ChatImageContext.attach(turn1, load = load)
        assertTrue(sent1.last().text.contains("could not be loaded"))
        hostUp = true
        val turn2 = turn1 + ChatMessage(Role.ASSISTANT, "sorry") +
            ChatMessage(Role.USER, "two")
        val sent2 = ChatImageContext.attach(turn2, load = load)
        assertEquals(sent1, sent2.take(sent1.size))
        assertEquals("two", sent2.last().text)
    }

    @Test fun `steering and ephemeral user messages are not graft targets`() = runBlocking {
        val history = listOf(
            ChatMessage(Role.ASSISTANT, "![a](https://example.com/a.png)"),
            ChatMessage(Role.USER, "steer", id = "steer-1"),
            ChatMessage(Role.USER, "tail", ephemeral = true),
            ChatMessage(Role.USER, "real"))
        val result = ChatImageContext.attach(history) { ImageData("image/jpeg", it) }
        assertEquals("steer", result[1].text)
        assertEquals("tail", result[2].text)
        assertEquals(1, result[3].imageData.size)
    }

    @Test fun `fold evicted graft replays its eviction instead of resurrecting`() = runBlocking {
        val upload = ImageData("image/png", "u".repeat(100))
        val history = listOf(
            ChatMessage(Role.ASSISTANT,
                "![a](https://example.com/a.png)\n![b](https://example.com/b.png)"),
            ChatMessage(Role.USER, "one"),
            ChatMessage(Role.ASSISTANT, "done"),
            ChatMessage(Role.USER, "two", imageData = listOf(upload)))
        val load: suspend (String) -> ImageData? = { ImageData("image/jpeg", "x".repeat(1000)) }
        val attached = ChatImageContext.attach(history, load = load)
        assertEquals(2, attached[1].imageData.size)
        // Compaction fold under policy pressure evicts the older
        // graft batch; the graft refs carry the eviction identity.
        val folded = ContextHygiene.shrinkToolResults(attached,
            imagePressure = ContextHygiene.ImagePressure(
                policyMaxImageChars = 1000, policyEvictionAllowed = true,
                compactionFoldAvailable = true))
        assertTrue(folded[1].imageData.isEmpty())
        val keys = ContextHygiene.evictedImageKeys(folded)
        assertEquals(2, keys.size)
        // DB reload next turn: attach replays the graft, and without
        // the eviction boundary the images would resurrect.
        val reattached = ChatImageContext.attach(history, load = load)
        assertEquals(2, ContextHygiene.shrinkToolResults(reattached)[1].imageData.size)
        val replayed = ContextHygiene.shrinkToolResults(reattached,
            replayEvictedKeys = keys)
        assertEquals(folded, replayed)
    }
}
