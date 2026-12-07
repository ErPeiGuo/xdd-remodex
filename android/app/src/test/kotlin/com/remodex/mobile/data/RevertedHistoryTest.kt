package com.remodex.mobile.data

import com.remodex.mobile.core.model.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import kotlin.test.*

class RevertedHistoryTest {
    private fun row(id: String, turn: String, thread: String = "thread") = CodexMessage(
        id = id, threadId = thread, turnId = turn, itemId = id, role = CodexMessageRole.user,
        text = id, createdAt = java.time.Instant.EPOCH, deliveryState = CodexMessageDeliveryState.confirmed)

    @Test fun nativeRevertReplacesOldRowsAndPreservesNewLiveAndOtherThreads() = runTest {
        val old = listOf(row("retained", "first"), row("removed", "second"))
        val store = MessageTimelineStore(mapOf("thread" to old, "other" to listOf(row("other", "other-turn", "other"))))
        val snapshot = old.map { it.id }.toSet()
        store.appendAssistantDelta("thread", "replacement", "new-live", "streaming answer")
        store.replaceRevertedHistory("thread", listOf(old.first()), snapshot)
        val rows = store.messagesByThread.value.getValue("thread")
        assertEquals(setOf("retained", "streaming answer"), rows.map { it.text }.toSet())
        assertEquals("other", store.messagesByThread.value.getValue("other").single().text)
    }

    @Test fun revertingOnlyTurnAllowsEmptyHistoryAndDoesNotResurrectDeletedRows() = runTest {
        val store = MessageTimelineStore(mapOf("thread" to listOf(row("removed", "first"))))
        store.replaceRevertedHistory("thread", emptyList(), setOf("removed"))
        assertTrue(store.messagesByThread.value.getValue("thread").isEmpty())
        store.mergeThreadHistory("thread", listOf(row("replacement", "new-turn")))
        assertEquals(listOf("replacement"), store.messagesByThread.value.getValue("thread").map { it.text })
    }

    @Test fun supersededHistoryCannotRemoveNewerRowsAndAcknowledgementOnlyRemovesTargetTurn() = runTest {
        val rows = listOf(row("retained", "first"),row("removed", "second"),row("replacement", "third"))
        val store = MessageTimelineStore(mapOf("thread" to rows))
        val cancellation = CancellationException("superseded")
        assertSame(cancellation, assertFailsWith<CancellationException> {
            store.replaceRevertedHistory("thread", emptyList(), rows.map { it.id }.toSet()) { throw cancellation }
        })
        assertEquals(3, store.messagesByThread.value.getValue("thread").size)
        store.removeTurnMessages("thread", "second")
        assertEquals(listOf("retained", "replacement"), store.messagesByThread.value.getValue("thread").map { it.text })
    }
    @Test fun lateOldStreamAndReplayCannotResurrectExplicitlyRevertedTurn() = runTest {
        val store = MessageTimelineStore(mapOf("thread" to listOf(row("old", "removed"))))
        store.markTurnRemoved("thread", "removed")
        store.appendAssistantDelta("thread", "removed", "late-item", "late response")
        store.mergeThreadHistory("thread", listOf(row("replay", "removed")))
        assertTrue(store.messagesByThread.value.getValue("thread").isEmpty())
        store.appendAssistantDelta("thread", "new", "new-item", "new response")
        assertEquals(listOf("new response"), store.messagesByThread.value.getValue("thread").map { it.text })
    }

}
