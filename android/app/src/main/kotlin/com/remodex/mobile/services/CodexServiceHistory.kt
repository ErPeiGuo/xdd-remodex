package com.remodex.mobile.services

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.ContextWindowUsageCodec
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.ThreadHistoryPaginationState
import com.remodex.mobile.core.model.isExplicitServerThreadMissing
import com.remodex.mobile.data.ThreadHistoryDecoder
import com.remodex.mobile.data.RunningThreadRefreshPolicy
import com.remodex.mobile.data.ThreadTurnRecovery
import com.remodex.mobile.data.ThreadTurnRecoveryAction
import com.remodex.mobile.data.ThreadTurnSnapshot
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Mirrors [CodexService+History.swift](../../../../../../../../CodexMobile/CodexMobile/Services/CodexService+History.swift).
 */
internal suspend fun CodexService.syncThreadHistoryInternal(
    threadId: String,
    force: Boolean,
    replaceInFlight: Boolean = false,
    resetFromServer: Boolean = false,
) {
    if (!sessionReady) return
    val tid = threadId.trim().ifEmpty { return }
    val cacheTrimmed = tid in messageTimelineStore.trimmedHistoryThreads
    val cacheEpoch = messageTimelineStore.historyCacheEpochs[tid]
    if (!force && !cacheTrimmed && hydratedThreadIds.contains(tid)) return
    val generation = connectionGeneration
    val ticket = loadingHistory.begin(tid, replaceInFlight) ?: return
    val replacement = sourceReplacements[tid]
    val reversion = historyReversions[tid]
    val existingConfirmedKeys = messagesByThread.value[tid].orEmpty().mapNotNull { m ->
        if (m.deliveryState != com.remodex.mobile.core.model.CodexMessageDeliveryState.confirmed || m.isStreaming) return@mapNotNull null
        val tId = m.turnId?.takeIf { it.isNotBlank() && !it.startsWith("ipc-turn-") } ?: return@mapNotNull null
        val iId = m.itemId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        tId to iId
    }.toSet()
    fun requireCurrentRequest() {
        requireHistoryConnection(generation)
        loadingHistory.requireCurrent(tid, ticket)
        if (messageTimelineStore.historyCacheEpochs[tid] != cacheEpoch) throw kotlinx.coroutines.CancellationException("History cache window changed")
        if (historyReversions[tid] !== reversion) throw kotlinx.coroutines.CancellationException("History was reverted")
    }
    val sidebarRequest = codexSidebar.begin(resolvedMacScopedPersistenceDeviceId())
    var activityRevision: String? = null
    var stage = "thread/read metadata"
    _olderHistoryErrorByThread.value = _olderHistoryErrorByThread.value - tid
    val refreshServerSnapshot = resetFromServer
    try {
        val metadata = fetchThreadMetadata(tid, forceRefresh = false) { method, params ->
            readInitialThreadRpc(tid, method, params, ::sendRequestImpl).also { response ->
                requireCurrentRequest()
                val receipt = com.remodex.mobile.core.model.CodexThreadReadState.decode(response.result?.objectValue?.get("readState"))
                activityRevision = receipt?.revision
                codexSidebar.receipt(resolvedMacScopedPersistenceDeviceId(), tid, receipt, sidebarRequest)
            }
        }
        requireCurrentRequest()
        val decoded = CodexThread.fromJsonObject(jsonObjectFromRpc(metadata))
        publishThreads(upsertThreadRow(_threads.value, applyPersistedThreadRename(applyAuthoritativeProjectPathToServerThread(decoded))))
        stage = "thread/items/list initial"
        suspend fun readRecent() = fetchRecentThreadHistory(tid, forceRefresh = refreshServerSnapshot) { method, params ->
            requireCurrentRequest()
            readInitialThreadRpc(tid, method, params, ::sendRequestImpl).also { requireCurrentRequest() }
        }
        var page = readRecent()
        if (replacement != null && reversion == null && messagesByThread.value[tid].orEmpty().isNotEmpty()) {
            // The desktop can announce a source change before its canonical rows become readable.
            for (waitMillis in listOf(150L, 450L)) {
                if (page.turns.isNotEmpty() || page.nextCursor != null) break
                kotlinx.coroutines.delay(waitMillis)
                requireCurrentRequest()
                page = readRecent()
            }
            if (page.turns.isEmpty() && page.nextCursor == null) {
                throw CodexServiceError.InvalidResponse("thread/replaced: canonical history still empty after 3 reads; cached messages retained")
            }
        }
        stage = "initial history decode/merge"
        val threadObject = page.threadObject(metadata.map)
        val messages = ThreadHistoryDecoder.decodeFromThreadRead(tid, threadObject)
        requireCurrentRequest()
        val oldestPageKey = page.turns.firstOrNull()?.objectValue?.let { turnObj ->
            val tId = turnObj["id"]?.stringValue?.takeIf { it.isNotBlank() }
            val iId = turnObj["items"]?.arrayValue?.firstOrNull()?.objectValue?.get("id")?.stringValue?.takeIf { it.isNotBlank() }
            if (tId != null && iId != null) tId to iId else null
        }
        val hasOlderLocalRowsOutsidePage = existingConfirmedKeys.any { it !in page.itemKeys }
        val hasDiscontinuousGap =
            page.itemPage &&
                page.nextCursor != null &&
                replacement == null &&
                reversion == null &&
                hasOlderLocalRowsOutsidePage &&
                (oldestPageKey == null || oldestPageKey !in existingConfirmedKeys)
        val shouldReplaceConfirmedCache =
            (resetFromServer || hasDiscontinuousGap) && replacement == null && reversion == null
        if (reversion != null) messageTimelineStore.replaceRevertedHistory(tid, messages, reversion, ::requireCurrentRequest)
        else if (shouldReplaceConfirmedCache && messages.isNotEmpty()) {
            // Manual refresh or a discontinuous local cache must rebuild cleanly from the
            // latest authoritative server window (preserving pending/streaming live rows)
            // instead of retaining stale/out-of-order confirmed cache rows.
            messageTimelineStore.replaceDiscontinuousHistory(tid, messages, ::requireCurrentRequest)
        } else if (messages.isNotEmpty()) messageTimelineStore.mergeThreadHistory(
            tid, messages, isItemPage = page.itemPage, requireCurrentRequest = ::requireCurrentRequest,
        )
        requireCurrentRequest()
        // For item-paginated threads, synthetic turn wrappers from thread/items/list omit turn status;
        // inspect only metadata.map so explicit active runtime status still restores without misreading idle turns.
        rehydrateRunningTurnFromThreadRead(tid, if (page.itemPage) metadata.map else threadObject)
        if (tid.startsWith("antigravity:") &&
            decoded.runtimeStatus == com.remodex.mobile.core.model.ThreadRuntimeStatus.Idle &&
            messagesByThread.value[tid].orEmpty().none { it.deliveryState == com.remodex.mobile.core.model.CodexMessageDeliveryState.pending } &&
            (tid in _runningTurnIdByThread.value ||
                tid in _protectedRunningFallbackThreadIds.value ||
                messagesByThread.value[tid].orEmpty().any { it.isStreaming })) {
            noteTurnFinished(tid)
        }
        ContextWindowUsageCodec.decodeFromThreadReadThreadObject(threadObject)?.let { applyLiveContextWindowUsage(tid, it) }
        markThreadHistoryPage(
            tid,
            page,
            messages.firstOrNull()?.turnId,
            messages.firstOrNull()?.id,
            initialLoad = true,
            activityRevision = activityRevision,
            resetCursor = cacheTrimmed || replacement != null || reversion != null || shouldReplaceConfirmedCache,
        )
        messageTimelineStore.trimmedHistoryThreads.remove(tid)
        if (reversion != null) historyReversions.computeIfPresent(tid) { _, current -> if (current === reversion) null else current }
        if (replacement != null) sourceReplacements.remove(tid, replacement)
        if (!sourceReplacements.containsKey(tid) && !historyReversions.containsKey(tid)) hydratedThreadIds.add(tid)

    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!sessionReady || connectionGeneration != generation || !loadingHistory.isCurrent(tid, ticket)) {
            throw kotlinx.coroutines.CancellationException("Replaced history request failed at $stage").apply { initCause(e) }
        }
        if (e is ThreadAwaitingFirstMessage) {
            if (reversion != null) {
                messageTimelineStore.replaceRevertedHistory(tid, emptyList(), reversion, ::requireCurrentRequest)
                historyReversions.computeIfPresent(tid) { _, current -> if (current === reversion) null else current }
            }
            logAwaitingHistory(tid, e)
            // Acknowledge this open/refresh without consuming an older cursor or caching
            // the thread as hydrated. A subsequent selection can fetch the actual first page.
            hydratedThreadIds.remove(tid)
            val revision = historyLoadRevision.incrementAndGet()
            _threadHistoryPaginationByThread.update { pages ->
                val previous = pages[tid] ?: ThreadHistoryPaginationState()
                pages + (tid to previous.copy(initialTurnsLoaded = true, initialLoadRevision = revision, waitingForFirstMessage = true))
            }
            return
        }
        // A concurrent history refresh must not dismiss an open composer with unsent input.
        if (_activeThreadId.value != tid && e is CodexServiceError.RpcFailure && e.rpcError.isExplicitServerThreadMissing()) {
            handleMissingThread(tid)
        }
        recordThreadHistoryFailure(tid, stage, e)
        throw e
    } finally {
        codexSidebar.finish(sidebarRequest)
        loadingHistory.finish(tid, ticket)
    }
}

internal fun CodexService.recheckDeferredHistoryAfterTurn(threadId: String) {
    if (activeThreadId.value != threadId) return
    if (_threadHistoryPaginationByThread.value[threadId]?.waitingForFirstMessage != true &&
        threadId !in loadingHistory.activeThreadIds.value) return
    val generation = connectionGeneration
    scope.launch {
        loadingHistory.activeThreadIds.first { threadId !in it }
        if (!sessionReady || connectionGeneration != generation || activeThreadId.value != threadId ||
            _threadHistoryPaginationByThread.value[threadId]?.waitingForFirstMessage != true) return@launch
        try {
            syncThreadHistoryInternal(threadId, force = false)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The history loader already recorded the failed stage and original cause.
        }
    }
}

private fun CodexService.requireHistoryConnection(generation: Long) {
    if (!sessionReady || connectionGeneration != generation) throw kotlinx.coroutines.CancellationException("History request belongs to a replaced connection")
}

internal fun CodexService.rehydrateRunningTurnFromThreadRead(
    threadId: String,
    threadObject: Map<String, JSONValue>,
) {
    val tid = threadId.trim().ifEmpty { return }
    val snapshot = ThreadTurnSnapshot.fromThreadObject(threadObject)
    when (val action = ThreadTurnRecovery.actionFor(snapshot)) {
        is ThreadTurnRecoveryAction.Running -> noteTurnStarted(tid, action.turnId)
        ThreadTurnRecoveryAction.ProtectedFallback -> noteProtectedRunningFallback(tid, true)
        ThreadTurnRecoveryAction.Idle -> {
            // Avoid clearing local live state from a stale thread/read response. Reconnect resets local
            // running state first, so absence here naturally means "nothing to restore".
        }
    }
}

internal suspend fun CodexService.loadOlderThreadHistoryInternal(threadId: String) {
    if (!sessionReady) return
    val tid = threadId.trim().ifEmpty { return }
    val generation = connectionGeneration
    if (tid in messageTimelineStore.trimmedHistoryThreads && tid in loadingHistory.activeThreadIds.value) {
        loadingHistory.activeThreadIds.first { tid !in it }
        requireHistoryConnection(generation)
    }
    if (tid in messageTimelineStore.trimmedHistoryThreads) syncThreadHistoryInternal(tid, force = true)
    val pageState = _threadHistoryPaginationByThread.value[tid]
    if (pageState?.initialTurnsLoaded != true) {
        syncThreadHistoryInternal(tid, force = true)
        return
    }
    val gapCursor = pageState.recentGapCursor
    val cursor = gapCursor ?: pageState.olderCursor ?: return
    if (cursor == JSONValue.Null || (gapCursor == null && pageState.hasAuthoritativeLocalHistoryStart)) return
    while (true) {
        val loading = _loadingOlderHistoryThreadIds.value
        if (tid in loading) return
        if (_loadingOlderHistoryThreadIds.compareAndSet(loading, loading + tid)) break
    }
    _olderHistoryErrorByThread.value = _olderHistoryErrorByThread.value - tid
    fun requireCurrentOlderPage() {
        requireHistoryConnection(generation)
        if (_threadHistoryPaginationByThread.value[tid] !== pageState) {
            throw kotlinx.coroutines.CancellationException("Older history page superseded by refresh")
        }
    }
    var stage = if (pageState.usesItemPagination) "thread/items/list older" else "thread/turns/list older"
    try {
        val page = if (pageState.usesItemPagination) fetchThreadItemPage(tid, cursor) { method, params -> sendRequestImpl(method, params) }
            else fetchThreadHistoryPage(tid, cursor) { method, params -> sendRequestImpl(method, params) }
        requireCurrentOlderPage()
        stage = "older history decode/merge"
        val messages = ThreadHistoryDecoder.decodeFromThreadRead(tid, page.threadObject(emptyMap()))
        if (messages.isNotEmpty()) {
            messageTimelineStore.mergeThreadHistory(tid, messages, olderPageBeforeTurnId = pageState.olderPageAnchorTurnId,
                isOlderPage = true, isItemPage = page.itemPage, olderPageBeforeMessageId = if (gapCursor != null) pageState.recentGapAnchor else pageState.olderPageAnchorMessageId,
                requireCurrentRequest = ::requireCurrentOlderPage)
        }
        requireCurrentOlderPage()
        if (gapCursor != null) {
            _threadHistoryPaginationByThread.update { states ->
                if (states[tid] !== pageState) return@update states
                states + (tid to historyPaginationAfterGap(pageState, page, messages.firstOrNull()?.id))
            }
        } else markThreadHistoryPage(tid, page, messages.firstOrNull()?.turnId, messages.firstOrNull()?.id, initialLoad = false)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!sessionReady || connectionGeneration != generation || _threadHistoryPaginationByThread.value[tid] !== pageState) {
            throw kotlinx.coroutines.CancellationException("Replaced older history request failed at $stage").apply { initCause(e) }
        }
        recordThreadHistoryFailure(tid, stage, e)
        throw e
    } finally {
        if (connectionGeneration == generation) _loadingOlderHistoryThreadIds.update { it - tid }
    }
}

private fun CodexService.markThreadHistoryPage(
    threadId: String,
    page: ThreadHistoryPage,
    oldestLoadedTurnId: String?,
    oldestMessageId: String?,
    initialLoad: Boolean,
    activityRevision: String? = null,
    resetCursor: Boolean = false,
) {
    val previous = if (resetCursor) ThreadHistoryPaginationState() else _threadHistoryPaginationByThread.value[threadId] ?: ThreadHistoryPaginationState()
    val stableAnchor = page.itemKeys.firstNotNullOfOrNull { (turn, item) ->
        messagesByThread.value[threadId]?.firstOrNull { it.turnId == turn && it.itemId == item }?.id
    } ?: oldestMessageId?.let { candidate -> messagesByThread.value[threadId]?.firstOrNull { it.id == candidate }?.id }
    _threadHistoryPaginationByThread.value = _threadHistoryPaginationByThread.value + (threadId to historyPaginationAfterPage(
        previous, page, oldestLoadedTurnId, stableAnchor, initialLoad,
        revision = if (initialLoad) historyLoadRevision.incrementAndGet() else previous.initialLoadRevision,
        activityRevision = activityRevision,
    ))
}

private fun logAwaitingHistory(threadId: String, pending: ThreadAwaitingFirstMessage) {
    android.util.Log.i("RemodexHistory", "thread=$threadId stage=${pending.method} awaiting first message", pending.failure)
}

private fun logThreadReadFailure(threadId: String, stage: String, error: Exception) {
    val code = (error as? CodexServiceError.RpcFailure)?.rpcError?.code
    android.util.Log.e("RemodexHistory", "history failed thread=$threadId stage=$stage attempt=1 rpcCode=$code", error)
}

private fun CodexService.recordThreadHistoryFailure(threadId: String, stage: String, error: Exception) {
    logThreadReadFailure(threadId, stage, error)
    _olderHistoryErrorByThread.update { it + (threadId to "$stage: ${error.message ?: error.javaClass.name}") }
}

internal suspend fun CodexService.refreshInFlightTurnStateInternal(threadId: String, propagateFailure: Boolean = false): Boolean {
    if (!sessionReady) return false
    val tid = threadId.trim().ifEmpty { return false }
    val generation = connectionGeneration
    val predictionCheck = if (_activeThreadId.value == tid) predictionStore.beginCheck(tid) else null
    val snapshot =
        try {
            fetchLatestTurnSnapshot(tid) { method, params ->
                readInitialThreadRpc(tid, method, params, ::sendRequestImpl).also { reply ->
                    requireHistoryConnection(generation)
                    if (method == "thread/read" && supportsSettingsSync) {
                        val row = reply.result?.objectValue?.get("thread")?.objectValue
                        if (row?.get("id")?.stringValue == tid) {
                            row["runtimeSettings"]?.objectValue?.let { applyConfirmedSettings(tid, it) }
                        }
                    }
                }
            }.also { requireHistoryConnection(generation) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            predictionCheck?.let { predictionStore.abandonCheck(tid, it) }
            throw e
        } catch (e: Exception) {
            predictionCheck?.let { predictionStore.abandonCheck(tid, it) }
            if (e is ThreadAwaitingFirstMessage) {
                requireHistoryConnection(generation)
                logAwaitingHistory(tid, e)
                // No authoritative status yet. Preserve a turn started while the read was in flight.
                return false
            }
            if (propagateFailure) throw e
            logThreadReadFailure(tid, "thread/read + latest turn status", e)
            return false
        }

    if (predictionCheck != null) {
        predictionStore.checked(
            tid,
            predictionCheck,
            snapshot.latestSuccessfulTurnId,
            snapshot.latestSuccessfulTurnRevision,
        )?.let { requestComposerPrediction(it) }
    }
    return when (val action = ThreadTurnRecovery.actionFor(snapshot)) {
        is ThreadTurnRecoveryAction.Running -> {
            noteTurnStarted(tid, action.turnId)
            true
        }
        ThreadTurnRecoveryAction.ProtectedFallback -> {
            noteProtectedRunningFallback(tid, true)
            true
        }
        ThreadTurnRecoveryAction.Idle -> {
            noteTurnFinished(tid)
            true
        }
    }
}

internal suspend fun CodexService.catchUpThreadAfterSelectionOrReconnect(threadId: String): Boolean {
    val tid = threadId.trim().ifEmpty { return false }
    if (threadRuntimeSelection.awaitingFirstTurn(tid, connectionGeneration)) return true
    val isAntigravity = tid.startsWith("antigravity:")
    if (isAntigravity) {
        val history = try {
            syncThreadHistoryInternal(tid, force = true, replaceInFlight = true)
            true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) {
            false
        }
        val refreshed = refreshInFlightTurnStateInternal(tid)
        val isRunning = _runningTurnIdByThread.value.containsKey(tid) || _protectedRunningFallbackThreadIds.value.contains(tid)
        if (refreshed) {
            val stage = if (isRunning) "thread/resume live mirroring" else "thread/resume runtime settings"
            try { ensureThreadResumedInternal(tid, force = true) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                recordThreadHistoryFailure(tid, stage, e)
                return false
            }
        }
        return history
    }
    val refreshed = refreshInFlightTurnStateInternal(tid)
    val isRunning = _runningTurnIdByThread.value.containsKey(tid) || _protectedRunningFallbackThreadIds.value.contains(tid)
    if (refreshed && isRunning) {
        try {
            ensureThreadResumedInternal(tid, force = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            recordThreadHistoryFailure(tid, "thread/resume live mirroring", e)
            return false
        }
    }
    val forceHistory = isRunning || !hydratedThreadIds.contains(tid)
    val history = try {
        syncThreadHistoryInternal(tid, force = forceHistory, replaceInFlight = false)
        true
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (_: Exception) {
        // History already preserves the original error and leaves its cursor retryable.
        false
    }
    if (refreshed && !isRunning) {
        // Read has no serviceTier. Recover idle settings after publishing the first
        // page: opening a large conversation must not wait for this metadata resume.
        // Serial reads also keep a partial history snapshot from racing the full settings.
        try { ensureThreadResumedInternal(tid, force = true) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            recordThreadHistoryFailure(tid, "thread/resume runtime settings", e)
            return false
        }
    }
    return history
}

internal suspend fun CodexService.refreshInactiveRunningThreadStatesInternal(limit: Int = 3) {
    if (!sessionReady) return
    val candidates =
        RunningThreadRefreshPolicy.inactiveRunningThreadIds(
            threads = _threads.value,
            activeThreadId = _activeThreadId.value,
            runningTurnIdByThread = _runningTurnIdByThread.value,
            protectedRunningFallbackThreadIds = _protectedRunningFallbackThreadIds.value,
            limit = limit,
        )
    for (threadId in candidates) {
        refreshInFlightTurnStateInternal(threadId)
    }
}

internal fun jsonObjectFromRpc(obj: JSONValue.Obj): JsonObject =
    buildJsonObject {
        obj.map.forEach { (k, v) ->
            put(k, JSONValue.toJsonElement(v))
        }
    }

internal fun upsertThreadRow(
    list: List<CodexThread>,
    thread: CodexThread,
): List<CodexThread> {
    val i = list.indexOfFirst { it.id == thread.id }
    val merged =
        if (i >= 0) {
            val existing = list[i]
            val filled = thread.withMissingDisplayFieldsFrom(existing)
            list.mapIndexed { idx, t ->
                if (idx == i) {
                    filled.copy(syncState = existing.syncState)
                } else {
                    t
                }
            }
        } else {
            list + thread
        }
    return sortThreadsForBridge(merged)
}

internal fun sortThreadsForBridge(value: List<CodexThread>): List<CodexThread> {
    val past = Instant.EPOCH
    return value.sortedWith { lhs, rhs ->
        val l = lhs.updatedAt ?: lhs.createdAt ?: past
        val r = rhs.updatedAt ?: rhs.createdAt ?: past
        r.compareTo(l)
    }
}

internal suspend fun CodexService.refreshConversationInternal(threadId: String) {
    val tid = threadId.trim()
    if (tid.isEmpty()) throw CodexServiceError.InvalidInput("Missing conversation ID")
    if (!sessionReady) throw CodexServiceError.Disconnected
    val generation = connectionGeneration
    refreshConversationStages(
        loadHistory = { syncThreadHistoryInternal(tid, force = true, replaceInFlight = true, resetFromServer = true) },
        resumeSubscription = {
            requireHistoryConnection(generation)
            ensureThreadResumedInternal(tid, force = true)
            requireHistoryConnection(generation)
        },
        refreshTurnState = {
            requireHistoryConnection(generation)
            refreshInFlightTurnStateInternal(tid, propagateFailure = true)
            requireHistoryConnection(generation)
        },
        onFailure = { stage, error ->
            // History already records its own RPC/decode failure; deadline is owned here.
            if (stage != "history") {
                logThreadReadFailure(tid, "manual-refresh/$stage", error)
            } else if (error is java.util.concurrent.TimeoutException) {
                recordThreadHistoryFailure(tid, "manual-refresh/$stage", error)
            }
        },
    )
}
