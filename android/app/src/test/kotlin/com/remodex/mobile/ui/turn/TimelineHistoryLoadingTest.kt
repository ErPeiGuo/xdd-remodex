package com.remodex.mobile.ui.turn

import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.ui.agent.TimelineListItem
import com.remodex.mobile.core.model.CodexMessageKind
import java.time.Instant
import kotlin.test.*

class TimelineHistoryLoadingTest {
    private fun row(i: Int) = CodexMessage(id = "$i", threadId = "t", role = CodexMessageRole.user, text = "$i", createdAt = Instant.EPOCH)

    @Test fun autoLoadRequiresAUserHistoryGestureAndNeverConsumesScroll() {
        val gate = TimelineHistoryAutoLoadGate()
        assertFalse(gate.scroll(20f, false, true, true))
        gate.beginGesture()
        assertFalse(gate.scroll(-20f, true, true, true))
        assertFalse(gate.scroll(20f, true, false, true))
        assertTrue(gate.scroll(20f, true, true, true))
        repeat(100) { assertFalse(gate.scroll(20f, true, true, true)) }
        gate.beginGesture()
        assertTrue(gate.scroll(20f, true, true, true))
    }

    @Test fun flingCanReachTopButBusyErrorAndCancelledGesturesDoNotLoad() {
        val gate = TimelineHistoryAutoLoadGate()
        gate.beginGesture()
        assertFalse(gate.scroll(10f, true, false, true))
        assertFalse(gate.scroll(10f, false, true, false))
        assertTrue(gate.scroll(10f, false, true, true))
        gate.beginGesture();gate.cancelGesture()
        assertFalse(gate.scroll(10f, false, true, true))
    }

    @Test fun readerWindowDoesNotShiftWhenOlderHistoryOrNewLiveMessagesArrive() {
        val initial = (80..99).map(::row)
        assertEquals(0, timelineWindowStartIndex(initial, null, 48, true))
        val prepended = (0..99).map(::row)
        assertEquals(80, timelineWindowStartIndex(prepended, "80", 48, false))
        val streaming = (0..130).map(::row)
        assertEquals(80, timelineWindowStartIndex(streaming, "80", 48, false))
        assertEquals(83, timelineWindowStartIndex(streaming, "80", 48, true))
    }

    @Test fun viewportAnchorSurvivesPrependingAndARegroupedToolRow() {
        val rows = (0..4).map(::row)
        val old = TimelineListItem.CommandExecutionGroup(rows.drop(2))
        val anchor = HistoryViewportAnchor(old.stableKey, "2", 53)
        val expanded = listOf(TimelineListItem.Single(row(-1)), TimelineListItem.CommandExecutionGroup(rows))
        assertEquals(1, historyAnchorIndex(expanded, anchor))
        assertNull(historyAnchorIndex(listOf(TimelineListItem.Single(row(9))), anchor))

        // Multi-message anchor still finds the group even if its first message was removed/reordered.
        val multiAnchor = HistoryViewportAnchor("old-group-key", listOf("missing", "3", "4"), 40)
        assertEquals(1, historyAnchorIndex(expanded, multiAnchor))
    }

    @Test fun cachedCommandRowsExtendTheWindowThroughToTheOlderUserMessage() {
        val rows = listOf(row(0).copy(turnId = "turn")) +
            (1..240).map { row(it).copy(turnId = "turn", role = CodexMessageRole.system, kind = CodexMessageKind.commandExecution) } +
            row(241).copy(turnId = "turn", role = CodexMessageRole.assistant, text = "final answer")
        assertEquals(0, olderHistoryRevealStart(rows, boundary = rows.size - 48))
    }

    @Test fun normalDialogueAndActivityOnlyEndKeepABoundedBatch() {
        val rows = (0..200).map(::row)
        assertEquals(120, olderHistoryRevealStart(rows, boundary = 200))
        assertEquals(176, olderHistoryRevealStart(rows, boundary = 200, maxBatch = 24))
        val onlyActivity = rows.map { it.copy(role = CodexMessageRole.system, kind = CodexMessageKind.fileChange) }
        assertEquals(120, olderHistoryRevealStart(onlyActivity, boundary = 200))
    }

    @Test fun anchorRestoresWhenStillNearTopEvenIfGestureTickedDuringLoad() {
        assertTrue(shouldRestoreHistoryAnchor(gestureChanged = false, firstVisibleItemIndex = 10, headerCount = 1))
        assertTrue(shouldRestoreHistoryAnchor(gestureChanged = true, firstVisibleItemIndex = 0, headerCount = 1))
        assertTrue(shouldRestoreHistoryAnchor(gestureChanged = true, firstVisibleItemIndex = 2, headerCount = 1))
        assertFalse(shouldRestoreHistoryAnchor(gestureChanged = true, firstVisibleItemIndex = 6, headerCount = 1))
    }

    @Test fun selectHistoryViewportAnchorIgnoresNewlyPrependedRowsAndKeepsPreLoadAnchor() {
        val rows = (0..5).map(::row)
        val boundary = 3 // rows 0..2 are newly prepended; rows 3..5 were the prior visible window.
        val prependedAnchor = HistoryViewportAnchor(TimelineListItem.Single(rows[0]).stableKey, "0", 148)
        val initialAnchor = HistoryViewportAnchor(TimelineListItem.Single(rows[3]).stableKey, "3", 148)
        val presentationItems = rows.map { TimelineListItem.Single(it) }

        // If a newly prepended row leaked to the top before reveal, never lock onto it.
        assertEquals(
            initialAnchor,
            selectHistoryViewportAnchor(rows, boundary, currentAnchor = prependedAnchor, initialAnchor = initialAnchor, presentationItems = presentationItems),
        )

        // If the reader scrolled slightly within the existing window during load, honor that refined anchor.
        val scrolledExistingAnchor = HistoryViewportAnchor(TimelineListItem.Single(rows[4]).stableKey, "4", 24)
        assertEquals(
            scrolledExistingAnchor,
            selectHistoryViewportAnchor(rows, boundary, currentAnchor = scrolledExistingAnchor, initialAnchor = initialAnchor, presentationItems = presentationItems),
        )

        // If both anchors are missing/invalid, fall back to the first item of the existing window (row 3), not row 0.
        val fallback = selectHistoryViewportAnchor(rows, boundary, currentAnchor = prependedAnchor, initialAnchor = null, presentationItems = presentationItems)
        assertEquals(listOf("3"), fallback?.messageIds)
        assertEquals(0, fallback?.offset)
    }

    @Test fun timelineAtOrNearHistoryTopHandlesHeaderAndThresholdMargins() {
        assertTrue(isTimelineAtOrNearHistoryTop(canScrollBackward = false, firstVisibleItemIndex = 3, firstVisibleItemScrollOffset = 200, headerCount = 1))
        assertTrue(isTimelineAtOrNearHistoryTop(canScrollBackward = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 140, headerCount = 1))
        assertTrue(isTimelineAtOrNearHistoryTop(canScrollBackward = true, firstVisibleItemIndex = 1, firstVisibleItemScrollOffset = 96, headerCount = 1))
        assertFalse(isTimelineAtOrNearHistoryTop(canScrollBackward = true, firstVisibleItemIndex = 1, firstVisibleItemScrollOffset = 97, headerCount = 1))
        assertTrue(isTimelineAtOrNearHistoryTop(canScrollBackward = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 96, headerCount = 0))
        assertFalse(isTimelineAtOrNearHistoryTop(canScrollBackward = true, firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 97, headerCount = 0))
    }

    @Test fun autoLoadGateAllowsRetryOnNextUserGestureWithoutRepeatingCurrentFling() {
        val gate = TimelineHistoryAutoLoadGate()
        gate.beginGesture()
        assertTrue(gate.scroll(deltaY = 18f, userInput = true, atStart = true, enabled = true))
        assertFalse(gate.scroll(deltaY = 24f, userInput = true, atStart = true, enabled = true))
        gate.beginGesture()
        assertTrue(gate.scroll(deltaY = 12f, userInput = true, atStart = true, enabled = true))
    }
}
