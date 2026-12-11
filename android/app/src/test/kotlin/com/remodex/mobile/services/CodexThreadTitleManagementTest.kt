package com.remodex.mobile.services

import com.remodex.mobile.core.model.CodexThread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest

class CodexThreadTitleManagementTest {
    @Test
    fun fallbackThreadTitle_usesFirstFourCleanWordsAndCapitalizes() {
        assertEquals("Fix broken login flow", fallbackThreadTitle(" fix broken login flow today "))
        assertEquals("Image request", fallbackThreadTitle("Image request"))
    }

    @Test
    fun automaticThreadTitleSeedCandidate_usesAttachmentOnlyFallback() {
        val seed =
            automaticThreadTitleSeedCandidate(
                userInput = "   ",
                hasAttachments = true,
                thread = CodexThread(id = "thread-1", title = "Conversation"),
                hasExistingUserChatMessage = false,
            )

        assertEquals("Image request", seed)
    }

    @Test
    fun automaticThreadTitleSeedCandidate_skipsThreadWithExistingUserMessage() {
        val seed =
            automaticThreadTitleSeedCandidate(
                userInput = "Fix login",
                hasAttachments = false,
                thread = CodexThread(id = "thread-1", title = "Conversation"),
                hasExistingUserChatMessage = true,
            )

        assertNull(seed)
    }

    @Test
    fun automaticTitle_replacesGenericConversation() {
        val result =
            applyAutomaticThreadTitleSnapshot(
                list = listOf(CodexThread(id = "thread-1", title = "Conversation")),
                threadId = "thread-1",
                title = "Fix broken login flow",
                allowedCurrentTitles = setOf("Conversation", "Fix broken login flow"),
            )

        assertTrue(result.applied)
        assertEquals("Fix broken login flow", result.threads.single().displayTitle)
    }

    @Test
    fun generatedTitle_replacesPreviousFallbackOnlyWhenStillAllowed() {
        val result =
            applyAutomaticThreadTitleSnapshot(
                list = listOf(CodexThread(id = "thread-1", title = "Fix broken login flow", name = "Fix broken login flow")),
                threadId = "thread-1",
                title = "Login flow fix",
                allowedCurrentTitles = setOf("Conversation", "Fix broken login flow"),
            )

        assertTrue(result.applied)
        assertEquals("Login flow fix", result.threads.single().displayTitle)
    }

    @Test
    fun generatedTitle_doesNotOverwriteManualRename() {
        val result =
            applyAutomaticThreadTitleSnapshot(
                list = listOf(CodexThread(id = "thread-1", title = "Manual Rename", name = "Manual Rename")),
                threadId = "thread-1",
                title = "Generated title",
                allowedCurrentTitles = setOf("Conversation", "Fix broken login flow"),
            )

        assertFalse(result.applied)
        assertEquals("Manual Rename", result.threads.single().displayTitle)
    }

    @Test
    fun rejectedPhoneRenameLeavesCachedServerNameUntouched() = runTest {
        // Same RPC test seam as MissingSendTargetTest, without a real account or Android Keystore.
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val service = type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, CodexService::class.java) as CodexService
        val rows = MutableStateFlow(listOf(CodexThread(id = "t", name = "Desktop")))
        service.setReplayTestField("_threads", rows)
        val failure = java.io.IOException("rename rejected")
        service.testRpcRequestHandler = { method, params ->
            assertEquals("thread/name/set", method)
            assertEquals("Phone", params?.objectValue?.get("name")?.stringValue)
            assertEquals("Desktop", rows.value.single().name)
            throw failure
        }
        assertSame(failure, assertFailsWith<java.io.IOException> { service.renameThreadInternal("t", " Phone ") })
        assertEquals("Desktop", rows.value.single().name)
    }

    @Test
    fun listAfterResumeKeepsDesktopRename() {
        val cached = CodexThread(id = "t", name = "Old", title = "Old")
        val server = CodexThread(id = "t", name = "Desktop")
        val fromList = mergeFetchedThreadsPreservingLocalRows(listOf(server), listOf(cached), emptySet())
        assertEquals("Desktop", fromList.single().displayTitle)
        var rows = listOf(cached)
        repeat(3) {
            rows = upsertThreadRow(rows, server)
            assertEquals("Desktop", rows.single().displayTitle)
            rows = mergeFetchedThreadsPreservingLocalRows(listOf(server), rows, setOf("t"))
            assertEquals("Desktop", rows.single().displayTitle)
        }
    }

    @Test
    fun listAndDetailsAcceptServerTitleWithoutName() {
        val previous = listOf(CodexThread(id = "t", title = "Phone", name = "Phone"))
        val incoming = CodexThread(id = "t", title = "Desktop")
        assertEquals("Desktop", upsertThreadRow(previous, incoming).single().displayTitle)
        assertEquals("Desktop", mergeFetchedThreadsPreservingLocalRows(
            listOf(incoming), previous, emptySet(),
        ).single().displayTitle)
    }

    @Test
    fun listKeepsNameForIncompleteRowsOnly() {
        val previous = listOf(CodexThread(id = "t", name = "Phone"))
        for (title in listOf(null, "Conversation", "New Thread")) {
            val row = CodexThread(id = "t", title = title)
            assertEquals("Phone", mergeFetchedThreadsPreservingLocalRows(
                listOf(row), previous, emptySet(),
            ).single().displayTitle)
        }
    }

    @Test
    fun delayedListCannotUndoRenameButNextListCanUpdateIt() {
        val old = listOf(CodexThread(id = "t", name = "Old"))
        val renamed = listOf(CodexThread(id = "t", name = "Desktop"))
        val refreshed = mergeFetchedThreadsPreservingLocalRows(
            old, renamed, emptySet(), beforeFetch = old,
        )
        assertEquals("Desktop", refreshed.single().displayTitle)
        val latest = listOf(CodexThread(id = "t", name = "Updated again"))
        assertEquals("Updated again", mergeFetchedThreadsPreservingLocalRows(
            latest, refreshed, emptySet(),
        ).single().displayTitle)
    }
}
