package com.remodex.mobile.ui.agent

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.services.threadForkParams
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageActionsTest {
    private val reply = CodexMessage(
        id = "reply", threadId = "chat", role = CodexMessageRole.assistant,
        text = "Answer", createdAt = Instant.EPOCH, turnId = "first-turn",
    )

    @Test fun middleChunkCopiesWholeMessageAndTargetsItsOriginalTurn() {
        val longReply = reply.copy(text = "Paragraph with **markdown** and a link.\n\n".repeat(300))
        val chunks = listOf(longReply).toTimelineListItems().filterIsInstance<TimelineListItem.MessageChunk>()
        assertTrue(chunks.size >= 3)
        val source = requireNotNull(chunks[1].actionMessage())
        assertEquals(longReply.text, source.actionText())
        assertEquals("first-turn", source.forkPoint()?.turnId)
        assertEquals(240, source.forkPoint()?.preview?.length)
    }

    @Test fun copyUsesVisibleTextAndPreservesCodeFormatting() {
        val code = "Answer\n\n```kt\n    val a = 1\n```"
        val quoted = reply.copy(text = "$code\n<oai-mem-citation>hidden</oai-mem-citation>")
        assertEquals(code, quoted.actionText().trimEnd())
        assertEquals(code, quoted.forkPoint()?.preview)
        val user = reply.copy(role = CodexMessageRole.user, text = "  keep  spaces\n")
        assertEquals(user.text, user.actionText())
        assertNull(user.forkPoint())
    }

    @Test fun intermediateUpdatesAreNotTurnBoundaries() {
        val progress = reply.copy(id = "progress", text = "working")
        val next = reply.copy(id = "later", turnId = "second-turn")
        val replies = finalRepliesByTurn(listOf(progress, reply, next))
        assertEquals(mapOf("first-turn" to "reply", "second-turn" to "later"), replies)
    }

    @Test fun skipStreamingAndToolRows() {
        for (item in listOf(reply.copy(isStreaming = true), reply.copy(role = CodexMessageRole.system),
            reply.copy(kind = CodexMessageKind.commandExecution))) {
            assertNull(TimelineListItem.Single(item).actionMessage())
            assertNull(item.forkPoint())
        }
    }

    @Test fun nonNativeOrMissingTurnStillAllowsCopyOnly() {
        for (item in listOf(reply.copy(turnId = null), reply.copy(turnId = "ipc-turn-123"),
            reply.copy(threadId = "antigravity:other"), reply.copy(threadId = "opencode:other"))) {
            assertEquals("Answer", TimelineListItem.Single(item).actionMessage()?.actionText())
            assertNull(item.forkPoint())
        }
    }

    @Test fun branchIncludesChosenTurnAndWholeThreadCommandOmitsBoundary() {
        val target = mapOf("threadId" to JSONValue.Str("chat"))
        assertEquals(target, threadForkParams("chat", null).map)
        val chosen = requireNotNull(reply.forkPoint())
        assertEquals(target + ("lastTurnId" to JSONValue.Str("first-turn")), threadForkParams("chat", chosen.turnId).map)
        for (invalid in listOf(" ", "ipc-turn-local")) {
            assertFailsWith<CodexServiceError.InvalidInput> { threadForkParams("chat", invalid) }
        }
    }
}
