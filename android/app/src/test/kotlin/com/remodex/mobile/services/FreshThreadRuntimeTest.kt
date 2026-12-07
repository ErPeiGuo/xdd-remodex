package com.remodex.mobile.services

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class FreshThreadRuntimeTest {
    @Test fun acknowledgedFreshThreadCanSetEffortWithoutReadingNonexistentRollout() = runTest {
        val service = service()
        val calls = mutableListOf<String>()
        service.testRpcRequestHandler = { method, params ->
            calls += method
            if (method == "thread/start") {
                RPCMessage.success(null, JSONValue.Obj(mapOf(
                    "thread" to JSONValue.Obj(mapOf("id" to JSONValue.Str("new"))),
                    "model" to JSONValue.Str("fixture"), "reasoningEffort" to JSONValue.Str("medium"),
                    "serviceTier" to JSONValue.Null,
                )))
            } else {
            assertEquals("thread/settings/update", method)
            assertEquals("new", params?.objectValue?.get("threadId")?.stringValue)
            assertEquals("high", params?.objectValue?.get("effort")?.stringValue)
            RPCMessage.success(null, JSONValue.Obj(mapOf("runtimeSettings" to JSONValue.Obj(mapOf(
                "epoch" to JSONValue.Str("bridge"), "revision" to JSONValue.NumLong(1), "updatedAt" to JSONValue.NumLong(1),
                "model" to JSONValue.Str("fixture"), "reasoningEffort" to JSONValue.Str("high"), "serviceTier" to JSONValue.Str("priority"),
            )))))
            }
        }
        val created = service.createThreadInternal("fixture", null, null)
        assertEquals("new", created.id)
        assertTrue(service.resumedThreadIds.contains(created.id))
        service.setSelectedReasoningEffortForRepository("high")
        assertEquals(listOf("thread/start", "thread/settings/update"), calls)
        assertEquals("high", service.selectedReasoningEffortForThread("new"))
        assertTrue(service.threadRuntimeSelection.fastTier("new"))
        assertEquals("new", service.ensureThreadResumedInternal("new", force = true)?.id)
        assertTrue(service.catchUpThreadAfterSelectionOrReconnect("new"))
        assertEquals(2, calls.size)
    }

    @Test fun oldOrReconnectedThreadsStillReportRealMissingHistory() = runTest {
        for (reconnected in listOf(false, true)) {
            val service = service()
            if (reconnected) service.threadRuntimeSelection.noteCreated("new", service.connectionGeneration - 1)
            val failure = CodexServiceError.RpcFailure(RPCError(-32600, "no rollout found for thread id new"))
            var reads = 0
            service.testRpcRequestHandler = { method, _ ->
                reads++
                assertEquals("thread/resume", method)
                throw failure
            }
            assertSame(failure, assertFails { service.ensureThreadResumedInternal("new", force = true) })
            assertEquals(1, reads)
        }
    }

    @Test fun freshStatusEndsOnMaterializationAndNeverSurvivesDeviceReset() {
        val state = ThreadRuntimeSelection(ThreadModelSelection(null, null))
        state.noteCreated("a", 3)
        assertTrue(state.awaitingFirstTurn("a", 3))
        assertFalse(state.awaitingFirstTurn("b", 3))
        assertFalse(state.awaitingFirstTurn("a", 4))
        state.noteMaterialized("a")
        assertFalse(state.awaitingFirstTurn("a", 3))
        state.noteCreated("a", 3)
        state.reset(ThreadModelSelection(null, null))
        assertFalse(state.awaitingFirstTurn("a", 3))
    }

    private fun service(): CodexService {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val service = type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, CodexService::class.java) as CodexService
        service.sessionReady = true
        service.supportsSettingsSync = true
        service.setReplayTestField("threadRuntimeSelection", ThreadRuntimeSelection(ThreadModelSelection("fixture", "medium")))
        service.setReplayTestField("runtimeWriteMutex", Mutex())
        service.setReplayTestField("_activeThreadId", MutableStateFlow<String?>("new"))
        service.setReplayTestField("_threads", MutableStateFlow(listOf(CodexThread("new", model = "fixture"))))
        service.setReplayTestField("_availableModels", MutableStateFlow(emptyList<CodexModelOption>()))
        service.setReplayTestField("_selectedModelId", MutableStateFlow<String?>("fixture"))
        service.setReplayTestField("_selectedReasoningEffort", MutableStateFlow<String?>("medium"))
        service.setReplayTestField("_selectedServiceTier", MutableStateFlow<CodexServiceTier?>(null))
        service.setReplayTestField("_selectedAccessMode", MutableStateFlow(CodexAccessMode.onRequest))
        service.setReplayTestField("executionStates", MutableStateFlow(emptyMap<String, ThreadExecutionState>()))
        service.setReplayTestField("resumedThreadIds", mutableSetOf<String>())
        return service
    }
}
