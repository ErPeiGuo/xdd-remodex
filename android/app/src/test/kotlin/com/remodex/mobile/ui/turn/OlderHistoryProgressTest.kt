package com.remodex.mobile.ui.turn

import com.remodex.mobile.core.model.*
import com.remodex.mobile.data.HistoryMessageMerge
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeoutException
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

class OlderHistoryProgressTest {
    @Test fun openingToolHeavyTurnFindsAndDisplaysConversationWithoutAGesture() = runTest {
        fun activity(i: Int) = row(i).copy(role = CodexMessageRole.system,
            kind = if (i % 2 == 0) CodexMessageKind.commandExecution else CodexMessageKind.thinking)
        var rows = (31..60).map(::activity)
        var page = state("30")
        val cursors = mutableListOf<Int>()
        loadInitialConversationContent(1, { rows }, { page }) {
            val last = page.olderCursor!!.stringValue!!.toInt()
            cursors += last
            if (last == 0) {
                rows = listOf(row(0)) + rows
                page = state("earlier-turn")
            } else {
                rows = (last - 29..last).map(::activity) + rows
                page = state((last - 30).toString())
            }
        }
        assertEquals(listOf(30, 0), cursors)
        assertEquals("earlier-turn", page.olderCursor?.stringValue)
        assertEquals("row-0", rows[timelineWindowStartIndex(rows, null, 48, true)].id)
        assertEquals("row-0", rows[timelineWindowStartIndex(rows, "row-31", 48, false)].id)
        loadInitialConversationContent(1, { rows }, { page }) { fail("cached conversation should open immediately") }
    }

    @Test fun openingWithoutDialoguePreservesRpcFailureAndHonorsRefreshAndEof() = runTest {
        val cause = IOException("original RPC failure")
        var page = state("next")
        assertSame(cause, assertFailsWith<IOException> {
            loadInitialConversationContent(1, { emptyList() }, { page }) { throw cause }
        })
        var calls = 0
        assertFailsWith<CancellationException> {
            loadInitialConversationContent(1, { emptyList() }, { page }) {
                calls++
                page = page.copy(initialLoadRevision = 2)
            }
        }
        assertEquals(1, calls)
        loadInitialConversationContent(1, { emptyList() }, { state(null) }) { fail("end of history") }
        assertFailsWith<IllegalStateException> {
            loadInitialConversationContent(1, { emptyList() }, { state("repeated") }) { }
        }
    }
    @Test fun automaticOpeningStopsWithCursorAvailableInsteadOfScanningAllHistory() = runTest {
        var page = state("0")
        var calls = 0
        loadInitialConversationContent(1, { emptyList() }, { page }) {
            page = state((++calls).toString())
        }
        assertEquals(2, calls)
        assertTrue(page.canLoadOlder)
        assertEquals("2", page.olderCursor?.stringValue)
    }

    @Test fun oneGestureHasABoundedPageBudgetAndNextGestureCanContinue() = runTest {
        var page = state("0")
        var calls = 0
        val load: suspend () -> Unit = { page = state((++calls).toString()) }
        loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { page }, load)
        assertEquals(4, calls)
        assertEquals("4", page.olderCursor?.stringValue)
        loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { page }, load)
        assertEquals(8, calls)
        assertTrue(page.canLoadOlder)
    }

    private fun row(i: Int) = CodexMessage(id = "row-$i", threadId = "thread", role = CodexMessageRole.user,
        text = "$i", itemId = "item-$i", turnId = "turn", createdAt = Instant.EPOCH)
    private fun state(cursor: String?) = ThreadHistoryPaginationState(olderCursor = cursor?.let(JSONValue::Str), initialTurnsLoaded = true, initialLoadRevision = 1, usesItemPagination = true)

    @Test fun oneGestureTraversesAlreadyCachedPagesAndRevealsTheFirstNewPrefix() = runTest {
        var rows = (10..39).map(::row)
        var page = state("repeat-30")
        val requested = mutableListOf<String>()
        loadOlderHistoryUntilVisibleProgress(rows.first().id, { rows }, { page }, {
            val cursor = page.olderCursor!!.stringValue!!
            requested += cursor
            val (range, next) = when (cursor) {
                "repeat-30" -> (30..39) to "repeat-20"
                "repeat-20" -> (20..29) to "repeat-10"
                "repeat-10" -> (10..19) to "new-0"
                "new-0" -> (0..9) to "still-older"
                else -> error("Unnecessary extra request")
            }
            rows = HistoryMessageMerge.mergeItemPage(rows, range.map(::row), older = true, beforeMessageId = rows.first().id)
            page = state(next)
        })
        assertEquals(listOf("repeat-30", "repeat-20", "repeat-10", "new-0"), requested)
        assertEquals((0..39).map { "row-$it" }, rows.map { it.id })
        assertEquals(JSONValue.Str("still-older"), page.olderCursor)
    }

    @Test fun invisiblePagesContinueUntilVisibleOlderContentOrAuthoritativeEnd() = runTest {
        var rows = listOf(row(10))
        var page = state("thinking")
        var calls = 0
        loadOlderHistoryUntilVisibleProgress("row-10", { rows }, { page }, {
            calls++
            if (calls == 1) {
                rows = listOf(row(9).copy(role = CodexMessageRole.system, kind = CodexMessageKind.thinking)) + rows
                page = state("end")
            } else page = state(null)
        })
        assertEquals(2, calls)
        assertFalse(page.canLoadOlder)
    }

    @Test fun onePullTraversesCachedAndRemoteToolRowsAndFoldedAssistantCommentary() = runTest {
        val final = row(300).copy(role = CodexMessageRole.assistant, text = "final response")
        val cachedTools = (201..299).map { row(it).copy(role = CodexMessageRole.system, kind = CodexMessageKind.commandExecution) }
        var rows = cachedTools + final
        var page = state("tools")
        val requests = mutableListOf<String>()
        loadOlderHistoryUntilVisibleProgress(final.id, { rows }, { page }, {
            when (page.olderCursor!!.stringValue!!.also(requests::add)) {
                "tools" -> {
                    rows = (101..200).map { row(it).copy(role = CodexMessageRole.system, kind = CodexMessageKind.fileChange) } + rows
                    page = state("commentary")
                }
                "commentary" -> {
                    rows = listOf(row(100).copy(role = CodexMessageRole.assistant, text = "running commands")) + rows
                    page = state("dialogue")
                }
                "dialogue" -> {
                    rows = listOf(row(99)) + rows
                    page = state("still-older")
                }
                else -> fail("Pulled farther than the first older conversation row")
            }
        })
        assertEquals(listOf("tools", "commentary", "dialogue"), requests)
        assertEquals("row-99", rows[olderHistoryRevealStart(rows, olderHistoryBoundary(rows, final.id))].id)
        assertEquals("still-older", page.olderCursor?.stringValue)
    }

    @Test fun failedPagePreservesOriginalCauseAndCommittedCursorWithoutAutomaticRetry() = runTest {
        val cause = IOException("connection reset")
        val failure = IOException("older page failed", cause).apply { addSuppressed(IOException("cleanup failed")) }
        var page = state("duplicate")
        var calls = 0
        val actual = assertFailsWith<IOException> {
            loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { page }, {
                if (++calls == 1) page = state("failing-page") else throw failure
            })
        }
        val chain = generateSequence(actual as Throwable?) { it.cause }.toList()
        assertTrue(chain.any { it === failure })
        assertTrue(chain.any { it === cause })
        assertEquals("cleanup failed", failure.suppressed.single().message)
        assertEquals(JSONValue.Str("failing-page"), page.olderCursor)
        assertEquals(2, calls)
    }

    @Test fun progressDeadlineRetainsCursorAndCancelsOutstandingRequest() = runTest {
        var page = state("duplicate")
        var calls = 0
        var requestReleased = false
        val failure = assertFailsWith<TimeoutException> {
            loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { page }, {
                if (++calls == 1) page = state("next")
                else try { delay(10_000) } finally { requestReleased = true }
            }, timeoutMillis = 100)
        }
        assertEquals(JSONValue.Str("next"), page.olderCursor)
        assertTrue(requestReleased)
        assertTrue(failure.message!!.contains("stage=older-history-progress pages=1"))
    }

    @Test fun repeatedCursorFailsInsteadOfSpinningOrPretendingContentWasLoaded() = runTest {
        var calls = 0
        val failure = assertFailsWith<IllegalStateException> {
            loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { state("same") }, { calls++ })
        }
        assertEquals(1, calls)
        assertTrue(failure.message!!.contains("stage=older-history-progress"))
    }

    @Test fun callerCancellationAndRefreshSupersessionStopFurtherPages() = runTest {
        var page = state("next")
        var calls = 0
        assertFailsWith<CancellationException> {
            loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { page }, {
                calls++
                page = page.copy(initialLoadRevision = 2)
            })
        }
        assertEquals(1, calls)
        assertFailsWith<CancellationException> {
            loadOlderHistoryUntilVisibleProgress("row-10", { listOf(row(10)) }, { page }, { throw CancellationException("left thread") })
        }
    }

    @Test fun antigravityEarlierAssistantReplyInSameTurnCountsAsVisibleProgress() = runTest {
        val agyThread = "antigravity:desktop:t1"
        val tail = CodexMessage(
            id = "a-tail", threadId = agyThread, role = CodexMessageRole.assistant,
            text = "尾句确认", itemId = "item-tail", turnId = "turn-1", createdAt = Instant.EPOCH,
        )
        val earlier = CodexMessage(
            id = "a-earlier", threadId = agyThread, role = CodexMessageRole.assistant,
            text = "完整主回复", itemId = "item-earlier", turnId = "turn-1", createdAt = Instant.EPOCH,
        )
        var rows = listOf(tail)
        var page = state("p1")
        var calls = 0
        loadOlderHistoryUntilVisibleProgress("a-tail", { rows }, { page }, {
            calls++
            rows = listOf(earlier) + rows
            page = state("p2")
        })
        // Should stop immediately after receiving the earlier visible AGY assistant reply.
        assertEquals(1, calls)
    }

    @Test fun antigravityOlderRevealAlignsToTurnStartAcrossFoldedSystemWork() {
        val threadId = "antigravity:desktop:heavy"
        val rows = buildList {
            for (turn in 1..4) {
                val turnId = "$threadId:turn:$turn"
                add(
                    CodexMessage(
                        id = "$turnId-user",
                        threadId = threadId,
                        role = CodexMessageRole.user,
                        kind = CodexMessageKind.chat,
                        text = "问题 $turn",
                        createdAt = Instant.EPOCH.plusSeconds(turn * 100L),
                        turnId = turnId,
                    ),
                )
                for (step in 1..35) {
                    add(
                        CodexMessage(
                            id = "$turnId-sys-$step",
                            threadId = threadId,
                            role = CodexMessageRole.system,
                            kind = CodexMessageKind.commandExecution,
                            text = "step $step",
                            createdAt = Instant.EPOCH.plusSeconds(turn * 100L + step),
                            turnId = turnId,
                        ),
                    )
                }
                add(
                    CodexMessage(
                        id = "$turnId-assistant",
                        threadId = threadId,
                        role = CodexMessageRole.assistant,
                        kind = CodexMessageKind.chat,
                        text = "回答 $turn",
                        createdAt = Instant.EPOCH.plusSeconds(turn * 100L + 50),
                        turnId = turnId,
                    ),
                )
            }
        }
        val boundary = rows.indexOfFirst { it.id == "$threadId:turn:4-user" }
        val start = antigravityOlderHistoryRevealStart(rows, boundary)
        // 3 turns = 6 visible dialogue messages spanning 111 raw rows (< maxRawMessages=180), aligned to turn 1 start.
        assertEquals(0, start)
        assertEquals("$threadId:turn:1-user", rows[start].id)
        assertEquals(6, countOlderVisibleConversationMessages(rows.subList(start, boundary), boundary - start))
    }

    @Test fun antigravityRemoteProgressContinuesAcrossPagesUntilFourVisibleMessages() = runTest {
        val threadId = "antigravity:desktop:paged"
        fun turnRows(turn: Int): List<CodexMessage> {
            val turnId = "$threadId:turn:$turn"
            return buildList {
                add(
                    CodexMessage(
                        id = "$turnId-user",
                        threadId = threadId,
                        role = CodexMessageRole.user,
                        kind = CodexMessageKind.chat,
                        text = "Q$turn",
                        createdAt = Instant.EPOCH,
                        turnId = turnId,
                    ),
                )
                repeat(40) { idx ->
                    add(
                        CodexMessage(
                            id = "$turnId-tool-$idx",
                            threadId = threadId,
                            role = CodexMessageRole.system,
                            kind = CodexMessageKind.commandExecution,
                            text = "cmd $idx",
                            createdAt = Instant.EPOCH,
                            turnId = turnId,
                        ),
                    )
                }
                add(
                    CodexMessage(
                        id = "$turnId-assistant",
                        threadId = threadId,
                        role = CodexMessageRole.assistant,
                        kind = CodexMessageKind.chat,
                        text = "A$turn",
                        createdAt = Instant.EPOCH,
                        turnId = turnId,
                    ),
                )
            }
        }

        val currentAnchor = CodexMessage(
            id = "anchor-turn4-user",
            threadId = threadId,
            role = CodexMessageRole.user,
            kind = CodexMessageKind.chat,
            text = "latest",
            createdAt = Instant.EPOCH,
            turnId = "$threadId:turn:4",
        )
        var rows = listOf(currentAnchor)
        var pagination = state("c1")
        var fetches = 0

        loadOlderHistoryUntilVisibleProgress(
            beforeMessageId = currentAnchor.id,
            messages = { rows },
            pagination = { pagination },
            minVisibleMessages = 4,
            loadPage = {
                fetches++
                when (fetches) {
                    1 -> {
                        rows = turnRows(3) + rows
                        pagination = state("c2")
                    }
                    2 -> {
                        rows = turnRows(2) + rows
                        pagination = state(null)
                    }
                }
            },
        )

        assertEquals(2, fetches)
        val boundary = olderHistoryBoundary(rows, currentAnchor.id)
        assertEquals(4, countOlderVisibleConversationMessages(rows, boundary))
    }
}
