package com.androidharness.app.core

import com.androidharness.app.data.ImageFrequency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageToolPolicyTest {
    @Test fun `NONE strips images true from fetch and browser read only`() {
        val stripped = ImageToolPolicy.stripImagesArg("web_fetch", "{\"url\":\"https://x.example\",\"images\":true}")
        assertTrue(stripped!!.contains("\"images\":false"))
        assertTrue(stripped.contains("x.example"))
        assertTrue(ImageToolPolicy.stripImagesArg("browser_read", "{\"images\":true}")!!.contains("false"))
        assertNull(ImageToolPolicy.stripImagesArg("web_search", "{\"images\":true}"))
        assertNull(ImageToolPolicy.stripImagesArg("web_fetch", "{\"images\":false}"))
        assertNull(ImageToolPolicy.stripImagesArg("web_fetch", "{\"url\":\"https://x.example\"}"))
        assertNull(ImageToolPolicy.stripImagesArg("web_fetch", "not json"))
    }

    @Test fun `ALWAYS prompt and nudge demand a picture`() {
        val prompt = ChatExperience.imageFrequencyPrompt(ImageFrequency.ALWAYS)
        assertTrue(prompt.contains("Always"))
        assertTrue(ChatExperience.IMAGE_NUDGE.contains("images=true"))
        assertEquals(false, ChatExperience.answerHasImage("plain text answer"))
        assertTrue(ChatExperience.answerHasImage("![cat](https://x.example/cat.jpg)"))
        val none = ChatExperience.imageFrequencyPrompt(ImageFrequency.NONE)
        assertTrue(none.contains("turned off"))
    }
}
