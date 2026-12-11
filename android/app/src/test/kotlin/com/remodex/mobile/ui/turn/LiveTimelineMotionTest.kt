package com.remodex.mobile.ui.turn

import com.mikepenz.markdown.model.State
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.ui.agent.TimelineListItem
import java.time.Instant
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveTimelineMotionTest {
    private fun msg(
        id: String,
        role: CodexMessageRole = CodexMessageRole.assistant,
        kind: CodexMessageKind = CodexMessageKind.chat,
        text: String = "hello",
        isStreaming: Boolean = false,
    ) = CodexMessage(
        id = id,
        threadId = "antigravity:desktop:motion",
        role = role,
        kind = kind,
        text = text,
        createdAt = Instant.EPOCH,
        turnId = "turn-$id",
        isStreaming = isStreaming,
    )

    @Test
    fun initialHistoryAndPrependedOlderPagesNeverAnimateOrTypewrite() {
        val controller = LiveTimelineMotionController()
        val initial = listOf(
            TimelineListItem.Single(msg("m1", role = CodexMessageRole.user, text = "问题1")),
            TimelineListItem.Single(msg("m2", role = CodexMessageRole.assistant, text = "回答1")),
        )
        // Before live ready: all initial items become settled baseline.
        controller.sync(initial, liveEligible = false, nowNanos = 1_000L)
        assertNull(controller.enterTimestampNanos("m1"))
        assertNull(controller.enterTimestampNanos("m2"))
        assertNull(controller.activeLiveAssistantRenderId)
        assertEquals(3, controller.initialRevealLength("m2", targetLength = 3))

        // After live ready, prepending older history above m1 must stay instant.
        val withOlderHistory = listOf(
            TimelineListItem.Single(msg("old-u", role = CodexMessageRole.user, text = "更早问题")),
            TimelineListItem.Single(msg("old-a", role = CodexMessageRole.assistant, text = "更早回答")),
        ) + initial
        controller.sync(withOlderHistory, liveEligible = true, nowNanos = 2_000L)
        assertNull(controller.enterTimestampNanos("old-u"))
        assertNull(controller.enterTimestampNanos("old-a"))
        assertEquals(4, controller.initialRevealLength("old-a", targetLength = 4))
    }

    @Test
    fun liveTailInsertionsAnimateAndChunkSplitOfExistingMessageDoesNotReEnter() {
        val controller = LiveTimelineMotionController()
        val baseline = listOf(
            TimelineListItem.Single(msg("u1", role = CodexMessageRole.user, text = "你好")),
        )
        controller.sync(baseline, liveEligible = false, nowNanos = 1_000L)

        // New assistant reply appended live at tail: gets enter timestamp and active reveal id starting from 0.
        val liveAssistant = msg("a1", text = "正在生成回复", isStreaming = true)
        controller.sync(baseline + TimelineListItem.Single(liveAssistant), liveEligible = true, nowNanos = 5_000L)
        assertEquals(5_000L, controller.enterTimestampNanos("a1"))
        assertEquals("a1", controller.activeLiveAssistantRenderId)
        assertEquals(0, controller.initialRevealLength("a1", targetLength = 6))

        // If the same message grows past chunk threshold and splits into chunks, chunks must not replay entry motion.
        val chunk0 = TimelineListItem.MessageChunk(liveAssistant, 0, "first chunk", isFirstChunk = true, isLastChunk = false)
        val chunk1 = TimelineListItem.MessageChunk(liveAssistant, 1, "second chunk", isFirstChunk = false, isLastChunk = true)
        controller.sync(baseline + listOf(chunk0, chunk1), liveEligible = true, nowNanos = 8_000L)
        assertNull(controller.enterTimestampNanos(chunk0.stableKey))
        assertNull(controller.enterTimestampNanos(chunk1.stableKey))
        assertEquals("first chunk".length, controller.initialRevealLength(chunk0.stableKey, "first chunk".length))
        assertEquals(chunk1.stableKey, controller.activeLiveAssistantRenderId)

        // Appending a new tool card after the reply hands off active reveal and animates the new card.
        val cmd = TimelineListItem.Single(msg("cmd1", role = CodexMessageRole.system, kind = CodexMessageKind.commandExecution, text = "ls"))
        controller.sync(baseline + listOf(chunk0, chunk1, cmd), liveEligible = true, nowNanos = 12_000L)
        assertEquals(12_000L, controller.enterTimestampNanos("cmd1"))
        assertNull(controller.activeLiveAssistantRenderId)
    }

    @Test
    fun adaptiveRevealCatchesUpLargeChunksQuicklyAndPreservesSurrogatesAndCodeFences() {
        // Large 300+ char chunk completes smoothly within 16 ticks (~450ms) without dragging out long replies.
        val longText = "这是一段比较长的中文回复内容，用来测试自适应追赶速度。".repeat(12)
        var pos = 0
        var ticks = 0
        while (pos < longText.length && ticks < 24) {
            val next = computeNextStreamRevealLength(longText, pos, isStreaming = false)
            assertTrue(next > pos)
            pos = next
            ticks++
        }
        assertEquals(longText.length, pos)
        assertTrue(ticks in 6..16, "expected 6..16 ticks for 300+ char catch-up, got $ticks")

        // Surrogate pair emoji is never split across high/low surrogates.
        val emojiText = "A🚀B🎉C"
        var idx = 0
        while (idx < emojiText.length) {
            val next = computeNextStreamRevealLength(emojiText, idx, isStreaming = true)
            if (next < emojiText.length) {
                assertTrue(
                    !(emojiText[next - 1].isHighSurrogate() && emojiText[next].isLowSurrogate()),
                    "split UTF-16 surrogate pair at index $next",
                )
            }
            idx = next
        }

        // Markdown code fence opener line (```kotlin\n) is jumped cleanly as a whole line.
        val fenced = "看代码：\n```kotlin\nval a = 1\n```"
        val afterProse = fenced.indexOf("```")
        val jumped = computeNextStreamRevealLength(fenced, afterProse, isStreaming = true)
        val expectedAfterFenceLine = fenced.indexOf("val a = 1")
        assertTrue(
            jumped >= expectedAfterFenceLine,
            "expected reveal to jump past ```kotlin\\n ($expectedAfterFenceLine), got $jumped (${fenced.substring(0, jumped)})",
        )
    }

    @Test
    fun parseEphemeralMarkdownDoesNotPolluteGlobalCache() = runTest {
        timelineMarkdownCache.clear()
        val parsed = parseEphemeralMarkdown("临时 **流式** 前缀文本")
        assertTrue(parsed is State.Success)
        assertNotNull((parsed as State.Success).content)
        assertEquals(0, timelineMarkdownCache.size())
    }
}
