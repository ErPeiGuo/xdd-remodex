package com.remodex.mobile.services

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.CodexThreadSyncState
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.RPCError
import com.remodex.mobile.core.model.RPCMessage
import com.remodex.mobile.data.MessageTimelineStore
import com.remodex.mobile.data.ThreadHostAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ThreadHostActionTest {
    private val calls = mutableListOf<String>()
    private val service = run {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val instance = type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, CodexService::class.java) as CodexService
        instance.apply {
            sessionReady = true
            setReplayTestField("_currentTrustedMacDeviceId", MutableStateFlow("host"))
            setReplayTestField("_threads", MutableStateFlow(listOf(CodexThread("target"), CodexThread("other"))))
            setReplayTestField("_runningTurnIdByThread", MutableStateFlow(emptyMap<String, String>()))
            setReplayTestField("_protectedRunningFallbackThreadIds", MutableStateFlow(emptySet<String>()))
            setReplayTestField("messageTimelineStore", MessageTimelineStore())
            testRpcRequestHandler = { method, params ->
                calls.add(method)
                val fields = params?.objectValue
                assertEquals("target", fields?.get("threadId")?.stringValue)
                if (method == "thread/read") {
                    assertEquals(false, fields?.get("includeTurns")?.boolValue)
                    metadata()
                } else {
                    assertEquals(setOf("threadId"), fields?.keys)
                    RPCMessage(result = JSONValue.Obj(emptyMap()))
                }
            }
        }
    }

    private fun metadata(id: String = "target", status: String = "notLoaded") =
        RPCMessage(result = JSONValue.Obj(mapOf("thread" to JSONValue.Obj(mapOf(
            "id" to JSONValue.Str(id),
            "status" to JSONValue.Obj(mapOf("type" to JSONValue.Str(status))),
        )))))

    private suspend fun delete() = service.requestThreadAction("target", "host", ThreadHostAction.Delete, 0L)

    @Test fun archiveOnlyTargetsSelectedThread() = runTest {
        service.requestThreadAction("target", "host", ThreadHostAction.Archive, 0L)
        assertEquals(listOf("thread/archive"), calls)
    }

    @Test fun deleteLiveOrArchivedReadsMetadataAndDeletesOnlyOnce() = runTest {
        for (state in CodexThreadSyncState.entries) {
            calls.clear()
            service._threads.value = listOf(CodexThread("target", syncState = state))
            delete()
            assertEquals(listOf("thread/read", "thread/delete"), calls)
        }
    }

    @Test fun localTurnFallbackAndPendingSendBlockDeletionBeforeReading() = runTest {
        service._runningTurnIdByThread.value = mapOf("target" to "turn")
        assertFailsWith<ThreadBusyException> { delete() }
        service._runningTurnIdByThread.value = emptyMap()
        service._protectedRunningFallbackThreadIds.value = setOf("target")
        assertFailsWith<ThreadBusyException> { delete() }
        service._protectedRunningFallbackThreadIds.value = emptySet()
        service.messageTimelineStore.appendPendingUserMessage("target", "pending")
        assertFailsWith<ThreadBusyException> { delete() }
        assertEquals(emptyList(), calls)
    }

    @Test fun activeUnknownOrMismatchedReadCannotDelete() = runTest {
        service.testRpcRequestHandler = { method, _ -> calls.add(method); metadata(status = "active") }
        assertFailsWith<ThreadBusyException> { delete() }
        service.testRpcRequestHandler = { method, _ -> calls.add(method); metadata(status = "unknown") }
        assertFailsWith<CodexServiceError.InvalidResponse> { delete() }
        service.testRpcRequestHandler = { method, _ -> calls.add(method); metadata(id = "other") }
        assertFailsWith<CodexServiceError.InvalidResponse> { delete() }
        assertEquals(List(3) { "thread/read" }, calls)
    }

    @Test fun recheckTurnAndConnectionAfterRead() = runTest {
        service.testRpcRequestHandler = { method, _ ->
            calls.add(method)
            service._runningTurnIdByThread.value = mapOf("target" to "new-turn")
            metadata()
        }
        assertFailsWith<ThreadBusyException> { delete() }
        service._runningTurnIdByThread.value = emptyMap()
        service.testRpcRequestHandler = { method, _ -> calls.add(method); service.connectionGeneration++; metadata() }
        assertFailsWith<CodexServiceError.Disconnected> { delete() }
        assertEquals(listOf("thread/read", "thread/read"), calls)
    }

    @Test fun staleDeviceAndNonCodexTargetsNeverSend() = runTest {
        assertFailsWith<CodexServiceError.Disconnected> {
            service.requestThreadAction("target", "wrong", ThreadHostAction.Delete, 0L)
        }
        for (id in listOf("antigravity:other", "opencode:other")) {
            service._threads.value = listOf(CodexThread(id))
            assertFailsWith<CodexServiceError.InvalidInput> {
                service.requestThreadAction(id, "host", ThreadHostAction.Delete, 0L)
            }
        }
        assertEquals(emptyList(), calls)
    }

    @Test fun timeoutAtDeleteDoesNotRetryAnUnconfirmedOperation() = runTest {
        service.testRpcRequestHandler = { method, _ ->
            calls.add(method)
            if (method == "thread/read") metadata() else kotlinx.coroutines.awaitCancellation()
        }
        val failure = assertFailsWith<java.net.SocketTimeoutException> { delete() }
        assertEquals("Timed out at thread/delete", failure.message)
        assertEquals(listOf("thread/read", "thread/delete"), calls)
    }

    @Test fun lateAcknowledgementDoesNotCommitToAnotherHost() = runTest {
        service.testRpcRequestHandler = { method, _ ->
            if (method == "thread/read") metadata() else {
                service._currentTrustedMacDeviceId.value = "other"
                RPCMessage(result = JSONValue.Obj(emptyMap()))
            }
        }
        assertFailsWith<CodexServiceError.Disconnected> { delete() }
    }

    @Test fun failedDeletePreservesOriginalErrorAndConversation() = runTest {
        val denied = CodexServiceError.RpcFailure(RPCError(-32600, "denied"))
        val cancelled = CancellationException("cancelled")
        for (failure in listOf(denied, cancelled)) {
            service.testRpcRequestHandler = { method, _ -> if (method == "thread/read") metadata() else throw failure }
            val caught = assertFailsWith<Exception> { delete() }
            assertEquals(failure::class, caught::class)
            // Coroutine stack trace recovery can copy cancellation and retain the original as its cause.
            assertSame(failure, generateSequence<Throwable>(caught) { it.cause }.last())
            assertEquals(listOf("target", "other"), service._threads.value.map { it.id })
        }
    }
}
