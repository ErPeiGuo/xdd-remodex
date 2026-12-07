package com.remodex.mobile.data

import com.remodex.mobile.core.model.*
import java.time.Instant
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class HistoryMemoryPolicyTest {
    private fun row(i: Int, thread: String = "t") = CodexMessage(id = "$thread-$i", threadId = thread,
        role = CodexMessageRole.user, text = "message $i", createdAt = Instant.EPOCH,
        itemId = "item-$i", turnId = "turn-$i")

    @Test fun completedHistoryIsBoundedAcrossRepeatedThreadSwitches() = runTest {
        val store = MessageTimelineStore()
        repeat(30) { n ->
            val id = "t$n"
            store.retainHistoryWindow(id, false)
            store.mergeThreadHistory(id, (0..299).map { row(it, id) })
        }
        store.retainHistoryWindow("t29", false)
        val map = store.messagesByThread.value
        assertTrue(map.size <= 7)
        assertEquals(300, map.getValue("t29").size)
        assertTrue(map.filterKeys { it != "t29" }.values.all { it.size <= 48 })
    }

    @Test fun activeBudgetEvictsOldHistoryButNeverUnsentFailedOrStreamingRows() = runTest {
        val pending = row(0).copy(deliveryState = CodexMessageDeliveryState.pending)
        val failed = row(1).copy(deliveryState = CodexMessageDeliveryState.failed)
        val stream = row(2).copy(role = CodexMessageRole.assistant, isStreaming = true)
        val trimmed = mutableSetOf<String>()
        val store = MessageTimelineStore(mapOf("t" to (listOf(pending, failed, stream) + (3..999).map { row(it) })), {}, { trimmed.addAll(it) })
        store.retainHistoryWindow("t", false)
        val kept = store.messagesByThread.value.getValue("t")
        assertEquals(51, kept.size)
        assertEquals(listOf(pending, failed, stream), kept.take(3))
        assertEquals((952..999).map { "t-$it" }, kept.drop(3).map { it.id })
        assertEquals(setOf("t"), trimmed)
        store.appendAssistantDelta("t", stream.turnId, stream.itemId, " live")
        assertTrue(store.messagesByThread.value.getValue("t").first { it.id == stream.id }.text.endsWith(" live"))
    }

    @Test fun readingWindowIsPinnedAcrossLiveEventsThenReclaimedOnReturnToLatest() = runTest {
        val rows = (0..999).map { row(it) }
        val store = MessageTimelineStore(mapOf("t" to rows))
        store.retainHistoryWindow("t", true)
        store.appendAssistantDelta("t", "live-turn", "live-item", "new message")
        assertEquals(rows.map { it.id }, store.messagesByThread.value.getValue("t").take(1000).map { it.id })
        assertTrue(store.trimmedHistoryThreads.isEmpty())
        store.retainHistoryWindow("t", false)
        assertTrue(store.messagesByThread.value.getValue("t").size <= 49)
        assertTrue("t" in store.trimmedHistoryThreads)
        assertEquals("new message", store.messagesByThread.value.getValue("t").last().text)
    }

    @Test fun leavingReaderReleasesOldRowsWithoutTouchingOtherThreadWork() = runTest {
        val failed = row(0, "failed").copy(deliveryState = CodexMessageDeliveryState.failed)
        val store = MessageTimelineStore(mapOf("t" to (0..999).map { row(it) }, "failed" to listOf(failed)))
        store.retainHistoryWindow("t", true)
        store.retainHistoryWindow("other", false)
        assertEquals(48, store.messagesByThread.value.getValue("t").size)
        assertEquals(listOf(failed), store.messagesByThread.value.getValue("failed"))
    }

    @Test fun payloadBudgetIncludesInlineImagesAndDoesNotSliceAnyMessage() {
        val image = row(2).copy(attachments = listOf(CodexImageAttachment(thumbnailBase64JPEG = "x".repeat(300_000))))
        val rows = listOf(row(0), row(1), image)
        assertEquals(listOf(image), HistoryMemoryPolicy.tail(rows))
        assertEquals(300_000, HistoryMemoryPolicy.tail(rows).single().attachments.single().thumbnailBase64JPEG.length)
        val pending = row(0).copy(deliveryState = CodexMessageDeliveryState.pending)
        assertEquals(listOf(pending, image), HistoryMemoryPolicy.tail(listOf(pending, image)))
    }

    @Test fun oldScreenCleanupCannotReleaseANewerReadersWindow() = runTest {
        val store = MessageTimelineStore(mapOf("t" to (0..999).map { row(it) }))
        store.retainHistoryWindow("t", true, "old-screen")
        store.retainHistoryWindow("t", true, "new-screen")
        store.releaseHistoryWindow("t", "old-screen")
        assertEquals(1000, store.messagesByThread.value.getValue("t").size)
        store.releaseHistoryWindow("t", "new-screen")
        assertEquals(48, store.messagesByThread.value.getValue("t").size)
    }
}
