package com.remodex.mobile.data

import com.remodex.mobile.R
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.ui.agent.TimelineActivityLabel
import com.remodex.mobile.ui.agent.deriveTransientActivityStatus
import com.remodex.mobile.ui.turn.CommandHumanizedLabel
import com.remodex.mobile.ui.turn.CommandHumanizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ContextCompactionRoutingTest {
    @Test
    fun codexContextCompactionItemStartedAndCompletedTransitionsActivityCleanly() =
        runTest {
            val timeline = MessageTimelineStore()
            var lifecycleTurns = 0
            val router =
                IncomingEventRouter(
                    scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                    threads = MutableStateFlow(emptyList()),
                    activeThreadId = MutableStateFlow(null),
                    messageTimeline = timeline,
                    onRequestThreadSync = {},
                    onHydrateThread = {},
                    onTurnLifecycle = { _, _ -> lifecycleTurns++ },
                    onTurnFinished = {},
                    isTurnStreamingActive = { _, _ -> false },
                    shouldAutoApproveRequests = { false },
                    onApprovalRequest = { _, _ -> },
                    onStructuredInputRequest = { _, _ -> },
                )

            router.dispatchNotification(
                method = "turn/started",
                params =
                    JSONValue.Obj(
                        mapOf(
                            "threadId" to JSONValue.Str("codex-thread-1"),
                            "turn" to JSONValue.Obj(mapOf("id" to JSONValue.Str("turn-1"))),
                        ),
                    ),
            )
            router.dispatchNotification(
                method = "item/started",
                params =
                    JSONValue.Obj(
                        mapOf(
                            "threadId" to JSONValue.Str("codex-thread-1"),
                            "turnId" to JSONValue.Str("turn-1"),
                            "item" to
                                JSONValue.Obj(
                                    mapOf(
                                        "id" to JSONValue.Str("compact-1"),
                                        "type" to JSONValue.Str("contextCompaction"),
                                    ),
                                ),
                        ),
                    ),
            )

            val during = timeline.messagesByThread.value["codex-thread-1"].orEmpty()
            assertEquals(
                TimelineActivityLabel(R.string.activity_compacting),
                during.deriveTransientActivityStatus(isThreadRunning = true, activeTurnId = "turn-1"),
            )
            assertEquals(true, lifecycleTurns > 0)

            router.dispatchNotification(
                method = "item/completed",
                params =
                    JSONValue.Obj(
                        mapOf(
                            "threadId" to JSONValue.Str("codex-thread-1"),
                            "turnId" to JSONValue.Str("turn-1"),
                            "item" to
                                JSONValue.Obj(
                                    mapOf(
                                        "id" to JSONValue.Str("compact-1"),
                                        "type" to JSONValue.Str("contextCompaction"),
                                        "status" to JSONValue.Str("completed"),
                                    ),
                                ),
                        ),
                    ),
            )

            val after = timeline.messagesByThread.value["codex-thread-1"].orEmpty()
            assertEquals("Context compacted", after.first { it.itemId == "compact-1" }.text)
            assertEquals(
                TimelineActivityLabel(R.string.activity_working),
                after.deriveTransientActivityStatus(isThreadRunning = true, activeTurnId = "turn-1"),
            )
        }

    @Test
    fun antigravityCheckpointCompactionRoutesToCompactingThenClearsOnCompletion() =
        runTest {
            val timeline = MessageTimelineStore()
            var turnActive = false
            val router =
                IncomingEventRouter(
                    scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                    threads = MutableStateFlow(emptyList()),
                    activeThreadId = MutableStateFlow(null),
                    messageTimeline = timeline,
                    onRequestThreadSync = {},
                    onHydrateThread = {},
                    onTurnLifecycle = { _, _ -> turnActive = true },
                    onTurnFinished = { turnActive = false },
                    isTurnStreamingActive = { _, _ -> turnActive },
                    shouldAutoApproveRequests = { false },
                    onApprovalRequest = { _, _ -> },
                    onStructuredInputRequest = { _, _ -> },
                )

            val threadId = "antigravity:desktop:conv-cmp"
            val turnId = "$threadId:step:0"
            val compactId = "$turnId:step:3:compact"

            router.dispatchNotification(
                method = "item/started",
                params =
                    JSONValue.Obj(
                        mapOf(
                            "threadId" to JSONValue.Str(threadId),
                            "turnId" to JSONValue.Str(turnId),
                            "item" to
                                JSONValue.Obj(
                                    mapOf(
                                        "id" to JSONValue.Str(compactId),
                                        "type" to JSONValue.Str("commandExecution"),
                                        "command" to JSONValue.Str("正在压缩上下文…"),
                                        "status" to JSONValue.Str("inProgress"),
                                    ),
                                ),
                        ),
                    ),
            )
            router.dispatchNotification(
                method = "item/reasoning/summaryTextDelta",
                params =
                    JSONValue.Obj(
                        mapOf(
                            "threadId" to JSONValue.Str(threadId),
                            "turnId" to JSONValue.Str(turnId),
                            "itemId" to JSONValue.Str("$compactId:note"),
                            "summaryIndex" to JSONValue.NumLong(0),
                            "delta" to JSONValue.Str("正在压缩上下文…"),
                        ),
                    ),
            )

            val during = timeline.messagesByThread.value[threadId].orEmpty()
            assertEquals(
                TimelineActivityLabel(R.string.activity_compacting),
                during.deriveTransientActivityStatus(isThreadRunning = true, activeTurnId = turnId),
            )

            router.dispatchNotification(
                method = "item/completed",
                params =
                    JSONValue.Obj(
                        mapOf(
                            "threadId" to JSONValue.Str(threadId),
                            "turnId" to JSONValue.Str(turnId),
                            "item" to
                                JSONValue.Obj(
                                    mapOf(
                                        "id" to JSONValue.Str(compactId),
                                        "type" to JSONValue.Str("commandExecution"),
                                        "command" to JSONValue.Str("已压缩上下文"),
                                        "status" to JSONValue.Str("completed"),
                                    ),
                                ),
                        ),
                    ),
            )

            val after = timeline.messagesByThread.value[threadId].orEmpty()
            assertEquals(
                TimelineActivityLabel(R.string.turn_top_bar_thinking),
                after.deriveTransientActivityStatus(isThreadRunning = true, activeTurnId = turnId),
            )
        }

    @Test
    fun historyDecoderAndCommandHumanizerHandleRunningAndCompletedCompaction() {
        val threadObj =
            mapOf(
                "turns" to
                    JSONValue.Arr(
                        listOf(
                            JSONValue.Obj(
                                mapOf(
                                    "id" to JSONValue.Str("turn-cmp"),
                                    "status" to JSONValue.Str("inProgress"),
                                    "items" to
                                        JSONValue.Arr(
                                            listOf(
                                                JSONValue.Obj(
                                                    mapOf(
                                                        "id" to JSONValue.Str("c-live"),
                                                        "type" to JSONValue.Str("contextCompaction"),
                                                        "status" to JSONValue.Str("inProgress"),
                                                    ),
                                                ),
                                                JSONValue.Obj(
                                                    mapOf(
                                                        "id" to JSONValue.Str("c-done"),
                                                        "type" to JSONValue.Str("contextCompaction"),
                                                        "status" to JSONValue.Str("completed"),
                                                    ),
                                                ),
                                            ),
                                        ),
                                ),
                            ),
                        ),
                    ),
            )
        val decoded = ThreadHistoryDecoder.decodeFromThreadRead("antigravity:desktop:c", threadObj)
        assertEquals(listOf("running> Context compaction", "Context compacted"), decoded.map { it.text })
        assertEquals(CommandHumanizedLabel("Compacting", "context"), CommandHumanizer.humanize("running> 正在压缩上下文…", isRunning = true))
        assertEquals(CommandHumanizedLabel("Compacted", "context"), CommandHumanizer.humanize("Context compacted", isRunning = false))
    }
}
