package com.androidharness.app.ui.chat

import com.androidharness.app.agent.QueuedPrompt
import com.androidharness.app.data.SteeringMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageQueueCardTest {
    private fun item(steering: SteeringMode?) = QueuedPrompt(text = "hi", steering = steering)

    @Test fun `item timing falls back to the settings default`() {
        assertEquals(SteeringMode.AH_AUTO, queueItemTiming(item(null), SteeringMode.AH_AUTO))
        assertEquals(SteeringMode.AFTER_TASK, queueItemTiming(item(null), SteeringMode.AFTER_TASK))
        assertEquals(SteeringMode.AFTER_TASK,
            queueItemTiming(item(SteeringMode.AFTER_TASK), SteeringMode.AH_AUTO))
        assertEquals(SteeringMode.AH_AUTO,
            queueItemTiming(item(SteeringMode.AH_AUTO), SteeringMode.AFTER_TASK))
    }

    @Test fun `summary only claims one timing when every item shares it`() {
        assertNull(queueTimingSummary(emptyList(), SteeringMode.AH_AUTO))
        assertEquals(QueueTimingSummary.ALL_NEXT_STEP,
            queueTimingSummary(listOf(item(null), item(SteeringMode.AH_AUTO)), SteeringMode.AH_AUTO))
        assertEquals(QueueTimingSummary.ALL_AFTER_TASK,
            queueTimingSummary(listOf(item(null), item(SteeringMode.AFTER_TASK)), SteeringMode.AFTER_TASK))
        // The old badge bug: one AH Auto item badged the whole queue
        // "Read at the next step" while the rest waited for the task.
        assertEquals(QueueTimingSummary.MIXED,
            queueTimingSummary(
                listOf(item(SteeringMode.AH_AUTO), item(SteeringMode.AFTER_TASK)),
                SteeringMode.AH_AUTO))
        assertEquals(QueueTimingSummary.MIXED,
            queueTimingSummary(listOf(item(null), item(SteeringMode.AFTER_TASK)), SteeringMode.AH_AUTO))
    }

    @Test fun `send now confirms only while a run would be stopped`() {
        assertTrue(queueSendNowNeedsStopConfirm(busy = true))
        assertFalse(queueSendNowNeedsStopConfirm(busy = false))
    }

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"), File("../$path"))
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("source not found: $path")
    }

    @Test fun `stop stays reachable while a queue draft is typed`() {
        val composer = source(
            "src/main/java/com/androidharness/app/ui/chat/components/MessageComposer.kt")
        // Screenshot state: busy + empty shows Stop, but typing replaced it
        // with queue/btw, so stopping meant deleting the draft first.
        assertTrue(composer.contains("composer-stop-while-queueing"))
        assertTrue(composer.contains("composer-expanded-stop"))
        assertTrue(composer.contains("showQueueSend) {\n                    Box(Modifier.layoutId(ComposerSlot.EXPAND)"))
        // Placeholder and queue-button label name the tap's timing.
        assertTrue(composer.contains("defaultSteering == SteeringMode.AH_AUTO"))
        assertTrue(composer.contains("stateDescription = sendBlockedReason"))
    }

    @Test fun `queue card confirms destructive actions and keeps 48dp targets`() {
        val card = source("src/main/java/com/androidharness/app/ui/chat/TaskControls.kt")
        assertTrue(card.contains("steering_queue_send_now_title"))
        assertTrue(card.contains("steering_queue_remove_body"))
        assertTrue(card.contains("rememberSaveable { mutableStateOf(false) }"))
        assertTrue(card.contains("queue.firstOrNull { it.id == editingId }"))
        assertTrue(card.countOccurrences("Modifier.size(48.dp)") >= 4)
        assertTrue(card.contains("steering_queue_expanded"))
    }

    @Test fun `queue card stays while suggestion menus are open`() {
        val screen = source("src/main/java/com/androidharness/app/ui/chat/ChatScreen.kt")
        // r9 residual: the card hid under the "/" or "@" menu, jumping the
        // composer and removing queue actions mid-draft.
        assertFalse(screen.contains("if (!suggestionsOpen) MessageQueueCard("))
        assertTrue(screen.contains("MessageQueueCard("))
        // The other run-detail strips still step aside for the menu.
        assertTrue(screen.contains("if (!suggestionsOpen) RunTipHost("))
    }

    @Test fun `steer timing menu is discoverable without long press`() {
        val composer = source(
            "src/main/java/com/androidharness/app/ui/chat/components/MessageComposer.kt")
        // Visible chevron badge opens the same menu as the long-press,
        // shares its label, and is disabled with the send.
        assertTrue(composer.contains("composer-queue-send-menu"))
        assertTrue(composer.contains("Icons.Filled.ExpandLess"))
        assertTrue(composer.contains("onClickLabel = chooseLabel"))
        assertTrue(composer.contains("onLongClickLabel = chooseLabel"))
        // TalkBack hears the hint; a blocked reason still wins.
        assertTrue(composer.contains("steering_send_menu_hint"))
        assertTrue(composer.contains(
            "if (enabled) stateDescription = menuHint else sendBlockedReason?.let { stateDescription = it }"))
        // Menu survives rotation like the queue card dialogs.
        assertTrue(composer.contains("var menuOpen by rememberSaveable"))
    }

    private fun String.countOccurrences(needle: String): Int =
        split(needle).size - 1
}
