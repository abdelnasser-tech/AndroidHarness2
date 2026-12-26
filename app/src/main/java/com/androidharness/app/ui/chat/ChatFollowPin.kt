package com.androidharness.app.ui.chat

/**
 * Pinned-only follow logic for a streaming transcript.
 *
 * Following is a user-intent state, not a layout state. Layout reaching the
 * bottom on its own (a tool card collapsing, a withdrawn draft, a transient
 * measure) must never re-pin a reader who scrolled up: only the reader
 * returning near the bottom, or an explicit jump, resumes following. The
 * [userAway] latch records that intent; these pure decisions consume it so
 * the rules can be unit-tested without a composition.
 */
internal enum class ChatFollowDecision { FOLLOW, HOLD, UNPIN_AND_HOLD }

/**
 * How a legitimate scroll-to-bottom (pinned follow, explicit jump) reaches
 * the true bottom. [By] is an exact pixel delta and never re-anchors the
 * list; [JumpThenSnap] is only for when the last item is not composed yet.
 * There is deliberately no resume/return action: returning to the app must
 * preserve the list state's index and pixel offset untouched.
 */
internal sealed interface ChatEndScroll {
    data object Hold : ChatEndScroll
    data class By(val deltaPx: Int) : ChatEndScroll
    data class JumpThenSnap(val index: Int) : ChatEndScroll
}

/** One layout reading of the tail of a lazy list, in pixels. */
internal data class ChatFollowSnapshot(
    val totalItems: Int,
    val firstVisibleIndex: Int,
    val firstVisibleScrollOffset: Int,
    val lastVisibleIndex: Int,
    val lastVisibleOffset: Int,
    val lastVisibleSize: Int,
    val afterContentPadding: Int,
    val tail: Int,
    val viewportEndOffset: Int,
    val viewportHeight: Int,
    val scrollInProgress: Boolean,
) {
    /**
     * Distance from the last visible item's bottom edge to the viewport
     * bottom. Only the true distance to the end when the last visible item
     * is the last item; otherwise a lower bound (more content sits below).
     * [tail] is unused room below the latest turn and does not count.
     */
    val distanceToBottomPx: Int
        get() = lastVisibleOffset + lastVisibleSize + afterContentPadding - tail - viewportEndOffset

    val itemsBelowVisible: Int get() = totalItems - 1 - lastVisibleIndex

    fun isNearBottom(nearThresholdPx: Int): Boolean =
        totalItems > 0 && lastVisibleIndex >= 0 && itemsBelowVisible in 0..1 &&
            distanceToBottomPx <= nearThresholdPx

    /**
     * True when the reader moved toward older content since [previous]:
     * the first visible item went backwards or unscrolled. Content growing
     * below the first visible item leaves that anchor untouched, which is
     * what tells an expansion apart from a scroll up; both push the last
     * visible item's offset down.
     */
    fun scrolledAwaySince(previous: ChatFollowSnapshot): Boolean =
        firstVisibleIndex < previous.firstVisibleIndex ||
            (firstVisibleIndex == previous.firstVisibleIndex &&
                firstVisibleScrollOffset < previous.firstVisibleScrollOffset)

    /**
     * True when the end moved away because content grew: an item appended,
     * the last item expanded, an item above it expanded under a steady
     * first-visible anchor, or the viewport shrank.
     */
    fun grewSince(previous: ChatFollowSnapshot): Boolean =
        totalItems > previous.totalItems ||
            lastVisibleSize > previous.lastVisibleSize ||
            viewportHeight < previous.viewportHeight ||
            afterContentPadding > previous.afterContentPadding ||
            tail < previous.tail ||
            (lastVisibleOffset > previous.lastVisibleOffset && !scrolledAwaySince(previous))
}

internal object ChatFollowPin {
    /**
     * Whether the follow effect may scroll to the end for [current].
     *
     * [wasNearBottom] is the position at the previous reading (or when
     * following was switched on). Growth from a near-bottom position is
     * followed however large the expansion; a far position that growth does
     * not explain is the reader having moved away, so following switches
     * off instead of yanking them back. A far position with no near
     * predecessor is an explicit jump/anchor still in flight: hold and let
     * it land, then following resumes from near the bottom. [explicitJump]
     * is a jump with no flight of its own (a Latest button relying on the
     * follow effect to scroll): follow once, from wherever the reader is.
     */
    fun decision(
        pinned: Boolean,
        userAway: Boolean,
        current: ChatFollowSnapshot,
        previous: ChatFollowSnapshot?,
        wasNearBottom: Boolean,
        nearThresholdPx: Int,
        explicitJump: Boolean = false,
    ): ChatFollowDecision {
        if (!pinned) return ChatFollowDecision.HOLD
        if (userAway) return ChatFollowDecision.UNPIN_AND_HOLD
        if (current.totalItems <= 0) return ChatFollowDecision.HOLD
        if (explicitJump) return ChatFollowDecision.FOLLOW
        if (current.lastVisibleIndex < 0) return ChatFollowDecision.HOLD
        if (current.isNearBottom(nearThresholdPx)) return ChatFollowDecision.FOLLOW
        if (!wasNearBottom) return ChatFollowDecision.HOLD
        if (previous != null && current.scrolledAwaySince(previous)) {
            return ChatFollowDecision.UNPIN_AND_HOLD
        }
        val grew = previous != null && current.grewSince(previous)
        return if (grew) ChatFollowDecision.FOLLOW else ChatFollowDecision.UNPIN_AND_HOLD
    }

    /**
     * Resting at the true bottom may resume following only when the reader
     * never scrolled away: a pause without movement (tapping a card,
     * leaving and returning) re-pins, but content shrinking until the
     * bottom reaches a detached reader does not.
     */
    fun shouldRepinAtRest(
        pinned: Boolean,
        userAway: Boolean,
        returnToQuestion: Boolean,
        gestureActive: Boolean,
        detailReading: Boolean,
        scrollInProgress: Boolean,
        totalItems: Int,
        atBottom: Boolean,
    ): Boolean = !pinned && !userAway && !returnToQuestion && !gestureActive &&
        !detailReading && !scrollInProgress && totalItems > 0 && atBottom

    /**
     * Question-anchor reapply is only for layout drift at the anchor
     * itself. A reader who flung into a long message (first visible
     * past the question, or deep offset inside it) is reading there;
     * snapping back to the top is the reported fling-back bug. No
     * auto-scroll unless still at the anchor or pinned to bottom.
     */
    fun shouldReapplyQuestionAnchor(
        returnToQuestion: Boolean,
        gestureActive: Boolean,
        detailReading: Boolean,
        scrollInProgress: Boolean,
        firstVisibleIndex: Int,
        anchorIndex: Int,
        firstVisibleScrollOffset: Int,
    ): Boolean = returnToQuestion && !gestureActive && !detailReading &&
        !scrollInProgress && firstVisibleIndex == anchorIndex &&
        firstVisibleScrollOffset in 1..64

    /**
     * End-scroll action for [current]. When the last item is already
     * composed, scroll by the exact remaining distance: scrollToItem(last)
     * top-aligns a tall last item, which is the app-switch snap-to-top bug
     * (the corrective snap then read the pre-jump layout, saw delta 0 at
     * the bottom the reader was already on, and never corrected). Only an
     * uncomposed end may jump, and the caller must snap after the jump's
     * own layout lands. [ChatFollowSnapshot.tail] room below the latest
     * turn stays below the fold, matching the old snap.
     */
    fun endScroll(current: ChatFollowSnapshot): ChatEndScroll {
        if (current.totalItems <= 0) return ChatEndScroll.Hold
        val last = current.totalItems - 1
        if (current.lastVisibleIndex != last) return ChatEndScroll.JumpThenSnap(last)
        val delta = current.distanceToBottomPx
        return if (delta > 0 || (current.tail > 0 && delta < 0)) {
            ChatEndScroll.By(delta)
        } else {
            ChatEndScroll.Hold
        }
    }

    /** Pure form of the bottom check, shared by the screen and its tests. */
    fun isAtBottomPx(
        canScrollForward: Boolean,
        totalItems: Int,
        lastVisibleIndex: Int,
        distanceToBottomPx: Int,
        tolerancePx: Int,
    ): Boolean {
        if (!canScrollForward) return true
        if (lastVisibleIndex < 0 || lastVisibleIndex != totalItems - 1) return false
        return distanceToBottomPx <= tolerancePx
    }
}
