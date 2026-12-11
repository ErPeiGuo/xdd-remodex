package com.remodex.mobile.ui.turn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TurnTimelineFollowBottomTest {
    @Test
    fun followsWhenLastVisibleIsNearBottom() {
        assertTrue(
            shouldFollowTimelineBottom(
                totalItemsCount = 20,
                lastVisibleItemIndex = 18,
                thresholdItems = 2,
            ),
        )
    }

    @Test
    fun doesNotFollowWhenUserHasScrolledUp() {
        assertFalse(
            shouldFollowTimelineBottom(
                totalItemsCount = 40,
                lastVisibleItemIndex = 20,
                thresholdItems = 2,
            ),
        )
    }

    @Test
    fun missingLayoutDoesNotForceFollowForExistingItems() {
        assertFalse(shouldFollowTimelineBottom(totalItemsCount = 12, lastVisibleItemIndex = null))
    }

    @Test
    fun emptyTimelineCanFollow() {
        assertTrue(shouldFollowTimelineBottom(totalItemsCount = 0, lastVisibleItemIndex = null))
    }

    @Test
    fun releasingAtBottomOfTallReplyDoesNotRealignItsStart() {
        // The final row starts above the viewport. scrollToItem(last) would jump backwards.
        assertNull(target(canScrollForward = false, offset = -1100))
        assertNull(target(offset = -1100))
    }

    @Test
    fun growingVisibleReplyScrollsOnlyByItsOverflow() {
        assertEquals(TimelineBottomScroll.ByPixels(80), target(offset = -1100, size = 1580))
    }

    @Test
    fun followWaitsForManualDragAndFlingAndRespectsReadingHistory() {
        assertNull(target(dragging = true))
        assertNull(target(scrolling = true))
        assertNull(target(following = false))
    }

    @Test
    fun newRowsOutsideViewportAreBroughtIntoViewBeforeMeasuringBottom() {
        assertEquals(TimelineBottomScroll.ToItem(5), target(total = 6, last = 3))
    }

    @Test
    fun composerInsetGrowthAdvancesOnlyByAddedInset() {
        assertEquals(TimelineBottomScroll.ByPixels(60), target(offset = -1100, padding = 260))
    }

    @Test
    fun emptyUnmeasuredAndShortListsDoNotIssueScrollRequests() {
        assertNull(target(total = 0, last = null))
        assertNull(target(last = null))
        assertNull(target(size = 100))
        assertNull(target(canScrollForward = false, size = 1600))
    }

    @Test
    fun initialBottomScrollWaitsForActualTimelineItemsInsteadOfHeaderOnly() {
        // Header ("load earlier") alone produces lastTimelineListIndex == 0 while items are still preparing.
        assertFalse(
            shouldPerformInitialTimelineBottomScroll(
                lastTimelineListIndex = 0,
                hasTimelineItems = false,
                hasActivityRow = false,
                historyReady = false,
                seekingContent = false,
            ),
        )
        // Running activity row while history is still loading must not lock scroll at index 0.
        assertFalse(
            shouldPerformInitialTimelineBottomScroll(
                lastTimelineListIndex = 0,
                hasTimelineItems = false,
                hasActivityRow = true,
                historyReady = false,
                seekingContent = false,
            ),
        )
        // While seeking earlier pages for initial conversation content, wait before consuming initial jump.
        assertFalse(
            shouldPerformInitialTimelineBottomScroll(
                lastTimelineListIndex = 2,
                hasTimelineItems = true,
                hasActivityRow = false,
                historyReady = false,
                seekingContent = true,
            ),
        )
        // Once actual timeline items are prepared and seeking is done, jump to bottom.
        assertTrue(
            shouldPerformInitialTimelineBottomScroll(
                lastTimelineListIndex = 8,
                hasTimelineItems = true,
                hasActivityRow = false,
                historyReady = true,
                seekingContent = false,
            ),
        )
        // A fresh active thread with no prior messages yet can scroll once history is ready.
        assertTrue(
            shouldPerformInitialTimelineBottomScroll(
                lastTimelineListIndex = 0,
                hasTimelineItems = false,
                hasActivityRow = true,
                historyReady = true,
                seekingContent = false,
            ),
        )
    }

    @Test
    fun dampedBottomScrollConvergesMonotonicallyWithoutOvershoot() {
        assertEquals(0f, computeDampedBottomScrollStep(overflowPx = 0, dtNanos = 16_666_667L))
        assertEquals(2f, computeDampedBottomScrollStep(overflowPx = 2, dtNanos = 16_666_667L))

        var remaining = 420
        var frames = 0
        while (remaining > 0 && frames < 40) {
            val step = computeDampedBottomScrollStep(remaining, dtNanos = 16_666_667L)
            assertTrue(step > 0f && step <= remaining.toFloat(), "step=$step remaining=$remaining")
            val consumed = kotlin.math.round(step).toInt().coerceAtLeast(1).coerceAtMost(remaining)
            remaining -= consumed
            frames++
        }
        assertEquals(0, remaining)
        assertTrue(frames in 4..25, "expected smooth convergence in 4..25 frames, got $frames")

        // Clamped dt protects against huge jumps after a dropped frame.
        val clampedStep = computeDampedBottomScrollStep(overflowPx = 300, dtNanos = 500_000_000L)
        assertTrue(clampedStep < 300f && clampedStep > 100f, "unexpected clamped step $clampedStep")
    }

    private fun target(
        following: Boolean = true,
        dragging: Boolean = false,
        scrolling: Boolean = false,
        canScrollForward: Boolean = true,
        total: Int = 1,
        last: Int? = 0,
        offset: Int = 0,
        size: Int = 1500,
        padding: Int = 200,
    ) = timelineBottomScroll(
        following, dragging, scrolling, canScrollForward,
        total, last, offset, size, 600, padding,
    )
}
