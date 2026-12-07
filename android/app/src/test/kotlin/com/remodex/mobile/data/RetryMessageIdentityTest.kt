package com.remodex.mobile.data

import com.remodex.mobile.core.model.CodexImageAttachment
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageDeliveryState.*
import com.remodex.mobile.core.model.CodexMessageRole
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.*

class RetryMessageIdentityTest {
    private val image = CodexImageAttachment(id = "image", thumbnailBase64JPEG = "thumb",
        remotePath = "/tmp/upload.png", mimeType = "image/png")

    @Test fun failedSendRetryAndHistoryEchoKeepOneBubbleAndItsAttachments() = runTest {
        val store = MessageTimelineStore()
        val id = store.appendPendingUserMessage("thread", "see this", listOf(image), "request")
        val first = store.messagesByThread.value.getValue("thread").single()
        store.markUserMessageOutcome("thread", id, failed, null)
        assertEquals(failed, store.messagesByThread.value.getValue("thread").single().deliveryState)
        assertEquals(id, store.appendPendingUserMessage("thread", "see this", listOf(image), "request"))
        assertEquals(pending, store.messagesByThread.value.getValue("thread").single().deliveryState)
        store.markUserMessageOutcome("thread", id, confirmed, "turn")
        store.appendMirroredUser("thread", "turn", "see this", listOf(image), itemId = "server-item")
        store.mergeThreadHistory("thread", listOf(CodexMessage(threadId = "thread", role = CodexMessageRole.user,
            text = "see this", attachments = listOf(image), turnId = "turn", itemId = "server-item", createdAt = first.createdAt)))
        val final = store.messagesByThread.value.getValue("thread").single()
        assertEquals(id, final.id)
        assertEquals(first.createdAt, final.createdAt)
        assertEquals(first.orderIndex, final.orderIndex)
        assertEquals(listOf(image), final.attachments)
        assertEquals(confirmed, final.deliveryState)
    }

    @Test fun retryFailureRemainsOneFailedBubbleAndAnotherIdenticalSendIsNotRemoved() = runTest {
        val store = MessageTimelineStore()
        val first = store.appendPendingUserMessage("thread", "continue", localMessageId = "a")
        store.markUserMessageOutcome("thread", first, failed, null)
        store.appendPendingUserMessage("thread", "continue", localMessageId = "a")
        store.markUserMessageOutcome("thread", first, failed, null)
        val second = store.appendPendingUserMessage("thread", "continue", localMessageId = "b")
        store.markUserMessageOutcome("thread", second, confirmed, "turn-b")
        assertEquals(listOf(first, second), store.messagesByThread.value.getValue("thread").map { it.id })
        assertEquals(listOf(failed, confirmed), store.messagesByThread.value.getValue("thread").map { it.deliveryState })
    }

    @Test fun echoBeforeRpcFailureNeverRegressesDeliveryAndRetryKeepsConfirmation() = runTest {
        val store = MessageTimelineStore()
        val id = store.appendPendingUserMessage("thread", "hello", localMessageId = "request")
        store.appendMirroredUser("thread", "turn", "hello", itemId = "item")
        store.markUserMessageOutcome("thread", id, failed, null)
        store.markUserMessageOutcome("thread", id, pending, null)
        assertEquals(id, store.appendPendingUserMessage("thread", "hello", localMessageId = "request"))
        assertTrue(store.isUserMessageConfirmed("thread", id))
        assertEquals("turn", store.messagesByThread.value.getValue("thread").single().turnId)
    }

    @Test fun failedIdentitySurvivesPersistenceAndIsScopedToItsThread() = runTest {
        val store = MessageTimelineStore()
        store.appendPendingUserMessage("a", "hello", localMessageId = "request")
        store.markUserMessageOutcome("a", "request", failed, null)
        val snapshot = Json.encodeToString(store.messagesByThread.value)
        val restored = MessageTimelineStore(Json.decodeFromString<Map<String, List<CodexMessage>>>(snapshot))
        restored.appendPendingUserMessage("a", "hello", localMessageId = "request")
        restored.appendPendingUserMessage("b", "other", localMessageId = "request")
        restored.markUserMessageOutcome("a", "request", confirmed, "turn")
        assertEquals(1, restored.messagesByThread.value.getValue("a").size)
        assertEquals(pending, restored.messagesByThread.value.getValue("b").single().deliveryState)
        assertFalse(restored.isUserMessageConfirmed("b", "request"))
    }

    @Test fun movingRetryIntoDurableQueueOnlyRetiresTheExactFailedBubble() = runTest {
        val store = MessageTimelineStore()
        for (id in listOf("retry", "other", "accepted")) {
            store.appendPendingUserMessage("thread", "same", localMessageId = id)
            store.markUserMessageOutcome("thread", id, if (id == "accepted") confirmed else failed,
                if (id == "accepted") "turn" else null)
        }
        store.discardFailedUserMessage("thread", "retry")
        store.discardFailedUserMessage("thread", "accepted")
        assertEquals(listOf("other", "accepted"), store.messagesByThread.value.getValue("thread").map { it.id })
    }

    @Test fun reusingAnIdentityWithChangedTextIsRejectedWithoutDeletingOriginal() = runTest {
        val store = MessageTimelineStore()
        store.appendPendingUserMessage("thread", "original", localMessageId = "request")
        store.markUserMessageOutcome("thread", "request", failed, null)
        assertFailsWith<IllegalArgumentException> {
            store.appendPendingUserMessage("thread", "edited", localMessageId = "request")
        }
        assertEquals("original", store.messagesByThread.value.getValue("thread").single().text)
        assertEquals(failed, store.messagesByThread.value.getValue("thread").single().deliveryState)
    }
}
