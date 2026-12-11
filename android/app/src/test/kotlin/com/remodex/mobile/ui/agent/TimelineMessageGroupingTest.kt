package com.remodex.mobile.ui.agent

import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TimelineMessageGroupingTest {
    private val t0 = Instant.parse("2024-01-01T00:00:00Z")

    private fun cmd(id: String): CodexMessage =
        CodexMessage(
            id = id,
            threadId = "t1",
            role = CodexMessageRole.system,
            kind = CodexMessageKind.commandExecution,
            text = "completed > $id",
            createdAt = t0,
        )

    private fun file(id: String): CodexMessage =
        CodexMessage(
            id = id,
            threadId = "t1",
            role = CodexMessageRole.system,
            kind = CodexMessageKind.fileChange,
            text = "path $id",
            createdAt = t0,
        )

    private fun thinking(id: String): CodexMessage =
        CodexMessage(
            id = id,
            threadId = "t1",
            role = CodexMessageRole.system,
            kind = CodexMessageKind.thinking,
            text = "Thinking...",
            createdAt = t0,
        )

    private fun plan(id: String): CodexMessage =
        CodexMessage(
            id = id,
            threadId = "t1",
            role = CodexMessageRole.system,
            kind = CodexMessageKind.plan,
            text = "Plan",
            createdAt = t0,
        )

    @Test fun generatedImagesAndMarkdownImagesRemainVisibleBeforeFinalAnswer() {
        val image = CodexMessage(id="image",threadId="t1",turnId="turn",role=CodexMessageRole.assistant,text="",createdAt=t0,
            attachments=listOf(com.remodex.mobile.core.model.CodexImageAttachment(thumbnailBase64JPEG="",sourceURL="/repo/image.png")))
        val markdownImage = image.copy(id="markdown",attachments=emptyList(),text="![preview](/repo/image2.png)")
        val final = image.copy(id="final",attachments=emptyList(),text="Done")
        val items=listOf(image,markdownImage,final).toTimelineListItems()
        assertTrue(items.filterIsInstance<TimelineListItem.Single>().map {it.message.id}.containsAll(listOf("image","markdown","final")))
    }

    @Test
    fun upToTwoCommands_remainSingles() {
        val items = listOf(cmd("a"), cmd("b")).toTimelineListItems()
        assertEquals(2, items.size)
        assertTrue(items.all { it is TimelineListItem.Single })
    }

    @Test
    fun threeCommands_becomeOneGroup() {
        val items = listOf(cmd("a"), cmd("b"), cmd("c")).toTimelineListItems()
        assertEquals(1, items.size)
        val group = assertIs<TimelineListItem.CommandExecutionGroup>(items.single())
        assertEquals(listOf("a", "b", "c"), group.messages.map { it.id })
    }

    @Test
    fun fourCommands_becomeOneGroup() {
        val items = listOf(cmd("a"), cmd("b"), cmd("c"), cmd("d")).toTimelineListItems()
        assertEquals(1, items.size)
        val group = assertIs<TimelineListItem.CommandExecutionGroup>(items.single())
        assertEquals(4, group.messages.size)
        assertEquals("a", group.messages[0].id)
        assertEquals("d", group.messages[3].id)
    }

    @Test
    fun fourFileChanges_becomeOneGroup() {
        val items = listOf(file("1"), file("2"), file("3"), file("4")).toTimelineListItems()
        assertEquals(1, items.size)
        assertIs<TimelineListItem.FileChangeGroup>(items.single())
    }

    @Test
    fun assistantBetweenCommands_breaksRuns() {
        val assistant =
            CodexMessage(
                id = "as",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "ok",
                createdAt = t0,
            )
        val items =
            listOf(
                cmd("1"),
                cmd("2"),
                cmd("3"),
                cmd("4"),
                assistant,
                cmd("5"),
                cmd("6"),
                cmd("7"),
                cmd("8"),
            ).toTimelineListItems()
        assertEquals(3, items.size)
        assertIs<TimelineListItem.CommandExecutionGroup>(items[0]).also {
            assertEquals(listOf("1", "2", "3", "4"), it.messages.map { m -> m.id })
        }
        assertIs<TimelineListItem.Single>(items[1]).also { assertEquals("as", it.message.id) }
        assertIs<TimelineListItem.CommandExecutionGroup>(items[2]).also { assertEquals(4, it.messages.size) }
    }

    @Test
    fun commandThenFile_doesNotMergeKinds() {
        val items = listOf(cmd("c1"), file("f1"), file("f2"), file("f3"), file("f4")).toTimelineListItems()
        assertEquals(2, items.size)
        assertIs<TimelineListItem.Single>(items[0])
        assertIs<TimelineListItem.FileChangeGroup>(items[1]).also { assertEquals(4, it.messages.size) }
    }

    @Test
    fun trailingAssistantActions_onlyShowAfterAssistantTurnCompletes() {
        val completedAssistant =
            CodexMessage(
                id = "as-complete",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "done",
                createdAt = t0,
                isStreaming = false,
            )
        val streamingAssistant = completedAssistant.copy(id = "as-streaming", isStreaming = true)

        assertTrue(
            shouldShowAssistantTrailingActions(
                lastAssistantMessage = completedAssistant,
                isAssistantTurnActive = false,
                onForkThreadAvailable = true,
            ),
        )
        assertFalse(
            shouldShowAssistantTrailingActions(
                lastAssistantMessage = completedAssistant,
                isAssistantTurnActive = true,
                onForkThreadAvailable = true,
            ),
        )
        assertFalse(
            shouldShowAssistantTrailingActions(
                lastAssistantMessage = streamingAssistant,
                isAssistantTurnActive = false,
                onForkThreadAvailable = true,
            ),
        )
        assertFalse(
            shouldShowAssistantTrailingActions(
                lastAssistantMessage = completedAssistant,
                isAssistantTurnActive = false,
                onForkThreadAvailable = false,
            ),
        )
    }

    @Test
    fun longAssistantMessage_splitsIntoStableChunks() {
        val assistant =
            CodexMessage(
                id = "long",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = (1..140).joinToString("\n\n") { "Paragraph $it with enough text to make this response large." },
                createdAt = t0,
            )

        val items = listOf(assistant).toTimelineListItems()

        assertTrue(items.size > 1)
        assertIs<TimelineListItem.MessageChunk>(items.first()).also {
            assertEquals("long-chunk-0", it.stableKey)
            assertTrue(it.isFirstChunk)
        }
    }

    @Test
    fun longAssistantSplitter_preservesFencedCodeBlock() {
        val code = (1..260).joinToString("\n") { "println($it)" }
        val text = "Intro\n\n```kotlin\n$code\n```\n\nOutro " + "x".repeat(4000)

        val chunks = splitAssistantMarkdownForTimeline(text)

        assertTrue(chunks.any { it.contains("```kotlin") && it.contains("\n```") })
        assertEquals(1, chunks.count { it.contains("```kotlin") })
    }

    @Test
    fun assistantWorkGroup_waitsForFinalAssistantAndCollapsesEarlierTurnItems() {
        fun user(id: String, seconds: Long): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.user,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )
        fun assistant(id: String, seconds: Long): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )
        fun turnCommand(id: String, seconds: Long): CodexMessage =
            cmd(id).copy(
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )

        val items =
            listOf(
                user("prompt", 0),
                assistant("step-1", 10),
                turnCommand("cmd-1", 20),
                assistant("summary", 70),
            ).toTimelineListItems(collapseLatestTurn = true)

        assertEquals(3, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also {
            assertEquals("prompt", it.message.id)
        }
        assertIs<TimelineListItem.AssistantWorkGroup>(items[1]).also {
            assertEquals(listOf("step-1", "cmd-1"), it.messages.map { message -> message.id })
        }
        assertIs<TimelineListItem.Single>(items[2]).also {
            assertEquals("summary", it.message.id)
        }
    }

    @Test
    fun assistantWorkGroup_doesNotAppearWhenTurnHasOnlyPromptAndFinalAnswer() {
        val user =
            CodexMessage(
                id = "prompt",
                threadId = "t1",
                role = CodexMessageRole.user,
                kind = CodexMessageKind.chat,
                text = "prompt",
                createdAt = t0,
                turnId = "turn-1",
            )
        val final =
            CodexMessage(
                id = "summary",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "summary",
                createdAt = t0.plusSeconds(10),
                turnId = "turn-1",
            )

        val items = listOf(user, final).toTimelineListItems(collapseLatestTurn = true)

        assertEquals(2, items.size)
        assertTrue(items.all { it is TimelineListItem.Single })
    }

    @Test
    fun assistantWorkGroup_doesNotCollapseWhileFinalAssistantIsStreaming() {
        fun assistant(
            id: String,
            seconds: Long,
            streaming: Boolean = false,
        ): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
                isStreaming = streaming,
            )

        val items = listOf(assistant("step-1", 0), assistant("summary", 70, streaming = true))
            .toTimelineListItems(collapseLatestTurn = true)

        assertEquals(2, items.size)
        assertTrue(items.all { it is TimelineListItem.Single })
    }

    @Test
    fun assistantWorkGroup_doesNotCollapseActiveTurnBeforeCompletion() {
        fun assistant(id: String, seconds: Long): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )
        fun turnCommand(id: String, seconds: Long): CodexMessage =
            cmd(id).copy(
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )

        val items =
            listOf(
                assistant("step-1", 0),
                turnCommand("cmd-1", 10),
                assistant("step-2", 20),
            ).toTimelineListItems(
                collapseLatestTurn = false,
                activeTurnId = "turn-1",
            )

        assertEquals(3, items.size)
        assertTrue(items.all { it is TimelineListItem.Single })
    }

    @Test
    fun assistantWorkGroup_usesUserSegmentWhenTurnIdIsMissingAfterCompletion() {
        val user =
            CodexMessage(
                id = "prompt",
                threadId = "t1",
                role = CodexMessageRole.user,
                kind = CodexMessageKind.chat,
                text = "prompt",
                createdAt = t0,
            )
        val step =
            CodexMessage(
                id = "step",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "step",
                createdAt = t0.plusSeconds(1),
            )
        val final =
            CodexMessage(
                id = "final",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "final",
                createdAt = t0.plusSeconds(2),
            )

        val items = listOf(user, step, final).toTimelineListItems()

        assertEquals(3, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also { assertEquals("prompt", it.message.id) }
        assertIs<TimelineListItem.AssistantWorkGroup>(items[1]).also {
            assertEquals("assistant-work-user-prompt", it.stableKey)
            assertEquals(listOf("step"), it.messages.map { message -> message.id })
        }
        assertIs<TimelineListItem.Single>(items[2]).also { assertEquals("final", it.message.id) }
    }

    @Test
    fun assistantWorkGroup_doesNotCollapseLatestTurnWithoutTurnIdWhileActive() {
        val user =
            CodexMessage(
                id = "prompt",
                threadId = "t1",
                role = CodexMessageRole.user,
                kind = CodexMessageKind.chat,
                text = "prompt",
                createdAt = t0,
            )
        val step =
            CodexMessage(
                id = "step",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "step",
                createdAt = t0.plusSeconds(1),
            )
        val latest =
            CodexMessage(
                id = "latest",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "latest",
                createdAt = t0.plusSeconds(2),
            )

        val items = listOf(user, step, latest).toTimelineListItems(collapseLatestTurn = false)

        assertEquals(3, items.size)
        assertTrue(items.all { it is TimelineListItem.Single })
    }

    @Test fun activityDetailsReuseEachLongCommentaryChunkExactlyOnce() {
        val note = cmd("step").copy(
            role = CodexMessageRole.assistant, kind = CodexMessageKind.chat, turnId = "turn",
            text = (1..100).joinToString("\n\n") { "Step $it " + "word ".repeat(40) },
        )
        val final = note.copy(id = "final", text = "Done")
        val group = (listOf(note, final).toTimelineListItems().first() as TimelineListItem.AssistantWorkGroup)
        val expected = messageTimelineItems(note).map { it.stableKey }
        assertTrue(expected.size > 1)
        val actual = group.detailItems.map { it.stableKey }
        assertEquals(expected.size, actual.size)
        assertEquals(expected, actual)
    }

    @Test
    fun activityDetailsPreserveCommandGrouping() {
        val commands = listOf("a", "b", "c").map { cmd(it).copy(turnId = "turn") }
        val final = commands.last().copy(id = "done", role = CodexMessageRole.assistant, kind = CodexMessageKind.chat)
        val work = assertIs<TimelineListItem.AssistantWorkGroup>((commands + final).toTimelineListItems().first())
        val details = work.detailItems

        val group = assertIs<TimelineListItem.CommandExecutionGroup>(details.single())
        assertEquals(listOf("a", "b", "c"), group.messages.map { it.id })
    }

    @Test
    fun assistantWorkGroup_keepsLastAssistantMessageEvenWhenToolArrivesAfterIt() {
        fun assistant(id: String, seconds: Long): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )
        fun turnCommand(id: String, seconds: Long): CodexMessage =
            cmd(id).copy(
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )

        val items =
            listOf(
                assistant("step-1", 0),
                assistant("summary", 20),
                turnCommand("late-tool", 30),
            ).toTimelineListItems(collapseLatestTurn = true)

        assertEquals(2, items.size)
        assertIs<TimelineListItem.AssistantWorkGroup>(items[0]).also {
            assertEquals(listOf("step-1", "late-tool"), it.messages.map { message -> message.id })
        }
        assertIs<TimelineListItem.Single>(items[1]).also {
            assertEquals("summary", it.message.id)
        }
    }

    @Test
    fun assistantWorkGroup_collapsesLatestTurnByDefaultWithStableTurnKey() {
        fun assistant(id: String, seconds: Long): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )

        val items = listOf(assistant("step-1", 0), assistant("summary", 20)).toTimelineListItems()

        assertEquals(2, items.size)
        assertIs<TimelineListItem.AssistantWorkGroup>(items[0]).also {
            assertEquals("assistant-work-turn-1", it.stableKey)
            assertEquals(listOf("step-1"), it.messages.map { message -> message.id })
        }
        assertIs<TimelineListItem.Single>(items[1]).also {
            assertEquals("summary", it.message.id)
        }
    }

    @Test
    fun thinkingRows_areHiddenFromTimelineRendering() {
        val items = listOf(cmd("c1"), thinking("r1"), file("f1")).toTimelineListItems()
        assertEquals(2, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also { assertEquals("c1", it.message.id) }
        assertIs<TimelineListItem.Single>(items[1]).also { assertEquals("f1", it.message.id) }
    }

    @Test
    fun planRows_areRenderedInTimeline() {
        val items = listOf(cmd("c1"), plan("p1"), file("f1")).toTimelineListItems()
        assertEquals(3, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also { assertEquals("c1", it.message.id) }
        assertIs<TimelineListItem.Single>(items[1]).also { assertEquals("p1", it.message.id) }
        assertIs<TimelineListItem.Single>(items[2]).also { assertEquals("f1", it.message.id) }
    }

    @Test
    fun planRows_stayInTimeline_whenAssistantWorkWouldCollapse() {
        val user =
            CodexMessage(
                id = "prompt",
                threadId = "t1",
                role = CodexMessageRole.user,
                kind = CodexMessageKind.chat,
                text = "prompt",
                createdAt = t0,
                turnId = "turn-1",
            )
        fun assistant(id: String, seconds: Long): CodexMessage =
            CodexMessage(
                id = id,
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = id,
                createdAt = t0.plusSeconds(seconds),
                turnId = "turn-1",
            )

        val items =
            listOf(
                user,
                plan("plan-mid"),
                assistant("step-1", 1),
                assistant("summary", 20),
            ).toTimelineListItems()

        assertEquals(4, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also { assertEquals("prompt", it.message.id) }
        assertIs<TimelineListItem.Single>(items[1]).also {
            assertEquals("plan-mid", it.message.id)
            assertEquals(CodexMessageKind.plan, it.message.kind)
        }
        assertIs<TimelineListItem.AssistantWorkGroup>(items[2]).also {
            assertEquals(listOf("step-1"), it.messages.map { message -> message.id })
            assertTrue(it.messages.none { message -> message.kind == CodexMessageKind.plan })
        }
        assertIs<TimelineListItem.Single>(items[3]).also { assertEquals("summary", it.message.id) }
    }

    @Test
    fun transientActivityStatus_reportsStreamingReply() {
        val streaming =
            CodexMessage(
                id = "as",
                threadId = "t1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "streaming",
                createdAt = t0,
                turnId = "turn-1",
                isStreaming = true,
            )

        val status =
            listOf(streaming).deriveTransientActivityStatus(
                isThreadRunning = true,
                activeTurnId = "turn-1",
            )

        assertEquals(TimelineActivityLabel(com.remodex.mobile.R.string.activity_replying), status)
    }

    @Test
    fun transientActivityStatus_derivesToolStates() {
        val checks =
            cmd("compile").copy(
                text = "running > ./gradlew test",
                turnId = "turn-1",
            )
        val diff =
            cmd("diff").copy(
                text = "running > git diff",
                turnId = "turn-1",
            )
        val edit =
            file("edit").copy(
                text = "android/app/src/main/kotlin/MainShell.kt +1 -1",
                turnId = "turn-1",
            )

        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_checks),
            listOf(checks).deriveTransientActivityStatus(true, "turn-1"),
        )
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_changes),
            listOf(diff).deriveTransientActivityStatus(true, "turn-1"),
        )
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_edit_file, "MainShell.kt"),
            listOf(edit).deriveTransientActivityStatus(true, "turn-1"),
        )
    }

    @Test
    fun transientActivityStatus_derivesSearchState() {
        val search =
            cmd("search").copy(
                text = "running > rg citation android",
                turnId = "turn-1",
            )

        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_search),
            listOf(search).deriveTransientActivityStatus(true, "turn-1"),
        )
    }

    @Test
    fun antigravityActiveTurn_collapsesInterleavedCommandsAndFileChangesIntoSingleWorkGroup() {
        val agyThread = "antigravity:desktop:conv-1"
        val turnId = "$agyThread:step:10"
        val user = CodexMessage(
            id = "u1", threadId = agyThread, role = CodexMessageRole.user,
            kind = CodexMessageKind.chat, text = "修复离车续传", createdAt = t0, turnId = turnId,
        )
        val stepsCard = plan("p1").copy(threadId = agyThread, turnId = turnId)
        val c1 = cmd("c1").copy(threadId = agyThread, turnId = turnId)
        val f1 = file("f1").copy(threadId = agyThread, turnId = turnId)
        val c2 = cmd("c2").copy(threadId = agyThread, turnId = turnId)
        val f2 = file("f2").copy(threadId = agyThread, turnId = turnId)
        val streamingReply = CodexMessage(
            id = "a1", threadId = agyThread, role = CodexMessageRole.assistant,
            kind = CodexMessageKind.chat, text = "正在验证单测…", createdAt = t0.plusSeconds(10),
            turnId = turnId, isStreaming = true,
        )

        val items = listOf(user, stepsCard, c1, f1, c2, f2, streamingReply).toTimelineListItems(
            collapseLatestTurn = false,
            activeTurnId = turnId,
        )

        assertEquals(3, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also { assertEquals("u1", it.message.id) }
        assertIs<TimelineListItem.AssistantWorkGroup>(items[1]).also {
            assertEquals(listOf("c1", "f1", "c2", "f2"), it.messages.map { m -> m.id })
        }
        assertIs<TimelineListItem.Single>(items[2]).also { assertEquals("a1", it.message.id) }
    }

    @Test
    fun toTimelineListItems_omitsEmptyStreamingAssistantPlaceholderRows() {
        val user = CodexMessage(
            id = "u1", threadId = "t1", role = CodexMessageRole.user,
            kind = CodexMessageKind.chat, text = "查一下日志", createdAt = t0, turnId = "turn-1",
        )
        val emptyStreaming = CodexMessage(
            id = "a-placeholder", threadId = "t1", role = CodexMessageRole.assistant,
            kind = CodexMessageKind.chat, text = "   ", createdAt = t0.plusSeconds(1),
            turnId = "turn-1", isStreaming = true,
        )
        val emptySettled = CodexMessage(
            id = "a-empty-settled", threadId = "t1", role = CodexMessageRole.assistant,
            kind = CodexMessageKind.chat, text = "", createdAt = t0.plusSeconds(2),
            turnId = "turn-1", isStreaming = false,
        )

        val items = listOf(user, emptyStreaming, emptySettled).toTimelineListItems(
            collapseLatestTurn = false,
            activeTurnId = "turn-1",
        )

        assertEquals(1, items.size)
        assertIs<TimelineListItem.Single>(items.single()).also { assertEquals("u1", it.message.id) }
    }

    @Test
    fun antigravityCompletedTurn_keepsEveryAssistantReplyVisibleAndFoldsOnlySystemWorkSegments() {
        val agyThread = "antigravity:desktop:conv-2"
        val turnId = "$agyThread:step:2141"
        val user = CodexMessage(
            id = "u1", threadId = agyThread, role = CodexMessageRole.user,
            kind = CodexMessageKind.chat, text = "修复问题", createdAt = t0, turnId = turnId,
        )
        val thinking1 = CodexMessage(
            id = "th1", threadId = agyThread, role = CodexMessageRole.system,
            kind = CodexMessageKind.thinking, text = "排查日志", reasoningSummary = mapOf(0 to "排查日志"),
            createdAt = t0.plusSeconds(1), turnId = turnId,
        )
        val c1 = cmd("c1").copy(threadId = agyThread, turnId = turnId)
        val f1 = file("f1").copy(threadId = agyThread, turnId = turnId)
        val mainReply = CodexMessage(
            id = "a-main", threadId = agyThread, role = CodexMessageRole.assistant,
            kind = CodexMessageKind.chat, text = "找到并修复了两个核心原因，已打包发布 fix207。",
            createdAt = t0.plusSeconds(30), turnId = turnId,
        )
        val c2 = cmd("c2").copy(threadId = agyThread, turnId = turnId)
        val followupReply = CodexMessage(
            id = "a-tail", threadId = agyThread, role = CodexMessageRole.assistant,
            kind = CodexMessageKind.chat, text = "目前服务运行正常。",
            createdAt = t0.plusSeconds(40), turnId = turnId,
        )

        val items = listOf(user, thinking1, c1, f1, mainReply, c2, followupReply).toTimelineListItems(
            collapseLatestTurn = true,
        )

        assertEquals(5, items.size)
        assertIs<TimelineListItem.Single>(items[0]).also { assertEquals("u1", it.message.id) }
        assertIs<TimelineListItem.AssistantWorkGroup>(items[1]).also {
            assertEquals(listOf("th1", "c1", "f1"), it.messages.map { m -> m.id })
            assertFalse(it.showDuration)
        }
        assertIs<TimelineListItem.Single>(items[2]).also { assertEquals("a-main", it.message.id) }
        assertIs<TimelineListItem.AssistantWorkGroup>(items[3]).also {
            assertEquals(listOf("c2"), it.messages.map { m -> m.id })
            assertTrue(it.showDuration)
        }
        assertIs<TimelineListItem.Single>(items[4]).also { assertEquals("a-tail", it.message.id) }
    }

    @Test
    fun transientActivityStatus_derivesContextCompactionAndClearsAfterCompletion() {
        val compactingCodex =
            cmd("compact-codex").copy(
                text = "running> Context compaction",
                turnId = "turn-1",
            )
        val compactingAgyCmd =
            cmd("compact-agy").copy(
                itemId = "turn-1:step:4:compact",
                text = "running> 正在压缩上下文…",
                turnId = "turn-1",
            )
        val compactingAgyNote =
            CodexMessage(
                id = "compact-agy-note",
                threadId = "antigravity:desktop:c1",
                role = CodexMessageRole.system,
                kind = CodexMessageKind.thinking,
                text = "正在压缩上下文…",
                reasoningSummary = mapOf(0 to "正在压缩上下文…"),
                createdAt = t0.plusSeconds(1),
                turnId = "turn-1",
                itemId = "turn-1:step:4:compact:note",
            )
        val blankAssistantPlaceholder =
            CodexMessage(
                id = "placeholder-1",
                threadId = "antigravity:desktop:c1",
                role = CodexMessageRole.assistant,
                kind = CodexMessageKind.chat,
                text = "",
                createdAt = t0.plusSeconds(2),
                turnId = "turn-1",
                isStreaming = true,
            )

        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_compacting),
            listOf(compactingCodex, blankAssistantPlaceholder).deriveTransientActivityStatus(true, "turn-1"),
        )
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_compacting),
            listOf(compactingAgyCmd).deriveTransientActivityStatus(true, "turn-1"),
        )
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_compacting),
            listOf(compactingAgyCmd, compactingAgyNote, blankAssistantPlaceholder)
                .deriveTransientActivityStatus(true, "turn-1"),
        )
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_compacting),
            emptyList<CodexMessage>().deriveTransientActivityStatus(false, null, isCompactingContext = true),
        )

        val settledAgyCmd = compactingAgyCmd.copy(text = "completed> 已压缩上下文")
        val settledCodex = compactingCodex.copy(text = "Context compacted")
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.activity_working),
            listOf(settledCodex).deriveTransientActivityStatus(true, "turn-1"),
        )
        assertEquals(
            TimelineActivityLabel(com.remodex.mobile.R.string.turn_top_bar_thinking),
            listOf(settledAgyCmd, compactingAgyNote).deriveTransientActivityStatus(true, "turn-1"),
        )
    }
}
