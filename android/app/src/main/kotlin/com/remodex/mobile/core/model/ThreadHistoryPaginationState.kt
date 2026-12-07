package com.remodex.mobile.core.model

data class ThreadHistoryPaginationState(
    val olderCursor: JSONValue? = null,
    val exhaustedOlderCursor: JSONValue? = null,
    val hasAuthoritativeLocalHistoryStart: Boolean = false,
    val initialTurnsLoaded: Boolean = false,
    val initialLoadRevision: Long = 0,
    val loadedActivityRevision: String? = null,

    val olderPageAnchorTurnId: String? = null,
    val usesItemPagination: Boolean = false,
    val olderPageAnchorMessageId: String? = null,
    val waitingForFirstMessage: Boolean = false,
    val lastPageItemKeys: Set<Pair<String, String>> = emptySet(),
    val recentGapCursor: JSONValue? = null,
    val recentGapTail: Pair<String, String>? = null,
    val recentGapAnchor: String? = null,
    val recentGapOwnsBoundary: Boolean = false,
    val requiresHistoryReload: Boolean = false,
) {
    val canLoadOlder: Boolean
        get() = requiresHistoryReload || recentGapCursor != null || (olderCursor != null && olderCursor != JSONValue.Null && !hasAuthoritativeLocalHistoryStart)
}
