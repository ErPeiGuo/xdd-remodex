package com.remodex.mobile.ui.turn

import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.ThreadHistoryPaginationState
import com.remodex.mobile.core.model.hasConversationContent
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Reuse the committed older cursor, yielding between pages so live messages can stop the search. */
internal suspend fun loadInitialConversationContent(
    revision: Long,
    messages: () -> List<CodexMessage>,
    pagination: () -> ThreadHistoryPaginationState?,
    loadPage: suspend () -> Unit,
) {
    val visited = mutableSetOf<JSONValue>()
    while (visited.size < 2 && messages().asReversed().none { it.hasConversationContent() }) {
        val state = pagination() ?: return
        if (state.initialLoadRevision != revision) throw CancellationException("Conversation refresh superseded initial history search")
        if (!state.canLoadOlder) return
        if (!state.requiresHistoryReload) check(visited.add(requireNotNull(state.recentGapCursor ?: state.olderCursor))) { "Initial history repeated an older cursor after ${visited.size} pages" }
        else return // The explicit load action re-establishes the native cursor after eviction.
        loadPage()
        kotlinx.coroutines.yield()
    }
}

/** One gesture can traverse cached/invisible pages, stopping at real older content or server EOF. */
internal suspend fun loadOlderHistoryUntilVisibleProgress(
    beforeMessageId: String?,
    messages: () -> List<CodexMessage>,
    pagination: () -> ThreadHistoryPaginationState?,
    loadPage: suspend () -> Unit,
    timeoutMillis: Long = 45_000,
    minVisibleMessages: Int = 1,
) {
    val revision = pagination()?.initialLoadRevision
    val visited = mutableSetOf<JSONValue>()
    var pages = 0
    val targetVisible = minVisibleMessages.coerceAtLeast(1)
    val completed = withTimeoutOrNull(timeoutMillis) {
        while (pages < 4) {
            val state = pagination()
            if (state?.initialLoadRevision != revision) throw CancellationException("Older history load superseded by refresh")
            val rows = messages()
            val boundary = olderHistoryBoundary(rows, beforeMessageId)
            if (countOlderVisibleConversationMessages(rows, boundary) >= targetVisible && state?.recentGapCursor == null) break
            if (state?.canLoadOlder != true) break
            val cursor = state.recentGapCursor ?: state.olderCursor
            if (!state.requiresHistoryReload && (cursor == null || !visited.add(cursor))) throw IllegalStateException("History load completed without cursor progress stage=older-history-progress pages=$pages")
            loadPage()
            pages++
        }
        true
    }
    if (completed == null) throw TimeoutException("Older history timed out stage=older-history-progress pages=$pages timeoutMs=$timeoutMillis; successfully loaded cursors are retained")
}

internal fun olderHistoryBoundary(rows: List<CodexMessage>, beforeMessageId: String?): Int =
    beforeMessageId?.let { id ->
        rows.indexOfFirst { it.id == id }.takeIf { it >= 0 }
            ?: throw CancellationException("Older history viewport anchor was replaced")
    } ?: rows.size

internal fun countOlderVisibleConversationMessages(rows: List<CodexMessage>, boundary: Int): Int =
    olderVisibleConversationIndicesDesc(rows, boundary).size

private fun olderConversationIndex(rows: List<CodexMessage>, boundary: Int): Int? =
    olderVisibleConversationIndicesDesc(rows, boundary).firstOrNull()

private fun olderVisibleConversationIndicesDesc(rows: List<CodexMessage>, boundary: Int): List<Int> {
    if (boundary <= 0 || rows.isEmpty()) return emptyList()
    val cappedBoundary = boundary.coerceAtMost(rows.size)
    val laterAssistantTurns = mutableSetOf<String>()
    val indices = mutableListOf<Int>()
    for (index in rows.lastIndex downTo 0) {
        val row = rows[index]
        val assistantTurn = row.turnId?.takeIf {
            it.isNotBlank() && row.role == CodexMessageRole.assistant && row.kind == CodexMessageKind.chat
        }
        // Codex folds earlier assistant commentary into the same turn's work card,
        // whereas Antigravity keeps every assistant chat reply directly visible.
        val folded = assistantTurn != null && !row.threadId.startsWith("antigravity:") &&
            !laterAssistantTurns.add(assistantTurn) &&
            row.attachments.isEmpty() && row.structuredUserInputRequest == null && !row.text.contains("![")
        if (index < cappedBoundary && !folded && row.hasConversationContent()) indices += index
    }
    return indices
}

internal fun olderHistoryRevealStart(
    rows: List<CodexMessage>,
    boundary: Int,
    maxBatch: Int = 80,
): Int {
    val batchStart = (boundary - maxBatch.coerceAtLeast(1)).coerceAtLeast(0)
    return olderConversationIndex(rows, boundary)?.let { minOf(batchStart, it) } ?: batchStart
}

internal fun antigravityOlderHistoryRevealStart(
    rows: List<CodexMessage>,
    boundary: Int,
    targetVisibleMessages: Int = 6,
    maxRawMessages: Int = 180,
): Int {
    val cappedBoundary = boundary.coerceIn(0, rows.size)
    if (cappedBoundary == 0) return 0
    val minStart = (cappedBoundary - maxRawMessages.coerceAtLeast(1)).coerceAtLeast(0)
    val visibleIndices = olderVisibleConversationIndicesDesc(rows, cappedBoundary)
    if (visibleIndices.isEmpty()) return minStart
    val withinBudget = visibleIndices.filter { it >= minStart }
    val targetIndex = if (withinBudget.isNotEmpty()) {
        withinBudget[(targetVisibleMessages.coerceAtLeast(1) - 1).coerceAtMost(withinBudget.lastIndex)]
    } else {
        visibleIndices.first()
    }
    return alignAntigravityTurnStart(
        rows = rows,
        index = targetIndex,
        minStart = if (targetIndex < minStart) targetIndex else minStart,
    )
}

private fun alignAntigravityTurnStart(rows: List<CodexMessage>, index: Int, minStart: Int): Int {
    val turnId = rows[index].turnId?.takeIf { it.isNotBlank() } ?: return index
    var cursor = index
    while (cursor > minStart && rows[cursor - 1].turnId == turnId) {
        cursor--
    }
    return cursor
}
