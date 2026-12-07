package com.remodex.mobile.services

import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.ThreadHistoryPaginationState

internal fun historyPaginationAfterPage(
    previous: ThreadHistoryPaginationState,
    page: ThreadHistoryPage,
    oldestTurnId: String?,
    oldestMessageId: String?,
    initialLoad: Boolean,
    revision: Long = previous.initialLoadRevision,
    activityRevision: String? = null,
): ThreadHistoryPaginationState {
    // Refreshing the newest window does not undo pages already loaded at the older boundary.
    // A complete server snapshot or a pagination protocol change establishes a new boundary.
    val keepOlderBoundary = initialLoad && !previous.requiresHistoryReload && (previous.canLoadOlder || previous.hasAuthoritativeLocalHistoryStart) &&
        previous.usesItemPagination == page.itemPage && page.nextCursor != null
    return previous.copy(
        requiresHistoryReload = false,
        waitingForFirstMessage = false,
        olderCursor = if (keepOlderBoundary) previous.olderCursor else page.nextCursor,
        exhaustedOlderCursor = if (keepOlderBoundary) previous.exhaustedOlderCursor else if (page.nextCursor == null) JSONValue.Null else null,
        hasAuthoritativeLocalHistoryStart = if (keepOlderBoundary) previous.hasAuthoritativeLocalHistoryStart else page.nextCursor == null,
        initialTurnsLoaded = initialLoad || previous.initialTurnsLoaded,
        initialLoadRevision = if (initialLoad) revision else previous.initialLoadRevision,
        loadedActivityRevision = if (initialLoad) activityRevision else previous.loadedActivityRevision,
        olderPageAnchorTurnId = if (keepOlderBoundary) previous.olderPageAnchorTurnId else oldestTurnId ?: previous.olderPageAnchorTurnId,
        usesItemPagination = page.itemPage,
        olderPageAnchorMessageId = if (keepOlderBoundary) previous.olderPageAnchorMessageId else oldestMessageId ?: previous.olderPageAnchorMessageId,
        lastPageItemKeys = if (keepOlderBoundary) previous.lastPageItemKeys else page.itemKeys,
        recentGapCursor = previous.recentGapCursor.takeIf { page.itemPage && page.nextCursor != null },
        recentGapTail = previous.recentGapTail.takeIf { page.itemPage && page.nextCursor != null },
        recentGapAnchor = previous.recentGapAnchor.takeIf { page.itemPage && page.nextCursor != null },
        recentGapOwnsBoundary = previous.recentGapOwnsBoundary && page.itemPage && page.nextCursor != null,
    )
}

/** A manually fetched gap must never advance the reader's older-history boundary. */
internal fun historyPaginationAfterGap(previous: ThreadHistoryPaginationState, page: ThreadHistoryPage,
    anchor: String?): ThreadHistoryPaginationState {
    val done = previous.recentGapTail in page.itemKeys || page.nextCursor == null
    val boundary = if (previous.recentGapOwnsBoundary) historyPaginationAfterPage(previous, page,
        page.turns.firstOrNull()?.objectValue?.get("id")?.stringValue, anchor, initialLoad = false) else previous
    return boundary.copy(recentGapCursor = if (done) null else page.nextCursor,
        recentGapTail = if (done) null else previous.recentGapTail,
        recentGapAnchor = if (done) null else anchor ?: previous.recentGapAnchor,
        recentGapOwnsBoundary = !done && previous.recentGapOwnsBoundary)
}
