package com.remodex.mobile.ui.agent

import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.core.model.CodexPlanState
import com.remodex.mobile.core.model.CodexPlanStep
import com.remodex.mobile.core.model.CodexPlanStepStatus
import com.remodex.mobile.ui.turn.timelineBottomOverflow
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TimelinePresentationTest {
    @Test
    fun streamingUpdatesReuseEveryUnchangedHistoryRow() {
        val builder = TimelinePresentationBuilder()
        val history = (0 until 47).map { message("history-$it", "正文段落\n\n".repeat(700)) }
        var stream = message("stream", "begin").copy(isStreaming = true)
        val initial = builder.build(history + stream, true, "stream")
        val historyItems = initial.items.dropLast(1)
        repeat(100) { frame ->
            stream = stream.copy(text = stream.text + "增量$frame\n")
            val next = builder.build(history + stream, true, "stream")
            historyItems.forEachIndexed { index, row -> assertSame(row, next.items[index]) }
            assertEquals(stream.text, (next.items.last() as TimelineListItem.Single).message.text)
            assertTrue(next.hasActivityRow)
        }
        assertEquals("begin", (initial.items.last() as TimelineListItem.Single).message.text)
    }

    @Test
    fun navigationAndBottomUseActualGroupedAndChunkedRows() {
        val messages = listOf(
            message("first-user", "question").copy(role = CodexMessageRole.user),
            message("thinking", "hidden").copy(role = CodexMessageRole.system, kind = CodexMessageKind.thinking),
            message("long", "长段落内容\n\n".repeat(1_000)),
            message("last-user", "next question").copy(role = CodexMessageRole.user),
            message("stream", "answer").copy(isStreaming = true),
        )
        val presentation = TimelinePresentationBuilder().build(messages, true, "stream")
        val lastUserIndex = presentation.items.indexOfFirst { it.stableKey == "last-user" } + 1
        assertNotEquals(messages.indexOfFirst { it.id == "last-user" } + 1, lastUserIndex)
        assertEquals(presentation.items.size + 1, presentation.lastListIndex(1))
        assertTrue(presentation.hasActivityRow)
    }

    @Test
    fun runningStateChangesRebuildGroupingEvenWithoutMessageChanges() {
        val messages = listOf(
            message("comment", "working").copy(turnId = "turn", assistantPhase = "commentary"),
            message("tool", "Completed > cat Test.kt").copy(turnId = "turn", role = CodexMessageRole.system, kind = CodexMessageKind.commandExecution),
            message("final", "result").copy(turnId = "turn", assistantPhase = "final_answer"),
        )
        val builder = TimelinePresentationBuilder()
        val running = builder.build(messages, true, "turn")
        val finished = builder.build(messages, false, null)
        assertEquals(TimelineActivityLabel(com.remodex.mobile.R.string.activity_working), running.statusText)
        assertTrue(builder.build(emptyList(), true, "turn").hasActivityRow)
        assertEquals(TimelineActivityLabel(com.remodex.mobile.R.string.activity_working),
            builder.build(messages, true, "new-turn").statusText)
        assertTrue(running.items.none { it is TimelineListItem.AssistantWorkGroup })
        assertTrue(finished.items.any { it is TimelineListItem.AssistantWorkGroup })
        assertFalse(finished.hasActivityRow)
        assertEquals(finished.items.lastIndex, finished.lastListIndex(0))
    }

    @Test
    fun changedMessageWithSameIdCannotReuseStaleText() {
        val builder = TimelinePresentationBuilder()
        val old = message("same-id", "old")
        builder.build(listOf(old), false, null)
        builder.build(emptyList(), false, null)
        val changed = old.copy(text = "new")
        val actual = builder.build(listOf(changed), false, null)
        assertSame(changed, (actual.items.single() as TimelineListItem.Single).message)
        assertEquals(-1, builder.build(emptyList(), false, null).lastListIndex(0))
    }

    @Test
    fun tallLastRowIsNotMistakenForBeingAtBottom() {
        assertEquals(1_100, timelineBottomOverflow(1, 0, 0, 1_500, 600, 200))
        assertEquals(0, timelineBottomOverflow(1, 0, -1_100, 1_500, 600, 200))
        assertNull(timelineBottomOverflow(5, 3, 0, 100, 600, 200))
    }

    @Test
    fun shortContentAndEmptyContentDoNotRequestExtraScroll() {
        assertEquals(-300, timelineBottomOverflow(1, 0, 0, 100, 600, 200))
        assertEquals(0, timelineBottomOverflow(0, null, 0, 0, 600, 200))
    }

    @Test
    fun antigravityStepsAppearOnceInActiveFooterAndDisappearWhenCompleted() {
        val threadId = "antigravity:desktop:steps-demo"
        val oldPlan = CodexMessage(
            id = "old-plan",
            threadId = threadId,
            turnId = "turn-1",
            itemId = "turn-1:plan",
            role = CodexMessageRole.system,
            kind = CodexMessageKind.plan,
            text = "old",
            createdAt = Instant.EPOCH,
            planState = CodexPlanState(
                steps = listOf(CodexPlanStep(step = "旧步骤", status = CodexPlanStepStatus.completed)),
            ),
        )
        val livePlanEarly = CodexMessage(
            id = "live-plan-1",
            threadId = threadId,
            turnId = "turn-2",
            itemId = null,
            role = CodexMessageRole.system,
            kind = CodexMessageKind.plan,
            text = "live-1",
            createdAt = Instant.EPOCH,
            isStreaming = true,
            planState = CodexPlanState(
                steps = listOf(
                    CodexPlanStep(step = "步骤一", status = CodexPlanStepStatus.inProgress),
                    CodexPlanStep(step = "步骤二", status = CodexPlanStepStatus.pending),
                ),
            ),
        )
        val livePlanLatest = livePlanEarly.copy(
            id = "live-plan-2",
            itemId = "turn-2:plan",
            planState = CodexPlanState(
                steps = listOf(
                    CodexPlanStep(step = "步骤一", status = CodexPlanStepStatus.completed),
                    CodexPlanStep(step = "步骤二", status = CodexPlanStepStatus.inProgress),
                ),
            ),
        )
        val messages = listOf(
            message("u1", "第一问").copy(threadId = threadId, turnId = "turn-1", role = CodexMessageRole.user),
            oldPlan,
            message("a1", "第一答").copy(threadId = threadId, turnId = "turn-1"),
            message("u2", "第二问").copy(threadId = threadId, turnId = "turn-2", role = CodexMessageRole.user),
            livePlanEarly,
            livePlanLatest,
        )
        val builder = TimelinePresentationBuilder()

        // Running: no AGY plan rows in main timeline items; exactly the latest active turn steps in footer.
        val running = builder.build(messages, running = true, activeTurnId = "turn-2")
        assertTrue(running.items.none { it is TimelineListItem.Single && it.message.kind == CodexMessageKind.plan })
        assertEquals(
            listOf(
                "步骤一" to CodexPlanStepStatus.completed,
                "步骤二" to CodexPlanStepStatus.inProgress,
            ),
            running.activeAntigravitySteps.map { it.step to it.status },
        )

        // Completed: steps disappear cleanly from footer and never linger in timeline items.
        val finished = builder.build(messages, running = false, activeTurnId = null)
        assertTrue(finished.items.none { it is TimelineListItem.Single && it.message.kind == CodexMessageKind.plan })
        assertTrue(finished.activeAntigravitySteps.isEmpty())

        // Codex plan rows remain unaffected in the timeline.
        val codexPlan = oldPlan.copy(id = "codex-plan", threadId = "codex-thread-1")
        val codexPresentation = builder.build(listOf(codexPlan), running = false, activeTurnId = null)
        assertTrue(codexPresentation.items.any { it is TimelineListItem.Single && it.message.kind == CodexMessageKind.plan })
        assertTrue(codexPresentation.activeAntigravitySteps.isEmpty())
    }

    private fun message(id: String, text: String) = CodexMessage(
        id = id, threadId = "thread", turnId = id, role = CodexMessageRole.assistant,
        text = text, createdAt = Instant.EPOCH,
    )
}
