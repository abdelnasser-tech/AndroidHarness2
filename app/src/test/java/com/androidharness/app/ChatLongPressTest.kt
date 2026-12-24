package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.androidharness.app.ui.common.pressScaleForEdgeInset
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
    fun pressShrinkEdgeInsetIsSizeConsistent() {
        // 1.25dp inset at density 3 = 3.75px per edge.
        val inset = 3.75f
        // Long bubble (2000dp tall): edges move the inset, not 1.5% (15dp).
        val longY = pressScaleForEdgeInset(6000, inset)
        assertEquals(1f - 2f * inset / 6000, longY, 0.00001f)
        assertEquals(inset, (1f - longY) * 6000 / 2f, 0.001f)
        // Typical bubble width (350dp): same inset per edge.
        val width = pressScaleForEdgeInset(1050, inset)
        assertEquals(inset, (1f - width) * 1050 / 2f, 0.001f)
        // Short bubble (40dp tall): capped at 1% so it does not over-shrink.
        assertEquals(.99f, pressScaleForEdgeInset(120, inset), 0.00001f)
        // Degenerate sizes never shrink or NaN.
        assertEquals(1f, pressScaleForEdgeInset(0, inset), 0f)
        assertEquals(1f, pressScaleForEdgeInset(100, 0f), 0f)
    }

    @Test
    fun assistantLongPressSelectsTextAndUserBubbleKeepsItsOwn() {
        val bubbles = source("ui/chat/components/Bubbles.kt")
        // Assistant output: no long-press dialog observer — holding it
        // starts native text selection. Actions live in ResponseActions.
        assertFalse(bubbles.contains("messageLongPress(if (streaming) null else onLongPress)"))
        val markdown = source("ui/chat/MarkdownText.kt")
        assertFalse(markdown.contains("detectTapGestures"))
        assertTrue(markdown.contains("PointerEventPass.Initial"))
        // User bubble + gallery tiles use the Initial-pass observer, not
        // combinedClickable (Main pass loses to scroll/child detectors at
        // some positions inside a long bubble — device video on 4.1-75).
        assertTrue(bubbles.contains(".messageLongPress(onLongPress, pressInteractions = press)"))
        assertFalse(bubbles.contains("combinedClickable"))
        val gallery = source("ui/chat/components/ImagePreview.kt")
        assertTrue(gallery.contains("pressInteractions = press"))
        assertFalse(gallery.contains("combinedClickable"))
        // Press feedback (red ripple tint + expressive shrink) is driven
        // by the Initial-pass observer emitting Press/Release/Cancel, not
        // by clickable's Main-pass press emission: on 4.1-76 holding the
        // bottom of a long user bubble opened the dialog with no tint or
        // shrink, both present at the top. Clickable keeps tap semantics
        // only, on a separate source with no indication.
        assertTrue(bubbles.contains("PressInteraction.Press(down.position)"))
        assertTrue(bubbles.contains("PressInteraction.Release(press)"))
        assertTrue(bubbles.contains("PressInteraction.Cancel(press)"))
        assertTrue(bubbles.contains(".indication(press, ripple(color = scheme.primary))"))
        assertTrue(bubbles.contains("indication = null, onClick = {})"))
        assertTrue(gallery.contains(".expressivePressFeedback(press, fixedEdgeInset = 1.25.dp)"))
        assertTrue(bubbles.contains(".expressivePressFeedback(press, fixedEdgeInset = 1.25.dp)"))
        assertTrue(gallery.contains(".indication(press, ripple(color = scheme.primary))"))
        assertTrue(gallery.contains("indication = null, onClick = { onOpen(index) })"))
        val screen = source("ui/chat/ChatScreen.kt")
        assertFalse(screen.contains("assistantActionsMessage"))
        assertTrue(screen.contains("actionsMessage = message"))
        // Copy/share/regenerate/delete stay reachable from the menu.
        assertTrue(screen.contains("onRegenerate = if"))
        assertTrue(screen.contains("onDelete = if"))
    }
}
