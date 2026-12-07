package com.remodex.mobile.services

import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.ThreadHistoryPaginationState
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class HistoryPaginationProgressTest {
    private fun page(cursor: String?) = ThreadHistoryPage(emptyList(), cursor?.let(JSONValue::Str), itemPage = true)

    @Test fun provisionalEmptyStateDoesNotDiscardFirstRealTurnCursor() {
        val provisional = ThreadHistoryPaginationState(initialTurnsLoaded = true, waitingForFirstMessage = true)
        val actual = historyPaginationAfterPage(provisional, page("older").copy(itemPage = false), "a", "b", true)
        assertTrue(actual.canLoadOlder)
        assertFalse(actual.waitingForFirstMessage)
        assertEquals(JSONValue.Str("older"), actual.olderCursor)
    }

    @Test fun refreshThenFirstLoadMoreUsesTheFurthestCursorNotTheFirstPageAgain() {
        val initial = historyPaginationAfterPage(ThreadHistoryPaginationState(), page("page-2"), "turn-90", "row-90", true, 1)
        val older = historyPaginationAfterPage(initial, page("page-3"), "turn-60", "row-60", false)
        val oldest = historyPaginationAfterPage(older, page("page-4"), "turn-30", "row-30", false)
        val refreshed = historyPaginationAfterPage(oldest, page("page-2"), "turn-90", "row-90", true, 2, "latest-activity")
        assertEquals(JSONValue.Str("page-4"), refreshed.olderCursor)
        assertEquals("row-30", refreshed.olderPageAnchorMessageId)
        assertEquals("turn-30", refreshed.olderPageAnchorTurnId)
        assertEquals(2L, refreshed.initialLoadRevision)
        assertEquals("latest-activity", refreshed.loadedActivityRevision)
    }

    @Test fun refreshDoesNotResurrectLoadMoreAfterHistoryWasExhausted() {
        val initial = historyPaginationAfterPage(ThreadHistoryPaginationState(), page("page-2"), "turn-90", "row-90", true, 1)
        val exhausted = historyPaginationAfterPage(initial, page(null), "start", "start-row", false)
        val refreshed = historyPaginationAfterPage(exhausted, page("page-2"), "turn-90", "row-90", true, 2)
        assertFalse(refreshed.canLoadOlder)
        assertTrue(refreshed.hasAuthoritativeLocalHistoryStart)
        assertEquals("start-row", refreshed.olderPageAnchorMessageId)
    }

    @Test fun protocolChangeOrCompleteServerSnapshotEstablishesANewBoundary() {
        val old = historyPaginationAfterPage(ThreadHistoryPaginationState(), page("old"), "t", "r", true, 1)
        val complete = historyPaginationAfterPage(old, page(null), "start", "start-row", true, 2)
        assertFalse(complete.canLoadOlder)
        assertEquals("start-row", complete.olderPageAnchorMessageId)
        val fallback = historyPaginationAfterPage(old, page("turn-cursor").copy(itemPage = false), "turn-anchor", "row-anchor", true, 3)
        assertEquals(JSONValue.Str("turn-cursor"), fallback.olderCursor)
        assertFalse(fallback.usesItemPagination)
        assertEquals("row-anchor", fallback.olderPageAnchorMessageId)
    }

    @Test fun ordinaryOlderLoadsContinueAdvancingAndNewRowsDoNotResetProgress() {
        val first = historyPaginationAfterPage(ThreadHistoryPaginationState(), page("2"), "a", "a", true, 1)
        val second = historyPaginationAfterPage(first, page("3"), "b", "b", false)
        val refresh = historyPaginationAfterPage(second, page("newest-gap"), "new", "new", true, 2)
        assertEquals(JSONValue.Str("3"), refresh.olderCursor)
        val third = historyPaginationAfterPage(refresh, page("4"), "c", "c", false)
        assertEquals(JSONValue.Str("4"), third.olderCursor)
        assertEquals(2L, third.initialLoadRevision)
    }

    private fun gapPage(cursor: String?, item: String) = page(cursor).copy(turns = listOf(JSONValue.Obj(mapOf(
        "id" to JSONValue.Str("turn"), "items" to JSONValue.Arr(listOf(JSONValue.Obj(mapOf("id" to JSONValue.Str(item))))),
    ))))

    @Test fun manualGapRetainsTheOlderBoundaryAndStopsAtCachedTail() {
        val state = ThreadHistoryPaginationState(olderCursor = JSONValue.Str("oldest"),
            recentGapCursor = JSONValue.Str("gap-1"), recentGapTail = "turn" to "cached", recentGapAnchor = "latest")
        val next = historyPaginationAfterGap(state, gapPage("gap-2", "missing"), "missing")
        assertEquals(JSONValue.Str("oldest"), next.olderCursor)
        assertEquals(JSONValue.Str("gap-2"), next.recentGapCursor)
        assertEquals("missing", next.recentGapAnchor)
        val done = historyPaginationAfterGap(next, gapPage("older-cache", "cached"), "cached")
        assertNull(done.recentGapCursor)
        assertEquals(JSONValue.Str("oldest"), done.olderCursor)
        assertTrue(done.canLoadOlder)
    }

    @Test fun gapRemainsLoadableEvenWhenPreviouslyCachedHistoryReachedStart() {
        val state = ThreadHistoryPaginationState(hasAuthoritativeLocalHistoryStart = true,
            recentGapCursor = JSONValue.Str("gap"), recentGapTail = "turn" to "cached")
        assertTrue(state.canLoadOlder)
        assertFalse(historyPaginationAfterGap(state, gapPage(null, "last"), "last").canLoadOlder)
    }

    @Test fun evictedBoundaryIsRebuiltAndManualGapDoesNotReplayConsumedPages() {
        val invalidated = ThreadHistoryPaginationState(requiresHistoryReload = true)
        assertTrue(invalidated.canLoadOlder)
        val recent = historyPaginationAfterPage(invalidated, page("gap"), "turn", "new", true, 2)
        assertFalse(recent.requiresHistoryReload)
        val gap = recent.copy(recentGapCursor = JSONValue.Str("gap"), recentGapTail = "turn" to "cached", recentGapOwnsBoundary = true)
        val next = historyPaginationAfterGap(gap, gapPage("gap-2", "missing"), "missing")
        assertEquals(JSONValue.Str("gap-2"), next.olderCursor)
        val done = historyPaginationAfterGap(next, gapPage("older", "cached"), "cached")
        assertNull(done.recentGapCursor)
        assertEquals(JSONValue.Str("older"), done.olderCursor)
        assertFalse(done.recentGapOwnsBoundary)
    }
}
