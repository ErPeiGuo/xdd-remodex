package com.remodex.mobile.services

import com.remodex.mobile.core.model.CodexAccessMode
import com.remodex.mobile.core.model.CodexModelOption
import com.remodex.mobile.core.model.CodexServiceTier
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.RPCMessage
import com.remodex.mobile.core.model.ThreadExecutionState
import com.remodex.mobile.core.model.ThreadHistoryPaginationState
import com.remodex.mobile.data.CommandExecutionDetailsStore
import com.remodex.mobile.data.MessageTimelineStore
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest

class AntigravityHistoryCatchUpTest {
    @Test
    fun catchUpThreadAfterSelection_forcesFreshAgyHistoryEvenWhenAlreadyHydratedAndIdle() = runTest {
        val threadId = "antigravity:desktop:conv-catchup"
        val service = createTestService(threadId)
        try {
            service.hydratedThreadIds.add(threadId)
            val rpcCalls = mutableListOf<Pair<String, Map<String, JSONValue>?>>()
            service.testRpcRequestHandler = { method, params ->
                val obj = params?.objectValue
                rpcCalls.add(method to obj)
                when (method) {
                    "thread/read" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "thread" to JSONValue.Obj(mapOf(
                            "id" to JSONValue.Str(threadId),
                            "status" to JSONValue.Obj(mapOf("type" to JSONValue.Str("idle"))),
                        )),
                    )))
                    "thread/turns/list" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "data" to JSONValue.Arr(listOf(
                            JSONValue.Obj(mapOf(
                                "id" to JSONValue.Str("$threadId:step:0"),
                                "status" to JSONValue.Str("completed"),
                            )),
                        )),
                        "nextCursor" to JSONValue.Null,
                    )))
                    "thread/items/list" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "data" to JSONValue.Arr(listOf(
                            JSONValue.Obj(mapOf(
                                "turnId" to JSONValue.Str("$threadId:step:0"),
                                "item" to JSONValue.Obj(mapOf(
                                    "id" to JSONValue.Str("$threadId:step:0:step:1:message"),
                                    "type" to JSONValue.Str("agentMessage"),
                                    "text" to JSONValue.Str("后台刚刚执行完的最终回复"),
                                )),
                            )),
                        )),
                        "nextCursor" to JSONValue.Null,
                    )))
                    "thread/resume" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "thread" to JSONValue.Obj(mapOf("id" to JSONValue.Str(threadId))),
                    )))
                    else -> error("Unexpected RPC $method")
                }
            }

            assertTrue(service.catchUpThreadAfterSelectionOrReconnect(threadId))

            val itemReads = rpcCalls.filter { it.first == "thread/items/list" }
            assertEquals(1, itemReads.size)
            assertEquals(null, itemReads.single().second?.get("forceRefresh"))
            val messages = service.messageTimelineStore.messagesByThread.value[threadId].orEmpty()
            assertTrue(messages.any { it.text == "后台刚刚执行完的最终回复" })
            assertTrue(service.runningTurnIdByThread.value.isEmpty())
            assertTrue(service.protectedRunningFallbackThreadIds.value.isEmpty())

            // Explicit manual refresh carries forceRefresh=true only on thread/items/list, never on metadata thread/read.
            rpcCalls.clear()
            service.syncThreadHistoryInternal(threadId, force = true, resetFromServer = true)
            val metaRead = rpcCalls.single { it.first == "thread/read" }
            val forcedItemsRead = rpcCalls.single { it.first == "thread/items/list" }
            assertEquals(null, metaRead.second?.get("forceRefresh"))
            assertEquals(true, forcedItemsRead.second?.get("forceRefresh")?.boolValue)
        } finally {
            service.scope.cancel()
        }
    }

    @Test
    fun syncThreadHistory_itemPageMetadataActiveRestoresRunningWithoutFalseTriggerOnIdle() = runTest {
        val threadId = "antigravity:desktop:conv-status"
        val service = createTestService(threadId)
        try {
            var serverStatus = "active"
            service.testRpcRequestHandler = { method, _ ->
                when (method) {
                    "thread/read" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "thread" to JSONValue.Obj(mapOf(
                            "id" to JSONValue.Str(threadId),
                            "status" to JSONValue.Obj(mapOf("type" to JSONValue.Str(serverStatus))),
                        )),
                    )))
                    "thread/items/list" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "data" to JSONValue.Arr(listOf(
                            JSONValue.Obj(mapOf(
                                "turnId" to JSONValue.Str("$threadId:step:0"),
                                "item" to JSONValue.Obj(mapOf(
                                    "id" to JSONValue.Str("$threadId:step:0:step:1:cmd"),
                                    "type" to JSONValue.Str("commandExecution"),
                                    "command" to JSONValue.Str("./gradlew test"),
                                    "status" to JSONValue.Str(if (serverStatus == "active") "inProgress" else "completed"),
                                )),
                            )),
                        )),
                        "nextCursor" to JSONValue.Null,
                    )))
                    else -> error("Unexpected RPC $method")
                }
            }

            service.syncThreadHistoryInternal(threadId, force = true)
            assertTrue(threadId in service.protectedRunningFallbackThreadIds.value)

            // Switching back to idle item-paginated thread must not falsely re-mark synthetic statusless turns as running.
            service.noteTurnFinished(threadId)
            serverStatus = "idle"
            service.syncThreadHistoryInternal(threadId, force = true)
            assertFalse(threadId in service.protectedRunningFallbackThreadIds.value)
            assertFalse(threadId in service.runningTurnIdByThread.value)
        } finally {
            service.scope.cancel()
        }
    }

    @Test
    fun syncThreadHistory_clearsStaleAntigravityRunningStateWhenServerMetadataIsIdle() = runTest {
        val threadId = "antigravity:desktop:conv-stale-idle"
        val service = createTestService(threadId)
        try {
            service.noteTurnStarted(threadId, "$threadId:step:0")
            service.noteProtectedRunningFallback(threadId, true)
            service.messageTimelineStore.appendAssistantDelta(
                threadId = threadId,
                turnId = "$threadId:step:0",
                itemId = "$threadId:step:0:step:1:agent",
                delta = "旧的流式片段",
            )
            assertTrue(threadId in service.runningTurnIdByThread.value)
            assertTrue(threadId in service.protectedRunningFallbackThreadIds.value)
            assertTrue(service.messageTimelineStore.messagesByThread.value[threadId].orEmpty().any { it.isStreaming })

            service.testRpcRequestHandler = { method, _ ->
                when (method) {
                    "thread/read" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "thread" to JSONValue.Obj(mapOf(
                            "id" to JSONValue.Str(threadId),
                            "status" to JSONValue.Obj(mapOf("type" to JSONValue.Str("idle"))),
                        )),
                    )))
                    "thread/items/list" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "data" to JSONValue.Arr(listOf(
                            JSONValue.Obj(mapOf(
                                "turnId" to JSONValue.Str("$threadId:step:0"),
                                "item" to JSONValue.Obj(mapOf(
                                    "id" to JSONValue.Str("$threadId:step:0:step:1:agent"),
                                    "type" to JSONValue.Str("agentMessage"),
                                    "text" to JSONValue.Str("全部完成，已真机验证。"),
                                    "status" to JSONValue.Str("completed"),
                                )),
                            )),
                        )),
                        "nextCursor" to JSONValue.Null,
                    )))
                    else -> error("Unexpected RPC $method")
                }
            }

            service.syncThreadHistoryInternal(threadId, force = true, replaceInFlight = true)

            assertFalse(threadId in service.runningTurnIdByThread.value)
            assertFalse(threadId in service.protectedRunningFallbackThreadIds.value)
            val messages = service.messageTimelineStore.messagesByThread.value[threadId].orEmpty()
            assertFalse(messages.any { it.isStreaming })
            assertTrue(messages.any { it.text == "全部完成，已真机验证。" })
        } finally {
            service.scope.cancel()
        }
    }

    @Test
    fun syncThreadHistory_liveTailItemDoesNotHideMiddleGap_andOverlappingPagedHistoryRetainsOlderBoundary() = runTest {
        val threadId = "antigravity:desktop:conv-gap"
        val service = createTestService(threadId)
        try {
            val staleTurn = "$threadId:step:0"
            val tailTurn = "$threadId:step:200"
            // Simulate old cached history at step:0 plus one live confirmed tail item at step:240.
            service.messageTimelineStore.mergeThreadHistory(
                threadId = threadId,
                incoming = listOf(
                    com.remodex.mobile.core.model.CodexMessage(
                        id = "old-0",
                        threadId = threadId,
                        role = com.remodex.mobile.core.model.CodexMessageRole.assistant,
                        text = "很早的旧回复",
                        createdAt = java.time.Instant.parse("2026-12-10T01:00:00Z"),
                        turnId = staleTurn,
                        itemId = "$staleTurn:step:1:message",
                    ),
                ),
                isItemPage = true,
            )
            service.messageTimelineStore.completeAssistantMessage(
                threadId = threadId,
                turnId = tailTurn,
                itemId = "$tailTurn:step:240:message",
                text = "最新结尾消息",
            )

            var phase = "gap-latest"
            service.testRpcRequestHandler = { method, params ->
                when (method) {
                    "thread/read" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                        "thread" to JSONValue.Obj(mapOf(
                            "id" to JSONValue.Str(threadId),
                            "status" to JSONValue.Obj(mapOf("type" to JSONValue.Str("idle"))),
                        )),
                    )))
                    "thread/items/list" -> {
                        val cursor = params?.objectValue?.get("cursor")?.stringValue
                        when {
                            phase == "gap-latest" && cursor == null -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                                "data" to JSONValue.Arr(listOf(
                                    JSONValue.Obj(mapOf(
                                        "turnId" to JSONValue.Str(tailTurn),
                                        "item" to JSONValue.Obj(mapOf(
                                            "id" to JSONValue.Str("$tailTurn:step:240:message"),
                                            "type" to JSONValue.Str("agentMessage"),
                                            "text" to JSONValue.Str("最新结尾消息"),
                                        )),
                                    )),
                                    JSONValue.Obj(mapOf(
                                        "turnId" to JSONValue.Str(tailTurn),
                                        "item" to JSONValue.Obj(mapOf(
                                            "id" to JSONValue.Str("$tailTurn:step:215:cmd"),
                                            "type" to JSONValue.Str("commandExecution"),
                                            "command" to JSONValue.Str("echo step 215"),
                                            "status" to JSONValue.Str("completed"),
                                        )),
                                    )),
                                )),
                                "nextCursor" to JSONValue.Str("cursor-215"),
                            )))
                            cursor == "cursor-215" -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                                "data" to JSONValue.Arr(listOf(
                                    JSONValue.Obj(mapOf(
                                        "turnId" to JSONValue.Str(tailTurn),
                                        "item" to JSONValue.Obj(mapOf(
                                            "id" to JSONValue.Str("$tailTurn:step:210:user"),
                                            "type" to JSONValue.Str("userMessage"),
                                            "content" to JSONValue.Arr(listOf(JSONValue.Obj(mapOf("type" to JSONValue.Str("text"), "text" to JSONValue.Str("最新一轮提问"))))),
                                        )),
                                    )),
                                )),
                                "nextCursor" to JSONValue.Str("cursor-210"),
                            )))
                            phase == "continuous-latest" && cursor == null -> RPCMessage.success(null, JSONValue.Obj(mapOf(
                                "data" to JSONValue.Arr(listOf(
                                    JSONValue.Obj(mapOf(
                                        "turnId" to JSONValue.Str(tailTurn),
                                        "item" to JSONValue.Obj(mapOf(
                                            "id" to JSONValue.Str("$tailTurn:step:250:message"),
                                            "type" to JSONValue.Str("agentMessage"),
                                            "text" to JSONValue.Str("新增追问后回复"),
                                        )),
                                    )),
                                    JSONValue.Obj(mapOf(
                                        "turnId" to JSONValue.Str(tailTurn),
                                        "item" to JSONValue.Obj(mapOf(
                                            "id" to JSONValue.Str("$tailTurn:step:215:cmd"),
                                            "type" to JSONValue.Str("commandExecution"),
                                            "command" to JSONValue.Str("echo step 215"),
                                            "status" to JSONValue.Str("completed"),
                                        )),
                                    )),
                                )),
                                "nextCursor" to JSONValue.Str("cursor-215-stale"),
                            )))
                            else -> error("Unexpected thread/items/list phase=$phase cursor=$cursor")
                        }
                    }
                    else -> error("Unexpected RPC $method")
                }
            }

            // Initial sync sees stale step:0 separated from page [215..240] even though live tail 240 overlapped.
            service.syncThreadHistoryInternal(threadId, force = true)
            val afterGapSync = service.messageTimelineStore.messagesByThread.value.getValue(threadId)
            assertFalse(afterGapSync.any { it.itemId == "$staleTurn:step:1:message" })
            assertEquals(listOf("$tailTurn:step:215:cmd", "$tailTurn:step:240:message"), afterGapSync.map { it.itemId })
            assertEquals(JSONValue.Str("cursor-215"), service.threadHistoryPaginationByThread.value[threadId]?.olderCursor)

            // Scrolling up loads step:210 cleanly above step:215 and advances olderCursor to cursor-210.
            service.loadOlderThreadHistoryInternal(threadId)
            val afterOlder = service.messageTimelineStore.messagesByThread.value.getValue(threadId)
            assertEquals(
                listOf("$tailTurn:step:210:user", "$tailTurn:step:215:cmd", "$tailTurn:step:240:message"),
                afterOlder.map { it.itemId },
            )
            assertEquals(JSONValue.Str("cursor-210"), service.threadHistoryPaginationByThread.value[threadId]?.olderCursor)

            // Refreshing continuous latest window [215..250] overlaps existing step:215, so step:210 and cursor-210 are preserved.
            phase = "continuous-latest"
            service.syncThreadHistoryInternal(threadId, force = true)
            val afterContinuous = service.messageTimelineStore.messagesByThread.value.getValue(threadId)
            assertEquals(
                listOf("$tailTurn:step:210:user", "$tailTurn:step:215:cmd", "$tailTurn:step:240:message", "$tailTurn:step:250:message"),
                afterContinuous.map { it.itemId },
            )
            assertEquals(JSONValue.Str("cursor-210"), service.threadHistoryPaginationByThread.value[threadId]?.olderCursor)
        } finally {
            service.scope.cancel()
        }
    }

    private fun createTestService(threadId: String): CodexService {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val service = type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, CodexService::class.java) as CodexService
        val (store, persistence) = replayTestStores()
        service.setReplayTestField("secureStore", store)
        service.setReplayTestField("sessionPersistence", persistence)
        service.macScopedContextOverrideDeviceId = "test-mac"
        service.sessionReady = true
        service.supportsSettingsSync = false
        service.connectionGeneration = 1L
        service.isApplyingMacScopedState = true
        service.setReplayTestField("scope", CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        service.setReplayTestField("_currentTrustedMacDeviceId", MutableStateFlow<String?>("test-mac"))
        service.setReplayTestField("threadRuntimeSelection", ThreadRuntimeSelection(ThreadModelSelection("antigravity/gemini", null)))
        service.setReplayTestField("runtimeWriteMutex", Mutex())
        service.setReplayTestField("threadRefreshMutex", Mutex())
        service.setReplayTestField("loadingHistory", ThreadHistoryRequests())
        service.setReplayTestField("hydratedThreadIds", Collections.synchronizedSet(mutableSetOf<String>()))
        service.setReplayTestField("sourceReplacements", ConcurrentHashMap<String, Long>())
        service.setReplayTestField("historyReversions", ConcurrentHashMap<String, Set<String>>())
        service.setReplayTestField("authoritativeProjectPathByThreadId", ConcurrentHashMap<String, String>())
        service.setReplayTestField("persistedThreadRenameById", ConcurrentHashMap<String, String>())
        service.setReplayTestField("codexSidebar", CodexSidebarController())
        val messageTimeline = MessageTimelineStore()
        service.setReplayTestField("messageTimelineStore", messageTimeline)
        service.setReplayTestField("messagesByThread", messageTimeline.messagesByThread)
        service.setReplayTestField("commandExecutionDetailsStore", CommandExecutionDetailsStore())
        val activeFlow = MutableStateFlow<String?>(threadId)
        val threadsFlow = MutableStateFlow(listOf(CodexThread(threadId, model = "antigravity/gemini")))
        val runningFlow = MutableStateFlow<Map<String, String>>(emptyMap())
        val fallbackFlow = MutableStateFlow<Set<String>>(emptySet())
        val paginationFlow = MutableStateFlow<Map<String, ThreadHistoryPaginationState>>(emptyMap())
        val loadingOlderFlow = MutableStateFlow<Set<String>>(emptySet())
        val olderErrFlow = MutableStateFlow<Map<String, String>>(emptyMap())
        service.setReplayTestField("_activeThreadId", activeFlow)
        service.setReplayTestField("activeThreadId", activeFlow)
        service.setReplayTestField("_threads", threadsFlow)
        service.setReplayTestField("threads", threadsFlow)
        service.setReplayTestField("_runningTurnIdByThread", runningFlow)
        service.setReplayTestField("runningTurnIdByThread", runningFlow)
        service.setReplayTestField("_protectedRunningFallbackThreadIds", fallbackFlow)
        service.setReplayTestField("protectedRunningFallbackThreadIds", fallbackFlow)
        service.setReplayTestField("_threadHistoryPaginationByThread", paginationFlow)
        service.setReplayTestField("threadHistoryPaginationByThread", paginationFlow)
        service.setReplayTestField("_loadingOlderHistoryThreadIds", loadingOlderFlow)
        service.setReplayTestField("loadingOlderHistoryThreadIds", loadingOlderFlow)
        service.setReplayTestField("_olderHistoryErrorByThread", olderErrFlow)
        service.setReplayTestField("olderHistoryErrorByThread", olderErrFlow)
        val predictions = ComposerPredictions()
        service.setReplayTestField("predictionStore", predictions)
        service.setReplayTestField("composerPredictions", predictions.suggestions)
        service.setReplayTestField("historyLoadRevision", AtomicLong(0L))
        service.setReplayTestField("runningTurnStateLock", Any())
        service.setReplayTestField("threadStatusRefreshGuard", ThreadStatusRefreshGuard())
        service.setReplayTestField("_availableModels", MutableStateFlow(emptyList<CodexModelOption>()))
        service.setReplayTestField("_selectedModelId", MutableStateFlow<String?>("antigravity/gemini"))
        service.setReplayTestField("_selectedReasoningEffort", MutableStateFlow<String?>(null))
        service.setReplayTestField("_selectedServiceTier", MutableStateFlow<CodexServiceTier?>(null))
        service.setReplayTestField("_selectedAccessMode", MutableStateFlow(CodexAccessMode.onRequest))
        service.setReplayTestField("executionStates", MutableStateFlow(emptyMap<String, ThreadExecutionState>()))
        service.setReplayTestField("resumedThreadIds", Collections.synchronizedSet(mutableSetOf<String>()))
        return service
    }
}
