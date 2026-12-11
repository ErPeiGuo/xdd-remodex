package com.remodex.mobile.ui.sidebar

import com.remodex.mobile.core.model.CodexThread
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionProjectIndexTest {
    @Test fun projectDirectoryAnchorsDoNotDependOnConversationCounts() {
        val threads = (0..7).map { CodexThread(id = "thread-$it", cwd = if (it < 6) "/a/demo" else "/b/demo") }
        val entries = projectIndexEntries(SidebarThreadGrouping.makeGroups(threads))
        assertEquals(listOf(0, 1), entries.map { it.row })
        assertEquals(setOf("/a/demo", "/b/demo"), entries.map { it.path }.toSet())
    }

    @Test fun homeUsesServerOrderAndLabelsFallbackSeparately() {
        val rows = (1..5).map { CodexThread(id = it.toString(), updatedAt = Instant.ofEpochSecond(it.toLong())) }
        val groups = sidebarHomeGroups(rows, listOf("2"), listOf("1", "4", "2", "3"), setOf("3"))
        assertEquals(listOf(listOf("3"), listOf("2"), listOf("1", "4")), groups.map { it.threads.map(CodexThread::id) })
        val fallback = sidebarHomeGroups(rows, emptyList(), listOf("missing"), emptySet()).single()
        assertEquals(SidebarThreadGroupKind.Updated, fallback.kind)
        assertEquals(listOf("5", "4", "3", "2", "1"), fallback.threads.map(CodexThread::id))
    }

    @Test fun similarlyNamedProjectsHaveDistinctShortLabels() {
        val anchors = listOf("Project-01","Project-05","Project-08","Project-12").mapIndexed { row,name ->
            ProjectAnchor(name,name,"/qa/$name",row)
        }
        assertEquals(listOf("01","05","08","12"), projectIndexLabels(anchors))
    }

    @Test fun agyUsesSharedPinnedRecentAndWorkingGroups() {
        val ids = listOf("antigravity:running", "antigravity:pinned", "antigravity:recent", "codex:recent", "antigravity:unvisited")
        val rows = ids.map { CodexThread(it, title = "Same title", updatedAt = Instant.ofEpochSecond(999)) }
        val groups = sidebarHomeGroups(rows, listOf(ids[1]), listOf(ids[0], ids[2], ids[3], ids[1]), setOf(ids[0]))
        assertEquals(listOf(SidebarThreadGroupKind.Working, SidebarThreadGroupKind.Pinned, SidebarThreadGroupKind.Recent), groups.map { it.kind })
        assertEquals(ids.take(4), groups.flatMap { it.threads }.map { it.id })
        // Finishing and unpinning restores each chat to its real place in recents.
        val idle = sidebarHomeGroups(rows, emptyList(), listOf(ids[0], ids[2], ids[3], ids[1]), emptySet())
        assertEquals(listOf(ids[0], ids[2], ids[3], ids[1]), idle.single().threads.map { it.id })
        assertEquals(SidebarThreadGroupKind.Recent, idle.single().kind)
    }

    @Test fun agyVisitsShareFirstPageWithCodexWithoutTreatingUpdatesAsVisits() {
        val ids = listOf("codex-0", "antigravity:desktop:0", "codex-1", "codex-2", "antigravity:desktop:1", "codex-3")
        val rows = ids.mapIndexed { i, id -> CodexThread(id, recencyAt = Instant.ofEpochSecond(100L - i), updatedAt = Instant.ofEpochSecond(i.toLong())) }
        val unvisited = CodexThread("antigravity:desktop:unvisited", updatedAt = Instant.ofEpochSecond(1000))
        val groups = sidebarHomeGroups(rows + unvisited, emptyList(), ids, emptySet())
        assertEquals(ids, groups.single().threads.map { it.id })
        val preview = SidebarThreadGrouping.applyGroupLimit(groups, 5).single()
        assertEquals(ids.take(5), preview.visibleThreads.map { it.id })
        assertEquals(1, preview.hiddenCount)
    }

    @Test fun openCodeActivityFallbackDoesNotBecomeAnAgyVisit() {
        val rows = listOf(CodexThread("codex"), CodexThread("opencode:unvisited"), CodexThread("antigravity:unvisited"))
        val groups = sidebarHomeGroups(rows, emptyList(), listOf("codex"), emptySet())
        assertEquals(listOf(SidebarThreadGroupKind.Recent, SidebarThreadGroupKind.Updated), groups.map { it.kind })
        assertEquals(listOf(listOf("codex"), listOf("opencode:unvisited")), groups.map { it.threads.map(CodexThread::id) })
    }

    @Test fun flutterFlingArrivesAtItsDeclaredDistanceWithoutChangingDirection() {
        val forward = PrismClampingMotion(1600.0)
        val reverse = PrismClampingMotion(-1600.0)
        assertEquals(0.0, forward.position(0.0), 0.00001)
        assertEquals(forward.distance, forward.position(forward.duration), 0.00001)
        assertEquals(-forward.distance, reverse.distance, 0.00001)
        assertEquals(0.0, reverse.velocity(reverse.duration), 0.00001)
    }
}
