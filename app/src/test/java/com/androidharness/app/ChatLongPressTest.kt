package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin: every visible message pixel is long-pressable. The chat
 * list used to be grown under the floating glass composer while keeping
 * its smaller layout/touch bounds, so the bottom of a long message was
 * visible through the glass margins but received no touches and
 * long-pressing there did nothing. Assistant messages had no long-press
 * at all (MarkdownText's tap detector swallows it before selection).
 */
class ChatLongPressTest {
    private fun source(path: String): String =
        File("src/main/java/com/androidharness/app/$path").readText()

    @Test
    fun listIsNotDrawnBelowItsTouchBounds() {
        assertFalse(source("ui/chat/ChatScreen.kt").contains("glassViewportExtra"))
    }

    @Test
    fun assistantTextHasLongPressAndUserBubbleKeepsItsOwn() {
        val bubbles = source("ui/chat/components/Bubbles.kt")
        assertTrue(bubbles.contains("messageLongPress(if (streaming) null else onLongPress)"))
        // User bubble + gallery tiles use the Initial-pass observer, not
        // combinedClickable (Main pass loses to scroll/child detectors at
        // some positions inside a long bubble — device video on 4.1-75).
        assertTrue(bubbles.contains(".messageLongPress(onLongPress)"))
        assertFalse(bubbles.contains("combinedClickable"))
        val gallery = source("ui/chat/components/ImagePreview.kt")
        assertTrue(gallery.contains(".messageLongPress {"))
        assertFalse(gallery.contains("combinedClickable"))
        val screen = source("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("assistantActionsMessage = message"))
        assertTrue(screen.contains("actionsMessage = message"))
    }
}
