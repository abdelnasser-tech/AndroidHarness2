package com.androidharness.app.ui.chat

import com.androidharness.app.ui.chat.components.attachmentRemoveLabel
import com.androidharness.app.ui.chat.components.removeBadgeHitGeometry
import com.androidharness.app.ui.common.composerHitOverflowDp
import com.androidharness.app.ui.common.composerHitSizeDp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerHitTargetTest {
    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"), File("../$path"))
        return candidates.firstOrNull { it.exists() }?.readText()
            ?: error("source not found: $path")
    }

    private fun String.countOccurrences(needle: String): Int =
        split(needle).size - 1

    @Test fun `composer actions get a 48dp hit box without repainting larger`() {
        // Desktop-input 36, expand 36, permission/stop-while-queueing 40,
        // phone actions 44, expanded editor 48, desktop 52.
        for (visual in listOf(36, 40, 44, 48, 52)) {
            assertTrue(composerHitSizeDp(visual) >= 48)
            assertTrue(composerHitSizeDp(visual) >= visual)
        }
        assertEquals(48, composerHitSizeDp(36))
        assertEquals(48, composerHitSizeDp(44))
        assertEquals(52, composerHitSizeDp(52))
        // Centred overflow into the slot padding, not row growth.
        assertEquals(6, composerHitOverflowDp(36))
        assertEquals(4, composerHitOverflowDp(40))
        assertEquals(2, composerHitOverflowDp(44))
        assertEquals(0, composerHitOverflowDp(48))
        assertEquals(0, composerHitOverflowDp(52))
    }

    @Test fun `attachment remove badge hit box is 48dp and keeps the painted badge`() {
        val badge = removeBadgeHitGeometry()
        assertEquals(48, badge.hitSizeDp)
        // Painted 20dp badge unchanged inside the pinned 28dp box:
        // left 4, bottom 24 relative to that box.
        assertEquals(4, badge.offsetXDp + badge.visualInsetDp)
        val hitTop = (28 - badge.hitSizeDp) + badge.offsetYDp
        assertEquals(24, hitTop + badge.hitSizeDp - badge.visualInsetDp)
        // Only the 2dp slop reaches toward the tile; the rest of the hit
        // box grows up and to the end, past the tray corner.
        assertEquals(2, badge.visualInsetDp)
        assertTrue(hitTop < 0)
    }

    @Test fun `attachment remove labels name their position only when grouped`() {
        assertEquals("Remove", attachmentRemoveLabel("Remove", index = 0, count = 1))
        assertEquals("Remove, 1 / 3", attachmentRemoveLabel("Remove", index = 0, count = 3))
        assertEquals("Remove, 3 / 3", attachmentRemoveLabel("Remove", index = 2, count = 3))
    }

    @Test fun `every composer action routes through the 48dp hit pattern`() {
        val composer = source(
            "src/main/java/com/androidharness/app/ui/chat/components/MessageComposer.kt")
        // Send/stop/queue/live/disabled/mic/discard/plus/ask-aside faces
        // keep their painted size; the hit node is what grows.
        assertTrue(composer.countOccurrences("visualSize = actionSize") >= 7)
        assertTrue(composer.countOccurrences("visualSize = size") >= 3)
        assertTrue(composer.contains("visualSize = 36.dp"))
        assertTrue(composer.contains("visualSize = 40.dp"))
        assertFalse(composer.contains("Modifier.size(actionSize)\n                        .semantics"))
        assertFalse(composer.contains("Modifier.size(36.dp).testTag(\"composer-expand\")"))
        assertFalse(composer.contains("Modifier.size(40.dp).testTag(\"composer-stop-while-queueing\")"))
        // Gesture/combined-clickable actions overflow a pinned face.
        assertEquals(3, composer.countOccurrences("requiredSize(composerHitSizeDp"))
        assertTrue(composer.contains("requiredSizeIn(minWidth = 48.dp, minHeight = 48.dp)"))
        assertTrue(composer.contains(".requiredSize(48.dp)"))
        // The shared button pins layout to the face and clicks the hit box.
        val controls = source(
            "src/main/java/com/androidharness/app/ui/common/ExpressiveControls.kt")
        assertTrue(controls.contains("Box(Modifier.size(visualSize), contentAlignment = Alignment.Center)"))
        assertTrue(controls.contains(".requiredSize(hitSize)"))
        assertTrue(controls.contains("role = Role.Button"))
        // Permission face is 40dp in a 48dp slot.
        val permission = source(
            "src/main/java/com/androidharness/app/ui/chat/components/PermissionModeButton.kt")
        assertTrue(permission.contains("visualSize = size"))
        // Attachment tray badge and mention rows.
        val tray = source(
            "src/main/java/com/androidharness/app/ui/chat/components/ComposerAttachmentTray.kt")
        assertTrue(tray.contains("requiredSize(badge.hitSizeDp.dp)"))
        assertFalse(tray.contains(".size(28.dp)\n            .clip(CircleShape)"))
        val statusBars = source(
            "src/main/java/com/androidharness/app/ui/chat/components/StatusBars.kt")
        assertTrue(statusBars.contains(".heightIn(min = 48.dp)\n                        .padding(horizontal = 14.dp, vertical = 9.dp)"))
    }

    @Test fun `composer actions keep spoken labels and state`() {
        val composer = source(
            "src/main/java/com/androidharness/app/ui/chat/components/MessageComposer.kt")
        // Plus menu announces open/closed; plain send announces why it is
        // blocked, like the queue and expanded sends already did.
        assertTrue(composer.contains("if (expanded) R.string.ui_expanded else R.string.ui_collapsed"))
        assertTrue(composer.countOccurrences(
            "if (!sendAllowed && sendBlockedReason != null) stateDescription = sendBlockedReason") >= 2)
        // Groq mic and improve are buttons to TalkBack, not bare clickables.
        assertTrue(composer.contains("role = androidx.compose.ui.semantics.Role.Button"))
        val permission = source(
            "src/main/java/com/androidharness/app/ui/chat/components/PermissionModeButton.kt")
        assertTrue(permission.contains("if (expanded) R.string.ui_expanded else R.string.ui_collapsed"))
        val tray = source(
            "src/main/java/com/androidharness/app/ui/chat/components/ComposerAttachmentTray.kt")
        assertTrue(tray.contains("attachmentRemoveLabel("))
        assertTrue(tray.contains("contentDescription = openLabel"))
    }
}
