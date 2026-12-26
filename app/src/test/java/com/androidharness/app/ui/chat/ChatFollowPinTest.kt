package com.androidharness.app.ui.chat

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFollowPinTest {
    private val nearPx = 96

    private fun snapshot(
        totalItems: Int = 10,
        firstVisibleIndex: Int = 8,
        firstVisibleScrollOffset: Int = 40,
        lastVisibleIndex: Int = 9,
        lastVisibleOffset: Int = 700,
        lastVisibleSize: Int = 100,
        afterContentPadding: Int = 0,
        tail: Int = 0,
        viewportEndOffset: Int = 800,
        viewportHeight: Int = 800,
        scrollInProgress: Boolean = false,
    ) = ChatFollowSnapshot(
        totalItems, firstVisibleIndex, firstVisibleScrollOffset,
        lastVisibleIndex, lastVisibleOffset, lastVisibleSize,
        afterContentPadding, tail, viewportEndOffset, viewportHeight, scrollInProgress,
    )

    private fun decision(
        pinned: Boolean = true,
        userAway: Boolean = false,
        current: ChatFollowSnapshot,
        previous: ChatFollowSnapshot? = snapshot(),
        wasNearBottom: Boolean = true,
    ) = ChatFollowPin.decision(pinned, userAway, current, previous, wasNearBottom, nearPx)

    @Test fun `pinned at the bottom follows new content`() {
        assertEquals(ChatFollowDecision.FOLLOW, decision(current = snapshot()))
        // One small item appended below the fold is still near the bottom.
        assertEquals(
            ChatFollowDecision.FOLLOW,
            decision(current = snapshot(totalItems = 11, lastVisibleIndex = 9)),
        )
    }

    @Test fun `unpinned or detached readers are never followed`() {
        assertEquals(ChatFollowDecision.HOLD, decision(pinned = false, current = snapshot()))
        // A stale pin racing the detached latch switches off instead of yanking.
        assertEquals(
            ChatFollowDecision.UNPIN_AND_HOLD,
            decision(userAway = true, current = snapshot()),
        )
    }

    @Test fun `tool card expansion while pinned is followed however large`() {
        val expanded = snapshot(lastVisibleSize = 2_400)
        assertEquals(ChatFollowDecision.FOLLOW, decision(current = expanded))
        // Two items appended at once below the fold are growth, not absence.
        val appended = snapshot(totalItems = 12, lastVisibleIndex = 9)
        assertEquals(ChatFollowDecision.FOLLOW, decision(current = appended))
        // An item above the end expanding pushes the end down: also growth.
        val pushed = snapshot(lastVisibleOffset = 1_900)
        assertEquals(ChatFollowDecision.FOLLOW, decision(current = pushed))
        // The keyboard shrinking the viewport keeps the pin on the bottom.
        val shrunkViewport = snapshot(viewportEndOffset = 400, viewportHeight = 400)
        assertEquals(ChatFollowDecision.FOLLOW, decision(current = shrunkViewport))
    }

    @Test fun `scrolling up within the last item unpins instead of yanking back`() {
        // Same content, reader moved toward older items: unpin, do not yank.
        val scrolledUp = snapshot(firstVisibleIndex = 7, lastVisibleOffset = 900)
        assertEquals(ChatFollowDecision.UNPIN_AND_HOLD, decision(current = scrolledUp))
        // Scrolling up inside one long last item unscrolled the first item.
        val scrolledWithin = snapshot(
            firstVisibleIndex = 9, firstVisibleScrollOffset = 200,
            lastVisibleOffset = 900, lastVisibleSize = 2_400,
        )
        val pinnedWithin = snapshot(
            firstVisibleIndex = 9, firstVisibleScrollOffset = 1_700,
            lastVisibleOffset = -1_000, lastVisibleSize = 2_400,
        )
        assertEquals(
            ChatFollowDecision.UNPIN_AND_HOLD,
            decision(current = scrolledWithin, previous = pinnedWithin),
        )
        val scrolledUpItems = snapshot(firstVisibleIndex = 4, lastVisibleIndex = 6, lastVisibleOffset = 700)
        assertEquals(ChatFollowDecision.UNPIN_AND_HOLD, decision(current = scrolledUpItems))
    }

    @Test fun `explicit jump from far away holds until it lands near the bottom`() {
        val far = snapshot(lastVisibleIndex = 2, lastVisibleOffset = 700)
        assertEquals(
            ChatFollowDecision.HOLD,
            decision(current = far, previous = far, wasNearBottom = false),
        )
        assertEquals(
            ChatFollowDecision.FOLLOW,
            decision(current = snapshot(), previous = far, wasNearBottom = false),
        )
    }

    @Test fun `explicit jump follows once from far but never overrides detachment`() {
        val far = snapshot(firstVisibleIndex = 1, lastVisibleIndex = 3, lastVisibleOffset = 700)
        assertEquals(
            ChatFollowDecision.FOLLOW,
            ChatFollowPin.decision(true, userAway = false, far, far, wasNearBottom = false, nearPx, explicitJump = true),
        )
        assertEquals(
            ChatFollowDecision.UNPIN_AND_HOLD,
            ChatFollowPin.decision(true, userAway = true, far, far, wasNearBottom = false, nearPx, explicitJump = true),
        )
        assertEquals(
            ChatFollowDecision.HOLD,
            ChatFollowPin.decision(false, userAway = false, far, far, wasNearBottom = false, nearPx, explicitJump = true),
        )
    }

    @Test fun `empty and unmeasured lists hold`() {
        assertEquals(
            ChatFollowDecision.HOLD,
            decision(current = snapshot(totalItems = 0, lastVisibleIndex = -1)),
        )
        assertEquals(
            ChatFollowDecision.HOLD,
            decision(current = snapshot(lastVisibleIndex = -1)),
        )
    }

    @Test fun `content shrinking to a detached reader does not re-pin at rest`() {
        fun repin(userAway: Boolean) = ChatFollowPin.shouldRepinAtRest(
            pinned = false, userAway = userAway, returnToQuestion = false,
            gestureActive = false, detailReading = false, scrollInProgress = false,
            totalItems = 10, atBottom = true,
        )
        // Bottom reached the reader through a collapse: no re-pin, no yank on regrowth.
        assertFalse(repin(userAway = true))
        // Paused without ever scrolling away: resting at the bottom re-pins.
        assertTrue(repin(userAway = false))
    }

    @Test fun `resting re-pin waits for gestures scrolls and the question anchor`() {
        fun repin(
            pinned: Boolean = false, returnToQuestion: Boolean = false,
            gestureActive: Boolean = false, detailReading: Boolean = false,
            scrollInProgress: Boolean = false, totalItems: Int = 10, atBottom: Boolean = true,
        ) = ChatFollowPin.shouldRepinAtRest(
            pinned, userAway = false, returnToQuestion, gestureActive,
            detailReading, scrollInProgress, totalItems, atBottom,
        )
        assertFalse(repin(pinned = true))
        assertFalse(repin(returnToQuestion = true))
        assertFalse(repin(gestureActive = true))
        assertFalse(repin(detailReading = true))
        assertFalse(repin(scrollInProgress = true))
        assertFalse(repin(totalItems = 0))
        assertFalse(repin(atBottom = false))
    }

    @Test fun `long message reading is never snapped back to question top`() {
        fun reapply(first: Int, offset: Int, moving: Boolean = false) =
            ChatFollowPin.shouldReapplyQuestionAnchor(
                returnToQuestion = true, gestureActive = false,
                detailReading = false, scrollInProgress = moving,
                firstVisibleIndex = first, anchorIndex = 5,
                firstVisibleScrollOffset = offset)
        assertTrue(reapply(first = 5, offset = 32))
        assertFalse(reapply(first = 5, offset = 2_400))
        assertFalse(reapply(first = 6, offset = 0))
        assertFalse(reapply(first = 5, offset = 32, moving = true))
    }

    @Test fun `bottom check needs the last item within tolerance`() {
        fun atBottom(canScroll: Boolean, lastVisible: Int, distance: Int) =
            ChatFollowPin.isAtBottomPx(canScroll, totalItems = 10, lastVisible, distance, tolerancePx = 1)
        assertTrue(atBottom(canScroll = false, lastVisible = 3, distance = 5_000))
        assertTrue(atBottom(canScroll = true, lastVisible = 9, distance = 1))
        assertTrue(atBottom(canScroll = true, lastVisible = 9, distance = -200))
        assertFalse(atBottom(canScroll = true, lastVisible = 9, distance = 2))
        assertFalse(atBottom(canScroll = true, lastVisible = 8, distance = 0))
        assertFalse(atBottom(canScroll = true, lastVisible = -1, distance = 0))
    }

    @Test fun `distance excludes the unused trailing room`() {
        val withTail = snapshot(lastVisibleOffset = 900, tail = 300)
        assertEquals(-100, withTail.distanceToBottomPx)
        assertTrue(withTail.isNearBottom(nearPx))
        assertFalse(snapshot(lastVisibleIndex = 7).isNearBottom(nearPx))
    }

    @Test fun `growth attribution separates expansion from scrolling up`() {
        val before = snapshot()
        assertTrue(snapshot(totalItems = 11).grewSince(before))
        assertTrue(snapshot(lastVisibleSize = 300).grewSince(before))
        assertTrue(snapshot(lastVisibleOffset = 900).grewSince(before))
        assertTrue(snapshot(viewportHeight = 400).grewSince(before))
        assertTrue(snapshot(afterContentPadding = 200).grewSince(before))
        assertTrue(snapshot(tail = 0).grewSince(snapshot(tail = 300)))
        // The same offset push with the anchor moving backwards is a scroll up.
        val scrolled = snapshot(firstVisibleIndex = 7, lastVisibleOffset = 900)
        assertTrue(scrolled.scrolledAwaySince(before))
        assertFalse(scrolled.grewSince(before))
        assertFalse(snapshot(lastVisibleOffset = 500).grewSince(before))
        assertFalse(snapshot(lastVisibleSize = 40).grewSince(before))
        assertFalse(snapshot().grewSince(before))
    }

    @Test fun `end scroll by exact delta when tall last item already composed`() {
        // Bottom of a tall last message: composed, 300px still below.
        // Must scrollBy, never scrollToItem(last) top-aligning the message.
        val tall = snapshot(
            firstVisibleIndex = 9, firstVisibleScrollOffset = 2_100,
            lastVisibleOffset = -1_300, lastVisibleSize = 2_400,
        )
        assertEquals(300, tall.distanceToBottomPx)
        assertEquals(ChatEndScroll.By(300), ChatFollowPin.endScroll(tall))
        // Already at the true bottom: hold, position preserved exactly.
        val atBottom = snapshot(
            firstVisibleIndex = 9, firstVisibleScrollOffset = 2_400,
            lastVisibleOffset = -1_600, lastVisibleSize = 2_400,
        )
        assertEquals(ChatEndScroll.Hold, ChatFollowPin.endScroll(atBottom))
    }

    @Test fun `end scroll jumps only when last item uncomposed`() {
        assertEquals(
            ChatEndScroll.JumpThenSnap(9),
            ChatFollowPin.endScroll(snapshot(lastVisibleIndex = 6)),
        )
        assertEquals(
            ChatEndScroll.JumpThenSnap(9),
            ChatFollowPin.endScroll(snapshot(lastVisibleIndex = -1)),
        )
        assertEquals(
            ChatEndScroll.Hold,
            ChatFollowPin.endScroll(snapshot(totalItems = 0, lastVisibleIndex = -1)),
        )
    }

    @Test fun `end scroll keeps trailing room below the fold`() {
        // Tail room below the latest turn is not content: a negative delta
        // with tail scrolls back up by exactly the overshoot, as before.
        val overshot = snapshot(tail = 300)
        assertEquals(-300, overshot.distanceToBottomPx)
        assertEquals(ChatEndScroll.By(-300), ChatFollowPin.endScroll(overshot))
        // Without tail, past-the-bottom is simply hold.
        assertEquals(
            ChatEndScroll.Hold,
            ChatFollowPin.endScroll(snapshot(lastVisibleOffset = 500)),
        )
    }

    @Test fun `returning to the app never scrolls and end scroll never top-aligns`() {
        val source = File("src/main/java/com/androidharness/app/ui/chat/ChatScreen.kt")
            .readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("//") || line.startsWith("*")
            }
            .joinToString("\n")
        // The ON_STOP/ON_START pin save/restore must contain no scroll call:
        // app-switch return preserves index and pixel offset untouched.
        val lifecycle = source.substring(
            source.indexOf("var pinnedBeforeStop"),
            source.indexOf("LaunchedEffect(pinnedToBottom, listState)"),
        )
        assertTrue(lifecycle.contains("ON_STOP"))
        assertTrue(lifecycle.contains("ON_START"))
        assertFalse(lifecycle.contains("scrollToEnd"))
        assertFalse(lifecycle.contains("scrollToItem"))
        assertFalse(lifecycle.contains("animateScrollToItem"))
        // scrollToEnd delegates to the pure policy; the only jump left is
        // the uncomposed-end case, never an unconditional scrollToItem(last).
        val end = source.substring(
            source.indexOf("private suspend fun LazyListState.scrollToEnd"),
            source.indexOf("private suspend fun LazyListState.snapToEndIfDrifted"),
        )
        assertTrue(end.contains("ChatFollowPin.endScroll(followSnapshot(tail))"))
        assertTrue(end.contains("is ChatEndScroll.JumpThenSnap"))
        assertFalse(end.contains("scrollToItem(last)"))
        // The jump wait re-checks shouldScroll() each frame so a user grab
        // exits early; the snap itself stays behind its own guard.
        assertTrue(end.contains("while (frames < 30 && shouldScroll() &&"))
        assertTrue(end.contains("if (shouldScroll()) snapToEndIfDrifted(tail)"))
    }
}
