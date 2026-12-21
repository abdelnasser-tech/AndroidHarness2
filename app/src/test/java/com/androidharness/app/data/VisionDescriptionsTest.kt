package com.androidharness.app.data

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VisionDescriptionsTest {
    private fun tempStore(): Pair<File, VisionDescriptions> {
        val dir = Files.createTempDirectory("vision-descriptions").toFile()
        return dir to VisionDescriptions(dir)
    }

    private fun imageMessage(name: String, text: String = "look") = ChatMessage(
        role = Role.USER, text = text,
        images = listOf(ImageRef(name, "image/png")),
        imageData = listOf(ImageData("image/png", "bytes-$name")),
    )

    @Test
    fun `description persists across store instances with its model`() {
        val (dir, store) = tempStore()
        val message = imageMessage("a.png")
        assertNull(store.cached(message))
        store.store(message, "vision-model-1", "A red square.")
        // A fresh instance is a process restart: same description, same
        // model attribution, byte-identical note.
        val reopened = VisionDescriptions(dir)
        val cached = reopened.cached(message)
        assertEquals("vision-model-1", cached?.model)
        assertEquals("A red square.", cached?.description)
        assertTrue(VisionDescriptions.note(cached!!).contains("(vision-model-1)"))
        assertTrue(VisionDescriptions.note(cached).contains("A red square."))
    }

    @Test
    fun `uncacheable messages are never stored under the wrong names`() {
        val (_, store) = tempStore()
        // Attached context pixels without matching refs.
        val attached = imageMessage("a.png").copy(
            imageData = listOf(ImageData("image/png", "one"), ImageData("image/png", "two")))
        store.store(attached, "m", "desc")
        assertNull(store.cached(attached))
        assertNull(store.cached(imageMessage("a.png")))
        // Path-like names never reach the filesystem.
        val traversal = imageMessage("../escape.png")
        store.store(traversal, "m", "desc")
        assertNull(store.cached(traversal))
    }

    @Test
    fun `strip describes once then reuses, even outside the recent window`() = runBlocking {
        val (dir, store) = tempStore()
        var calls = 0
        val describe: suspend (ChatMessage) -> VisionDescriptions.Cached? = { message ->
            calls++
            VisionDescriptions.Cached("vision-model", "Description of ${message.images.single().name}")
        }
        val first = imageMessage("first.png")
        val history = listOf(first, ChatMessage(Role.ASSISTANT, "seen"))
        val once = store.strip(history, { null }, describe)
        assertEquals(1, calls)
        assertTrue(once.described)
        assertTrue(once.messages[0].text.contains("Description of first.png"))
        assertTrue(once.messages[0].imageData.isEmpty())

        // Next turn, fresh store instance, four newer image messages
        // push the first out of the describe window. It still reuses
        // its stored description instead of flipping to OCR, and only
        // the newer uncached messages are described.
        val newer = (1..4).map { imageMessage("new$it.png") }
        val reopened = VisionDescriptions(dir)
        val twice = reopened.strip(history + newer, { "ocr text" }, describe)
        assertEquals(1 + 4, calls)
        assertEquals(once.messages[0].text, twice.messages[0].text)
        assertTrue(twice.messages.last().text.contains("Description of new4.png"))

        // Third turn with no Vision model configured at all: cached
        // descriptions still apply, nothing is described fresh.
        val thrice = reopened.strip(history + newer, { "ocr text" }, null)
        assertEquals(5, calls)
        assertEquals(twice.messages.map { it.text }, thrice.messages.map { it.text })
    }

    @Test
    fun `a failed description falls back to ocr for that message only`() = runBlocking {
        val (_, store) = tempStore()
        val good = imageMessage("good.png")
        val bad = imageMessage("bad.png")
        val result = store.strip(listOf(good, bad), { ref -> "ocr of ${ref.name}" }) { message ->
            if (message.images.single().name == "bad.png") error("provider down")
            VisionDescriptions.Cached("vision-model", "Good description")
        }
        assertTrue(result.described)
        assertEquals(listOf("provider down"), result.failures)
        assertTrue(result.messages[0].text.contains("Good description"))
        assertTrue(result.messages[1].text.contains("ocr of bad.png"))
        // The good description was still stored for reuse.
        assertEquals("Good description", store.cached(good)?.description)
        assertNull(store.cached(bad))
    }

    @Test
    fun `deleting an image drops descriptions that mention it`() {
        val (_, store) = tempStore()
        val single = imageMessage("a.png")
        val pair = ChatMessage(
            role = Role.USER, text = "two",
            images = listOf(ImageRef("a.png", "image/png"), ImageRef("b.png", "image/png")),
            imageData = listOf(ImageData("image/png", "one"), ImageData("image/png", "two")),
        )
        val other = imageMessage("c.png")
        store.store(single, "m", "single")
        store.store(pair, "m", "pair")
        store.store(other, "m", "other")
        store.deleteFor("a.png")
        assertNull(store.cached(single))
        assertNull(store.cached(pair))
        assertEquals("other", store.cached(other)?.description)
        assertFalse(store.deleteFor("../a.png").let { store.cached(other) == null })
    }
}
