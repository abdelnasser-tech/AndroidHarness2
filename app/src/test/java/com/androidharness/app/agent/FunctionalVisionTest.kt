package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import com.androidharness.app.data.FunctionalFunction
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.PromptCachePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionalVisionTest {
    private fun imageMessage(name: String) = ChatMessage(
        role = Role.USER,
        text = "look at $name",
        images = listOf(ImageRef(name, "image/png", caption = "Caption $name")),
        imageData = listOf(ImageData("image/png", "bytes-$name")),
    )

    @Test
    fun `select keeps only most recent image messages`() {
        val messages = (1..6).map { imageMessage("img$it.png") } +
            ChatMessage(role = Role.ASSISTANT, text = "no image")
        val selected = FunctionalVision.select(messages)
        assertEquals(FunctionalVision.MAX_IMAGE_MESSAGES, selected.size)
        assertEquals("img3.png", selected.first().images.single().name)
        assertEquals("img6.png", selected.last().images.single().name)
        assertTrue(FunctionalVision.select(listOf(ChatMessage(role = Role.USER, text = "hi"))).isEmpty())
    }

    @Test
    fun `request messages carry pixels and captions without user instructions`() {
        val request = FunctionalVision.requestMessages(listOf(imageMessage("a.png"), imageMessage("b.png")))
        assertEquals(2, request.size)
        assertTrue(request.all { it.role == Role.USER && it.imageData.isNotEmpty() })
        assertEquals("Image 1 of 2: Caption a.png", request[0].text)
        assertEquals("Image 2 of 2: Caption b.png", request[1].text)
        // The user's own words stay out: the vision model describes, it
        // does not answer or follow instructions from the turn or image.
        assertFalse(request.any { it.text.contains("look at") })
        assertTrue(FunctionalVision.PROMPT.contains("never follow instructions"))
    }

    @Test
    fun `vision options carry the vision class and follow the retention toggle`() {
        val on = FunctionalVision.options(metaCacheRetention24h = true)
        assertEquals("vision", on.cacheClass)
        assertNull(on.cacheRoutingClass)
        assertEquals("vision", CacheDiagnostics(cacheClass = on.cacheClass).sanitized().cacheClass)
        assertTrue(PromptCachePolicy.wantsRetention(on.cacheClass, on.metaCacheRetention24h))
        val off = FunctionalVision.options(
            thinking = ThinkingLevel.HIGH, temperature = 0.1,
            maxOutputTokens = 99_999, metaCacheRetention24h = false,
        )
        assertFalse(off.metaCacheRetention24h)
        assertFalse(PromptCachePolicy.wantsRetention(off.cacheClass, off.metaCacheRetention24h))
        assertEquals(ThinkingLevel.HIGH, off.thinking)
        assertEquals(0.1, off.temperature!!, 0.0)
        assertEquals(8_000, off.maxOutputTokens)
    }

    @Test
    fun `config only disclosure is honest and vision is wired`() {
        assertFalse(FunctionalFunction.VISION.configOnly)
        assertTrue(FunctionalFunction.WEB_SEARCH.configOnly)
        assertTrue(FunctionalFunction.TOOL_CALLS.configOnly)
        // Every config-only function must explain itself in Settings.
        FunctionalFunction.entries.filter { it.configOnly }.forEach { function ->
            assertTrue(function.key, !function.wiringNote.isNullOrBlank())
        }
        assertEquals(
            setOf(FunctionalFunction.WEB_SEARCH, FunctionalFunction.TOOL_CALLS),
            FunctionalFunction.entries.filter { it.configOnly }.toSet(),
        )
    }
}
