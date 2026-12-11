package com.remodex.mobile.services

import org.junit.Assert.*
import org.junit.Test

class ComposerPredictionsTest {
    private val store = ComposerPredictions()

    @Test fun missedCompletionRequestsOnlyLatestAndDedupesLiveCompletion() {
        val check = store.beginCheck("a")
        val request = store.checked("a", check, "2")!!
        assertNull(store.completed("a", "2"))
        store.finish(request, "continue")
        assertEquals("continue", store.suggestions.value["a"]?.text)
        assertNull(store.checked("a", store.beginCheck("a"), "2"))
        store.dismiss("a", "2")
        assertNull(store.completed("a", "2"))
        assertTrue(store.suggestions.value.isEmpty())
    }

    @Test fun lateSnapshotOrNotificationCannotReplaceANewerTurn() {
        val old = store.completed("a", "old")!!
        val check = store.beginCheck("a")
        store.invalidate("a")
        val current = store.completed("a", "new")!!
        assertNull(store.checked("a", check, "old"))
        store.finish(old, "old")
        store.finish(current, "new")
        assertEquals("new", store.suggestions.value["a"]?.text)
    }

    @Test fun recheckHidesUnverifiedResultAndLeavesOtherConversationsAlone() {
        val a = store.completed("a", "1")!!
        store.finish(store.completed("b", "2")!!, "B")
        val check = store.beginCheck("a")
        store.finish(a, "A")
        assertEquals(setOf("b"), store.suggestions.value.keys)
        store.checked("a", check, "1")
        assertEquals(setOf("a", "b"), store.suggestions.value.keys)
        store.checked("a", store.beginCheck("a"), null)
        assertEquals(setOf("b"), store.suggestions.value.keys)
    }

    @Test fun typingWhilePredictionIsPendingKeepsLateResultCollapsedForManualReview() {
        val a = store.completed("a", "1")!!
        val b = store.completed("b", "1")!!
        store.typing("a")
        store.finish(a, "too late")
        store.finish(b, "B")
        assertEquals("too late", store.suggestions.value["a"]?.text)
        assertTrue(store.suggestions.value.getValue("a").collapsedByTyping)
        assertFalse(store.suggestions.value.getValue("b").collapsedByTyping)
        assertNull(store.completed("a", "1"))
    }

    @Test fun typingWhileCheckingHistoryCollapsesOnlyThatTurn() {
        val check = store.beginCheck("a")
        store.typing("a")
        store.finish(store.checked("a", check, "one")!!, "A")
        assertTrue(store.suggestions.value.getValue("a").collapsedByTyping)
        store.finish(store.completed("a", "two")!!, "B")
        assertFalse(store.suggestions.value.getValue("a").collapsedByTyping)
    }

    @Test fun oldCompletionAfterNewStartDoesNotTriggerSampling() {
        store.started("a", "new")
        assertNull(store.completed("a", "old"))
        assertNotNull(store.completed("a", "new"))
    }

    @Test fun reconnectReadsTheServerCacheEvenWhenTheHostStayedTheSame() {
        store.finish(store.completed("a", "1")!!, "old account")
        val unfinished = store.completed("b", "2")!!
        store.disconnected()
        assertTrue(store.suggestions.value.isEmpty())
        assertNotNull(store.checked("a", store.beginCheck("a"), "1"))
        assertNotNull(store.completed("b", "2"))
        store.finish(unfinished, "stale")
        assertTrue(store.suggestions.value.isEmpty())
    }

    @Test fun reopeningRetriesFailedReadButNotAnExplicitSkip() {
        store.fail(store.completed("a", "1")!!)
        val retry = store.checked("a", store.beginCheck("a"), "1")!!
        store.finish(retry, null)
        assertNull(store.checked("a", store.beginCheck("a"), "1"))
    }

    @Test fun sameTurnWithNewRevisionResamplesInsteadOfReusingStalePrediction() {
        val check1 = store.beginCheck("a")
        val firstReq = store.checked("a", check1, "step:6604", revision = "step:6678:message#40")!!
        assertEquals("step:6678:message#40", firstReq.revision)
        store.finish(firstReq, "打包好了吗？把安装包发出来我测试下")
        assertEquals("打包好了吗？把安装包发出来我测试下", store.suggestions.value["a"]?.text)

        // Recheck with identical revision reuses memory cache without sending a new request.
        assertNull(store.checked("a", store.beginCheck("a"), "step:6604", revision = "step:6678:message#40"))
        assertEquals("打包好了吗？把安装包发出来我测试下", store.suggestions.value["a"]?.text)

        // After background wake-up finishes under the exact same turnId, revision advances -> resamples cleanly.
        val secondReq = store.checked("a", store.beginCheck("a"), "step:6604", revision = "step:6685:message#46")!!
        assertEquals("step:6685:message#46", secondReq.revision)
        assertNull(store.suggestions.value["a"])
        store.finish(secondReq, "我安装实测一下无损音质")
        assertEquals("我安装实测一下无损音质", store.suggestions.value["a"]?.text)
    }

    @Test fun checkedWithRevisionUpgradesPriorRevisionlessLivePrediction() {
        val liveReq = store.completed("a", "step:6604")!!
        store.finish(liveReq, "旧的临时预测")
        val recheckReq = store.checked("a", store.beginCheck("a"), "step:6604", revision = "step:6685:message#46")!!
        assertEquals("step:6685:message#46", recheckReq.revision)
        store.finish(recheckReq, "新的最终预测")
        assertEquals("新的最终预测", store.suggestions.value["a"]?.text)
    }
}
