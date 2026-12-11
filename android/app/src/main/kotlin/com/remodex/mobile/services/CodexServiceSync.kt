package com.remodex.mobile.services

import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.CodexThreadSyncState
import com.remodex.mobile.data.ThreadListSync
import com.remodex.mobile.core.error.CodexServiceError
import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock

/**
 * Mirrors [CodexService+Sync.swift](../../../../../../../../CodexMobile/CodexMobile/Services/CodexService+Sync.swift).
 */
internal suspend fun CodexService.refreshThreadsInternal(
    deletedOnHost: String? = null,
    expectedGeneration: Long = connectionGeneration,
) = threadRefreshMutex.withLock {
    if (!sessionReady || expectedGeneration != connectionGeneration) return@withLock
    val connection = webSocket
    val device = resolvedMacScopedPersistenceDeviceId()
    val beforeFetch = _threads.value
    val sidebarRequest = codexSidebar.begin(device)
    var deletionScope: String? = null
    var sidebarSnapshot: com.remodex.mobile.core.model.CodexSidebarState? = null
    val statusSnapshot = synchronized(runningTurnStateLock) { threadStatusRefreshGuard.begin() }
    try {
        val locallyDeleted = loadScopedLocallyDeletedThreadIds()
        val locallyArchived = loadScopedLocallyArchivedThreadIds()
        val fetched =
            try { ThreadListSync.fetchSnapshot(this).also { sidebarSnapshot = it.sidebar; deletionScope = it.deletionScope }.threads }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val rpc = (error as? CodexServiceError.RpcFailure)?.rpcError
                val diagnostic = "operation=thread/list stage=refresh attempt=1 code=${rpc?.code ?: "unknown"} rpcData=${rpc?.data}\n${error.stackTraceToString()}"
                Log.e("RemodexThreadSync", diagnostic)
                try {
                    File(appContext.filesDir, "last-thread-sync-error.txt").writeText(
                        if (diagnostic.length > 32_000) diagnostic.take(32_000) + "\n[diagnostic truncated]" else diagnostic,
                    )
                } catch (secondary: Exception) {
                    error.addSuppressed(secondary)
                    Log.e("RemodexThreadSync", "Failed to persist refresh diagnostic", error)
                }
                throw error
            }
                .filter { it.id !in locallyDeleted }

        currentCoroutineContext().ensureActive()
        if (!sessionReady || webSocket !== connection || resolvedMacScopedPersistenceDeviceId() != device) return@withLock
        for (thread in fetched) {
            if (thread.id in locallyArchived && thread.syncState == CodexThreadSyncState.live)
                setScopedLocallyArchivedThreadId(thread.id, false)
        }
        val previousById = _threads.value.associateBy { it.id }
        val serverThreads = fetched.map { incoming -> applyAuthoritativeProjectPathToServerThread(incoming) }
        val activeThreadCatchUp = mutableSetOf<String>()
        synchronized(runningTurnStateLock) {
            for (thread in serverThreads) {
                if (thread.syncState != CodexThreadSyncState.live || !threadStatusRefreshGuard.accepts(statusSnapshot, thread.id)) continue
                when (thread.runtimeStatus) {
                    com.remodex.mobile.core.model.ThreadRuntimeStatus.Active -> {
                        if (thread.id !in _runningTurnIdByThread.value) {
                            noteProtectedRunningFallback(thread.id, true)
                        }
                    }
                    com.remodex.mobile.core.model.ThreadRuntimeStatus.Idle,
                    com.remodex.mobile.core.model.ThreadRuntimeStatus.SystemError -> {
                        // An outgoing turn/start may not have reached the server yet.
                        val hasPendingSend = messageTimelineStore.messagesByThread.value[thread.id].orEmpty().any {
                            it.deliveryState == com.remodex.mobile.core.model.CodexMessageDeliveryState.pending
                        }
                        if (!hasPendingSend && (thread.id in _runningTurnIdByThread.value || thread.id in _protectedRunningFallbackThreadIds.value)) {
                            noteTurnFinished(thread.id)
                        }
                    }
                    com.remodex.mobile.core.model.ThreadRuntimeStatus.NotLoaded -> {
                        if (thread.id.startsWith("antigravity:")) noteProtectedRunningFallback(thread.id, false)
                    }
                    else -> Unit
                }
            }
        }
        val activeId = _activeThreadId.value
        for (thread in serverThreads) {
            val prev = previousById[thread.id] ?: continue
            val advancedUpdatedAt = thread.updatedAt != null && (prev.updatedAt == null || thread.updatedAt.isAfter(prev.updatedAt))
            val statusChanged = prev.runtimeStatus != thread.runtimeStatus
            if (!advancedUpdatedAt && !statusChanged) continue
            if (thread.id != activeId) {
                hydratedThreadIds.remove(thread.id)
            } else if (thread.id.startsWith("antigravity:") &&
                thread.runtimeStatus != com.remodex.mobile.core.model.ThreadRuntimeStatus.Active &&
                (advancedUpdatedAt || prev.runtimeStatus == com.remodex.mobile.core.model.ThreadRuntimeStatus.Active)) {
                activeThreadCatchUp.add(thread.id)
            }
        }
        val preserveLocalThreadIds =
            (
                setOfNotNull(_activeThreadId.value?.trim()?.takeIf { it.isNotEmpty() }) +
                    _runningTurnIdByThread.value.keys +
                    _protectedRunningFallbackThreadIds.value
            ).filter { it !in locallyDeleted && it !in locallyArchived }.toSet()
        val observedMissing = catalogVerifier.observe(deletionScope, serverThreads)
        val merged =
            mergeFetchedThreadsPreservingLocalRows(
                fetched = serverThreads,
                previous = _threads.value,
                preserveLocalThreadIds = (preserveLocalThreadIds + observedMissing).filterNot { it == deletedOnHost }.toSet(),
                beforeFetch = beforeFetch,
            )
        publishThreads(merged)
        catalogVerifier.checkMissing(this, observedMissing)
        sidebarSnapshot?.let { codexSidebar.apply(sidebarRequest, it) }
        for (tid in activeThreadCatchUp) {
            scheduleAuthoritativeAntigravityCatchUp(tid)
        }

    } finally {
        codexSidebar.finish(sidebarRequest)
        synchronized(runningTurnStateLock) { threadStatusRefreshGuard.finish(statusSnapshot) }
    }
}

internal fun CodexService.publishThreads(threads: List<CodexThread>) {
    if (supportsSettingsSync) for (row in threads) row.runtimeSettings?.let {
        threadRuntimeSelection.confirm(row.id, ThreadModelSelection(row.model, row.reasoningEffort), it)
    }
    _threads.value = threads
    syncActiveThreadRuntimeSelection()
    if (isApplyingMacScopedState) return
    val device = resolvedMacScopedPersistenceDeviceId()
    if (device != null) {
        macScopedSessionStore.saveCachedThreads(device, threads)
    } else {
        sessionPersistence.saveCachedThreads(threads)
    }
}

internal fun mergeFetchedThreadsPreservingLocalRows(
    fetched: List<CodexThread>,
    previous: List<CodexThread>,
    preserveLocalThreadIds: Set<String>,
    beforeFetch: List<CodexThread> = previous,
): List<CodexThread> {
    val previousById = previous.associateBy { it.id }
    val initialById = if (beforeFetch === previous) previousById else beforeFetch.associateBy { it.id }
    val merged = fetched.map { incoming ->
        val current = previousById[incoming.id] ?: return@map incoming
        val initial = initialById[incoming.id]
        val row = incoming.withMissingDisplayFieldsFrom(current)
        // A rename or detail refresh can arrive while the paged list is in flight.
        // Protect only that change, never pin a title across later refreshes.
        if (initial?.name != current.name || initial?.title != current.title) {
            row.copy(name = current.name, title = current.title)
        } else {
            row
        }
    }
    val mergedIds = merged.mapTo(mutableSetOf()) { it.id }
    val preserved =
        preserveLocalThreadIds.mapNotNull { id ->
            previousById[id]
                ?.takeIf { it.syncState == CodexThreadSyncState.live && it.id !in mergedIds }
        }
    if (preserved.isEmpty()) return merged
    return sortThreadsForBridge(merged + preserved)
}
