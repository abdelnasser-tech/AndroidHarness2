package com.androidharness.app.ui.chat.components

import com.androidharness.app.R
import com.androidharness.app.agent.LoopBreakerAction
import com.androidharness.app.agent.LoopBreakerInfo
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopBreakerCardTest {
    private fun breaker(
        tool: String = "file_info",
        count: Int = 2,
        errorClass: String? = "not_found",
        at: Long = 2_000,
    ) = LoopBreakerInfo(tool, count, errorClass, "fix", blocked = true, at = at)

    @Test fun `device shape file_info not_found offers skip and retry with path fix`() {
        // Device turn 2026-12-24: file_info pass-diag/counts.py failed
        // twice not_found, third identical call blocked.
        val device = breaker()
        assertEquals(R.string.ui_loop_breaker_fix_not_found,
            loopBreakerFixRes(device.errorClass))
        assertEquals(
            listOf(LoopBreakerAction.SKIP, LoopBreakerAction.RETRY_WITH_CHANGE),
            loopBreakerActions(device.errorClass),
        )
    }

    @Test fun `every policy error class maps to a concrete fix`() {
        assertEquals(R.string.ui_loop_breaker_fix_not_a_file,
            loopBreakerFixRes("not_a_directory"))
        assertEquals(R.string.ui_loop_breaker_fix_image,
            loopBreakerFixRes("unsupported_image"))
        assertEquals(R.string.ui_loop_breaker_fix_arguments,
            loopBreakerFixRes("unknown_tool"))
        assertEquals(R.string.ui_loop_breaker_fix_binary,
            loopBreakerFixRes("binary_text_read"))
        assertEquals(R.string.ui_loop_breaker_fix_generic,
            loopBreakerFixRes("permission_denied"))
        assertEquals(R.string.ui_loop_breaker_fix_generic, loopBreakerFixRes(null))
    }

    @Test fun `denial protected and subagent blocks never offer retry`() {
        for (errorClass in listOf("user_denied", "protected_path", "subagent_unavailable")) {
            assertEquals(errorClass, listOf(LoopBreakerAction.SKIP),
                loopBreakerActions(errorClass))
        }
    }

    @Test fun `dismissal key distinguishes later blocks`() {
        val first = breaker()
        assertEquals(loopBreakerCardKey(first), loopBreakerCardKey(breaker()))
        assertNotEquals(loopBreakerCardKey(first),
            loopBreakerCardKey(breaker(at = 3_000)))
        assertNotEquals(loopBreakerCardKey(first),
            loopBreakerCardKey(breaker(count = 3)))
        assertNotEquals(loopBreakerCardKey(first),
            loopBreakerCardKey(breaker(errorClass = "permission_denied")))
        assertNotEquals(loopBreakerCardKey(first),
            loopBreakerCardKey(breaker(tool = "read_file")))
    }

    @Test fun `card announces itself and keeps 48dp targets`() {
        val source = File(
            "src/main/java/com/androidharness/app/ui/chat/components/StatusBars.kt",
        ).takeIf { it.isFile }?.readText()
            ?: File("app/src/main/java/com/androidharness/app/ui/chat/components/StatusBars.kt")
                .readText()
        val card = source.substringAfter("internal fun LoopBreakerCard")
        assertTrue(card.contains("liveRegion = LiveRegionMode.Assertive"))
        assertTrue(card.contains("heading()"))
        assertTrue(card.contains("Modifier.heightIn(min = 48.dp)"))
        // Armed (not blocked) state never renders the card, and a
        // stall report (not busy) offers no steering actions.
        assertTrue(source.contains("activity.loopBreaker?.takeIf { it.blocked }"))
        assertTrue(source.contains("onAction = onLoopBreakerAction?.takeIf { busy }"))
    }
}
