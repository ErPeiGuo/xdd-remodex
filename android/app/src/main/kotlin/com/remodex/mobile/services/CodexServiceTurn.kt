package com.remodex.mobile.services

import kotlinx.coroutines.sync.withLock
import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexCollaborationModeKind
import com.remodex.mobile.core.model.CodexImageAttachment
import com.remodex.mobile.core.model.CodexTurnMention
import com.remodex.mobile.core.model.CodexTurnSkillMention
import com.remodex.mobile.core.model.CodexMessageDeliveryState
import com.remodex.mobile.core.model.CodexThreadSyncState
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.RPCMessage
import com.remodex.mobile.data.ThreadTurnInterruptSnapshot
import com.remodex.mobile.data.ThreadTurnSnapshot
import com.remodex.mobile.data.extractTurnIdFromRpcResult
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Invio turno utente via `turn/start` (parity con [CodexService.sendTurnStart] in
 * [CodexService+ThreadsTurns.swift](../../../../../../../../CodexMobile/CodexMobile/Services/CodexService+ThreadsTurns.swift)).
 * J.2/J.6/J.7a: testo + immagini; sandboxPolicy/sandbox/minimal + approvalPolicy candidates + effort key alias come iOS.
 */
internal suspend fun CodexService.startTurnInternal(
    threadId: String,
    userText: String,
    attachments: List<CodexImageAttachment> = emptyList(),
    skillMentions: List<CodexTurnSkillMention> = emptyList(),
    fileMentions: List<CodexTurnMention> = emptyList(),
    collaborationMode: CodexCollaborationModeKind? = null,
    localMessageId: String? = null,
) {
    val generation = connectionGeneration
    if (!sessionReady) throw CodexServiceError.Disconnected
    if (supportsSettingsSync) runtimeWriteMutex.withLock { Unit } // Apply any preceding picker acknowledgement before reading the selection.
    val targetThreadId = threadId.trim()
    val trimmed = userText.trim()
    val readyAttachments = attachments.filter(CodexImageAttachment::isTurnInput)
    if (targetThreadId.isEmpty()) throw CodexServiceError.InvalidInput("Missing thread id")
    if (trimmed.isEmpty() && readyAttachments.isEmpty()) {
        throw CodexServiceError.InvalidInput("Message is empty")
    }

    var imageUrlKey = "url"

    val row = _threads.value.find { it.id == targetThreadId }
    try {
        ensureThreadResumedInternal(
            threadId = targetThreadId,
            force = false,
            modelIdentifierOverride = row?.model,
            expectedGeneration = generation,
        )
    } catch (e: Exception) {
        if (!shouldAllowProjectRebindWithoutResume(e)) throw e
    }

    val automaticTitleSeed = automaticThreadTitleSeedIfNeeded(trimmed, readyAttachments, targetThreadId)
    val pendingId = messageTimelineStore.appendPendingUserMessage(targetThreadId, trimmed, readyAttachments, localMessageId)
    // A server echo can confirm delivery after the UI saw an acknowledgement failure.
    if (messageTimelineStore.isUserMessageConfirmed(targetThreadId, pendingId)) return

    suspend fun sendTurnStartWithImageFallback(threadId: String): RPCMessage {
        var effectiveCollaborationMode = collaborationMode?.takeIf { supportsTurnCollaborationMode }
        val isAntigravity = threadId.startsWith("antigravity:")
        var includeStructuredSkillItems = !isAntigravity && supportsStructuredSkillInput && skillMentions.isNotEmpty()
        var includeStructuredMentionItems = !isAntigravity && supportsStructuredMentionInput && fileMentions.isNotEmpty()
        var includesServiceTier = !isAntigravity && shouldWireServiceTier(supportsServiceTier, _selectedServiceTier.value != null)
        var effortWireMode: TurnStartEffortWireMode? =
            selectedReasoningEffortForThread(threadId)?.takeUnless { isAntigravity }?.let { TurnStartEffortWireMode.UseEffort }
        var didDowngradePlanModeForRuntime = false
        while (true) {
            val params =
                buildTurnStartRequestParams(
                    threadId = threadId,
                    userText = trimmed,
                    attachments = readyAttachments,
                    skillMentions = skillMentions,
                    fileMentions = fileMentions,
                    includeStructuredSkillItems = includeStructuredSkillItems,
                    includeStructuredMentionItems = includeStructuredMentionItems,
                    imageUrlKey = imageUrlKey,
                    collaborationMode = effectiveCollaborationMode,
                    includesServiceTier = includesServiceTier,
                    effortWireMode = effortWireMode,
                )
            try {
                val response = sendGuardedRequest("turn/start", params) {
                    if (!sessionReady || connectionGeneration != generation) throw CodexServiceError.Disconnected
                }
                if (didDowngradePlanModeForRuntime) {
                    messageTimelineStore.appendSystemLine(
                        threadId = threadId,
                        turnId = null,
                        text = "Plan mode is not supported by this runtime. Sent as a normal turn instead.",
                    )
                }
                return response
            } catch (e: Throwable) {
                if (imageUrlKey == "url" &&
                    readyAttachments.any { it.remotePath.isNullOrBlank() } &&
                    shouldRetryTurnStartWithImageURLField(e)
                ) {
                    imageUrlKey = "image_url"
                    continue
                }
                if (effectiveCollaborationMode != null &&
                    shouldRetryTurnStartWithoutCollaborationMode(e)
                ) {
                    supportsTurnCollaborationMode = false
                    effectiveCollaborationMode = null
                    didDowngradePlanModeForRuntime = true
                    continue
                }
                if (includeStructuredSkillItems && shouldRetryTurnStartWithoutSkillItems(e)) {
                    supportsStructuredSkillInput = false
                    includeStructuredSkillItems = false
                    continue
                }
                if (includeStructuredMentionItems && shouldRetryTurnStartWithoutMentionItems(e)) {
                    supportsStructuredMentionInput = false
                    includeStructuredMentionItems = false
                    continue
                }
                if (includesServiceTier && shouldRetryTurnStartWithoutServiceTier(e)) {
                    markServiceTierUnsupportedForCurrentBridge()
                    includesServiceTier = false
                    continue
                }
                if (effortWireMode == TurnStartEffortWireMode.UseEffort &&
                    shouldRetryTurnStartEffortKeyAlias(e, TurnStartEffortWireMode.UseEffort)
                ) {
                    effortWireMode = TurnStartEffortWireMode.UseReasoningEffort
                    continue
                }
                throw e
            }
        }
    }

    try {
        noteProtectedRunningFallback(targetThreadId, true)
        val response = startWithThreadRecovery(targetThreadId, resume = {
            if (connectionGeneration != generation) throw CodexServiceError.Disconnected
            // A runtime rejection invalidates the locally remembered fresh subscription.
            threadRuntimeSelection.noteMaterialized(targetThreadId)
            resumedThreadIds.remove(targetThreadId)
            ensureThreadResumedInternal(targetThreadId, force = true, expectedGeneration = generation)
        }) { sendTurnStartWithImageFallback(targetThreadId) }
        if (connectionGeneration != generation) throw CodexServiceError.Disconnected
        markTurnStartAccepted(targetThreadId, pendingId, response)
        scheduleAutomaticThreadTitleGenerationIfNeeded(automaticTitleSeed, targetThreadId, readyAttachments)
    } catch (e: Throwable) {
        if (generation != connectionGeneration) throw e
        // Roll back the optimistic indication. A desktop turn may have started during the request.
        noteProtectedRunningFallback(targetThreadId, false)
        runCatching {
            messageTimelineStore.markUserMessageOutcome(
                threadId = targetThreadId,
                messageId = pendingId,
                deliveryState = CodexMessageDeliveryState.failed,
                turnId = null,
            )
        }.exceptionOrNull()?.let(e::addSuppressed)
        throw e
    }
}

/** A durable thread can outlive its runtime subscription. Only replay a rejected start. */
internal suspend fun startWithThreadRecovery(
    threadId: String,
    resume: suspend () -> Unit,
    start: suspend () -> RPCMessage,
): RPCMessage {
    val rejection = try {
        return start()
    } catch (error: CodexServiceError.RpcFailure) {
        val rpc = error.rpcError
        if (rpc.code != -32600 || (rpc.message != "thread not found: $threadId" &&
                rpc.message != "thread not loaded: $threadId")) throw error
        error
    }
    try {
        resume()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        if (failure is CodexServiceError.RpcFailure && failure.rpcError.code == -32600 &&
            failure.rpcError.message in setOf("no rollout found for thread id $threadId",
                "thread not found: $threadId")) {
            throw CodexServiceError.MissingSendTargetAfterResume(threadId, failure).apply { addSuppressed(rejection) }
        }
        throw IllegalStateException("thread/resume: ${failure.message}", failure).apply { addSuppressed(rejection) }
    }
    try {
        return start()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        throw IllegalStateException("turn/start after thread/resume: ${failure.message}", failure).apply { addSuppressed(rejection) }
    }
}

private suspend fun CodexService.markTurnStartAccepted(
    threadId: String,
    pendingMessageId: String,
    response: RPCMessage,
) {
    val turnId = extractTurnIdFromRpcResult(response.result)
    messageTimelineStore.markUserMessageOutcome(
        threadId = threadId,
        messageId = pendingMessageId,
        deliveryState =
            if (turnId != null) {
                CodexMessageDeliveryState.confirmed
            } else {
                CodexMessageDeliveryState.pending
            },
        turnId = turnId,
    )
    if (turnId != null) {
        noteTurnStarted(threadId, turnId)
    }
    bumpThreadActivityAfterTurn(threadId)
}

internal fun CodexService.bumpThreadActivityAfterTurn(threadId: String) {
    val list = _threads.value
    if (list.none { it.id == threadId }) return
    publishThreads(
        sortThreadsForBridge(
            list.map {
                if (it.id == threadId) {
                    it.copy(
                        updatedAt = Instant.now(),
                        syncState = CodexThreadSyncState.live,
                    )
                } else {
                    it
                }
            },
        ),
    )
}

suspend fun CodexService.startTurnForRepository(
    threadId: String,
    userText: String,
    attachments: List<CodexImageAttachment> = emptyList(),
    skillMentions: List<CodexTurnSkillMention> = emptyList(),
    fileMentions: List<CodexTurnMention> = emptyList(),
    collaborationMode: CodexCollaborationModeKind? = null,
    localMessageId: String? = null,
) = withContext(Dispatchers.IO) {
    startTurnInternal(threadId, userText, attachments, skillMentions, fileMentions, collaborationMode, localMessageId)
}

internal suspend fun CodexService.steerTurnInternal(
    threadId: String,
    expectedTurnId: String,
    userText: String,
    attachments: List<CodexImageAttachment> = emptyList(),
    skillMentions: List<CodexTurnSkillMention> = emptyList(),
    fileMentions: List<CodexTurnMention> = emptyList(),
) {
    if (!sessionReady) throw CodexServiceError.Disconnected
    val tid = threadId.trim()
    val turnId = expectedTurnId.trim()
    val trimmed = userText.trim()
    val readyAttachments = attachments.filter(CodexImageAttachment::isTurnInput)
    if (tid.isEmpty()) throw CodexServiceError.InvalidInput("Missing thread id")
    if (turnId.isEmpty()) throw CodexServiceError.InvalidInput("Missing active turn id")
    if (trimmed.isEmpty() && readyAttachments.isEmpty()) {
        throw CodexServiceError.InvalidInput("Message is empty")
    }

    val pendingId = messageTimelineStore.appendPendingUserMessage(tid, trimmed, readyAttachments)
    var imageUrlKey = "url"
    val isAntigravity = threadId.startsWith("antigravity:")
        var includeStructuredSkillItems = !isAntigravity && supportsStructuredSkillInput && skillMentions.isNotEmpty()
    var includeStructuredMentionItems = !isAntigravity && supportsStructuredMentionInput && fileMentions.isNotEmpty()
    try {
        while (true) {
            val params =
                JSONValue.Obj(
                    mapOf(
                        "threadId" to JSONValue.Str(tid),
                        "expectedTurnId" to JSONValue.Str(turnId),
                        "input" to
                            JSONValue.Arr(
                                makeTurnInputPayload(
                                    userText = trimmed,
                                    attachments = readyAttachments,
                                    imageUrlKey = imageUrlKey,
                                    skillMentions = skillMentions,
                                    fileMentions = fileMentions,
                                    includeStructuredSkillItems = includeStructuredSkillItems,
                                    includeStructuredMentionItems = includeStructuredMentionItems,
                                ),
                            ),
                    ),
                )
            try {
                sendRequestImpl("turn/steer", params)
                messageTimelineStore.markUserMessageOutcome(
                    threadId = tid,
                    messageId = pendingId,
                    deliveryState = CodexMessageDeliveryState.confirmed,
                    turnId = turnId,
                )
                bumpThreadActivityAfterTurn(tid)
                return
            } catch (e: Throwable) {
                if (imageUrlKey == "url" &&
                    readyAttachments.any { it.remotePath.isNullOrBlank() } &&
                    shouldRetryTurnStartWithImageURLField(e)
                ) {
                    imageUrlKey = "image_url"
                    continue
                }
                if (includeStructuredSkillItems && shouldRetryTurnStartWithoutSkillItems(e)) {
                    supportsStructuredSkillInput = false
                    includeStructuredSkillItems = false
                    continue
                }
                if (includeStructuredMentionItems && shouldRetryTurnStartWithoutMentionItems(e)) {
                    supportsStructuredMentionInput = false
                    includeStructuredMentionItems = false
                    continue
                }
                throw e
            }
        }
    } catch (e: Throwable) {
        runCatching {
            messageTimelineStore.markUserMessageOutcome(
                threadId = tid,
                messageId = pendingId,
                deliveryState = CodexMessageDeliveryState.failed,
                turnId = turnId,
            )
        }
        throw e
    }
}

suspend fun CodexService.steerTurnForRepository(
    threadId: String,
    expectedTurnId: String,
    userText: String,
    attachments: List<CodexImageAttachment> = emptyList(),
    skillMentions: List<CodexTurnSkillMention> = emptyList(),
    fileMentions: List<CodexTurnMention> = emptyList(),
) = withContext(Dispatchers.IO) {
    steerTurnInternal(threadId, expectedTurnId, userText, attachments, skillMentions, fileMentions)
}

private fun CodexService.buildTurnStartRequestParams(
    threadId: String,
    userText: String,
    attachments: List<CodexImageAttachment>,
    skillMentions: List<CodexTurnSkillMention>,
    fileMentions: List<CodexTurnMention>,
    includeStructuredSkillItems: Boolean,
    includeStructuredMentionItems: Boolean,
    imageUrlKey: String,
    collaborationMode: CodexCollaborationModeKind?,
    includesServiceTier: Boolean,
    effortWireMode: TurnStartEffortWireMode?,
): JSONValue.Obj {
    val params = linkedMapOf<String, JSONValue>()
    params["threadId"] = JSONValue.Str(threadId)
    params["input"] =
        JSONValue.Arr(
            makeTurnInputPayload(
                userText = userText,
                attachments = attachments,
                imageUrlKey = imageUrlKey,
                skillMentions = skillMentions,
                fileMentions = fileMentions,
                includeStructuredSkillItems = includeStructuredSkillItems,
                includeStructuredMentionItems = includeStructuredMentionItems,
            ),
        )

    if (supportsSettingsSync) params["remodexRuntimeSettingsVersion"] = JSONValue.NumLong(2)
    val runtimeSelection = runtimeSelectionForThread(threadId)
    val threadModel = runtimeSelection.modelId
    if (threadModel != null) {
        params["model"] = JSONValue.Str(threadModel)
    }
    val reasoningEffort = runtimeSelection.reasoningEffort
    when (effortWireMode) {
        TurnStartEffortWireMode.UseEffort ->
            reasoningEffort?.let { params["effort"] = JSONValue.Str(it) }
        TurnStartEffortWireMode.UseReasoningEffort ->
            reasoningEffort?.let { params["reasoningEffort"] = JSONValue.Str(it) }
        null -> Unit
    }
    if (includesServiceTier) {
        if (supportsSettingsSync) {
            if (threadRuntimeSelection.fastTier(threadId)) params["serviceTier"] = JSONValue.Str("priority")
        } else _selectedServiceTier.value?.let { params["serviceTier"] = JSONValue.Str(it.name) }
    }
    if (collaborationMode != null) {
        params["collaborationMode"] =
            buildCollaborationModePayload(
                collaborationMode,
                threadModel,
                reasoningEffort,
            )
    }

    return JSONValue.Obj(params)
}

private fun buildCollaborationModePayload(
    mode: CodexCollaborationModeKind,
    threadModel: String?,
    reasoningEffort: String?,
): JSONValue.Obj {
    if (mode == CodexCollaborationModeKind.plan && threadModel.isNullOrBlank()) {
        throw CodexServiceError.InvalidInput("Plan mode requires an available model before starting a plan turn.")
    }

    val settings = linkedMapOf<String, JSONValue>()
    if (!threadModel.isNullOrBlank()) {
        settings["model"] = JSONValue.Str(threadModel)
    }
    settings["reasoning_effort"] = reasoningEffort?.let { JSONValue.Str(it) } ?: JSONValue.Null
    settings["developer_instructions"] = JSONValue.Null

    return JSONValue.Obj(
        mapOf(
            "mode" to JSONValue.Str(mode.name),
            "settings" to JSONValue.Obj(settings),
        ),
    )
}

internal fun makeTurnInputPayload(
    userText: String,
    attachments: List<CodexImageAttachment>,
    imageUrlKey: String,
    skillMentions: List<CodexTurnSkillMention> = emptyList(),
    fileMentions: List<CodexTurnMention> = emptyList(),
    includeStructuredSkillItems: Boolean = true,
    includeStructuredMentionItems: Boolean = true,
): List<JSONValue> {
    val inputItems = ArrayList<JSONValue>()
    attachments.forEach { attachment ->
        val path = attachment.remotePath
        if (!path.isNullOrBlank()) {
            inputItems += JSONValue.Obj(mapOf("type" to JSONValue.Str("localImage"), "path" to JSONValue.Str(path)))
            return@forEach
        }
        val payloadDataUrl = attachment.payloadDataURL?.trim().orEmpty()
        if (payloadDataUrl.isEmpty()) return@forEach
        inputItems +=
            JSONValue.Obj(
                mapOf(
                    "type" to JSONValue.Str("image"),
                    imageUrlKey to JSONValue.Str(payloadDataUrl),
                ),
            )
    }
    val trimmedText = userText.trim()
    if (trimmedText.isNotEmpty()) {
        inputItems +=
            JSONValue.Obj(
                mapOf(
                    "type" to JSONValue.Str("text"),
                    "text" to JSONValue.Str(trimmedText),
                ),
            )
    }
    if (includeStructuredSkillItems) {
        skillMentions.forEach { mention ->
            val id = mention.id.trim()
            if (id.isEmpty()) return@forEach
            val payload = linkedMapOf<String, JSONValue>("type" to JSONValue.Str("skill"), "id" to JSONValue.Str(id))
            mention.name?.trim()?.takeIf { it.isNotEmpty() }?.let { payload["name"] = JSONValue.Str(it) }
            mention.path?.trim()?.takeIf { it.isNotEmpty() }?.let { payload["path"] = JSONValue.Str(it) }
            inputItems += JSONValue.Obj(payload)
        }
    }
    if (includeStructuredMentionItems) {
        fileMentions.forEach { mention ->
            val name = mention.name.trim()
            val path = mention.path.trim()
            if (name.isEmpty() || path.isEmpty()) return@forEach
            inputItems +=
                JSONValue.Obj(
                    mapOf(
                        "type" to JSONValue.Str("mention"),
                        "name" to JSONValue.Str(name),
                        "path" to JSONValue.Str(path),
                    ),
                )
        }
    }
    return inputItems
}

internal fun shouldRetryTurnStartWithoutSkillItems(error: Throwable): Boolean {
    val rpcFailure = error as? CodexServiceError.RpcFailure ?: return false
    val code = rpcFailure.rpcError.code
    if (code != -32600 && code != -32602) return false
    val message = rpcFailure.rpcError.message.lowercase()
    if (!message.contains("skill")) return false
    return message.contains("unknown") ||
        message.contains("unsupported") ||
        message.contains("invalid") ||
        message.contains("unexpected") ||
        message.contains("unrecognized") ||
        message.contains("failed to parse") ||
        message.contains("missing field") ||
        message.contains("expected")
}

internal fun shouldRetryTurnStartWithoutMentionItems(error: Throwable): Boolean {
    val rpcFailure = error as? CodexServiceError.RpcFailure ?: return false
    val code = rpcFailure.rpcError.code
    if (code != -32600 && code != -32602) return false
    val message = rpcFailure.rpcError.message.lowercase()
    if (!message.contains("mention")) return false
    return message.contains("unknown") ||
        message.contains("unsupported") ||
        message.contains("invalid") ||
        message.contains("unexpected") ||
        message.contains("unrecognized") ||
        message.contains("failed to parse") ||
        message.contains("missing field") ||
        message.contains("expected")
}

private fun shouldRetryTurnStartWithImageURLField(error: Throwable): Boolean {
    val rpcFailure = error as? CodexServiceError.RpcFailure ?: return false
    val message = rpcFailure.rpcError.message.lowercase()
    if (!message.contains("image_url")) return false
    return message.contains("missing") ||
        message.contains("unknown field") ||
        message.contains("expected") ||
        message.contains("invalid")
}

private fun shouldRetryTurnStartWithoutCollaborationMode(error: Throwable): Boolean {
    val rpcFailure = error as? CodexServiceError.RpcFailure ?: return false
    val code = rpcFailure.rpcError.code
    if (code != -32600 && code != -32602) return false
    val message = rpcFailure.rpcError.message.lowercase()
    if (!message.contains("collaboration")) return false
    return message.contains("missing") ||
        message.contains("unknown field") ||
        message.contains("unexpected") ||
        message.contains("unrecognized") ||
        message.contains("unsupported") ||
        message.contains("invalid")
}

internal fun buildAntigravityInterruptParams(
    threadId: String,
    turnId: String?,
): JSONValue.Obj {
    val params = LinkedHashMap<String, JSONValue>(2)
    params["threadId"] = JSONValue.Str(threadId)
    val resolvedTurnId = turnId?.trim()?.takeIf { it.isNotEmpty() }
    if (resolvedTurnId != null) {
        params["turnId"] = JSONValue.Str(resolvedTurnId)
    }
    return JSONValue.Obj(params)
}

internal fun shouldMarkAntigravityTurnFinishedAfterInterrupt(
    response: RPCMessage,
    requestedTurnId: String?,
    currentRunningTurnId: String?,
): Boolean {
    val result = response.result?.objectValue ?: return false
    if (result["confirmed"]?.boolValue != true) return false
    val requested = requestedTurnId?.trim()?.takeIf { it.isNotEmpty() }
    val current = currentRunningTurnId?.trim()?.takeIf { it.isNotEmpty() }
    if (requested != null && current != null && current != requested) return false
    if (requested == null && current != null) return false
    return true
}

internal suspend fun interruptAntigravityTurn(
    threadId: String,
    requestedTurnId: String?,
    currentRunningTurnId: () -> String?,
    sendRequest: suspend (String, JSONValue.Obj) -> RPCMessage,
    onConfirmedFinished: (String) -> Unit,
): Boolean {
    val tid = threadId.trim()
    if (tid.isEmpty()) throw CodexServiceError.InvalidInput("Missing thread id")
    val resolvedTurnId =
        requestedTurnId?.trim()?.takeIf { it.isNotEmpty() }
            ?: currentRunningTurnId()?.trim()?.takeIf { it.isNotEmpty() }
    val response = sendRequest("turn/interrupt", buildAntigravityInterruptParams(tid, resolvedTurnId))
    val shouldFinish =
        shouldMarkAntigravityTurnFinishedAfterInterrupt(
            response = response,
            requestedTurnId = resolvedTurnId,
            currentRunningTurnId = currentRunningTurnId(),
        )
    if (shouldFinish) {
        onConfirmedFinished(tid)
    }
    return shouldFinish
}

internal suspend fun CodexService.interruptTurnInternal(
    threadId: String,
    hintTurnId: String?,
) {
    if (!sessionReady) throw CodexServiceError.Disconnected
    val tid = threadId.trim()
    if (tid.isEmpty()) throw CodexServiceError.InvalidInput("Missing thread id")

    if (tid.startsWith("antigravity:")) {
        interruptAntigravityTurn(
            threadId = tid,
            requestedTurnId = hintTurnId,
            currentRunningTurnId = { _runningTurnIdByThread.value[tid] },
            sendRequest = { method, params -> sendRequestImpl(method, params) },
            onConfirmedFinished = { finishedThreadId -> noteTurnFinished(finishedThreadId) },
        )
        return
    }

    var turnId =
        hintTurnId?.trim()?.takeIf { it.isNotEmpty() }
            ?: _runningTurnIdByThread.value[tid]
    if (turnId == null) {
        val snap = resolveInFlightTurnSnapshotForInterrupt(tid)
        turnId = snap.interruptibleTurnId
        if (turnId == null) {
            if (snap.hasInterruptibleTurnWithoutId) {
                throw CodexServiceError.InvalidInput(
                    "The active run has not published an interruptible turn ID yet. Please try again in a moment.",
                )
            }
            throw CodexServiceError.InvalidInput("No active turn to interrupt")
        }
    }

    val resolvedTurnId = turnId
    try {
        sendInterruptRpc(resolvedTurnId, tid, snakeCase = false)
        noteTurnFinished(tid)
        return
    } catch (e: CodexServiceError.RpcFailure) {
        if (shouldRetryInterruptSnakeCase(e)) {
            try {
                sendInterruptRpc(resolvedTurnId, tid, snakeCase = true)
                noteTurnFinished(tid)
                return
            } catch (e2: CodexServiceError.RpcFailure) {
                if (shouldRetryInterruptRefreshTurn(e2)) {
                    tryRefreshAndInterrupt(tid, resolvedTurnId)
                    return
                }
                throw e2
            }
        }
        if (shouldRetryInterruptRefreshTurn(e)) {
            tryRefreshAndInterrupt(tid, resolvedTurnId)
            return
        }
        throw e
    }
}

private suspend fun CodexService.tryRefreshAndInterrupt(
    threadId: String,
    previousTurnId: String,
) {
    val snap = fetchThreadTurnInterruptSnapshotImpl(threadId)
    val refreshed =
        snap.interruptibleTurnId?.takeIf { it != previousTurnId }
            ?: throw CodexServiceError.InvalidInput("Could not resolve an interruptible turn id")
    try {
        sendInterruptRpc(refreshed, threadId, snakeCase = false)
    } catch (e: CodexServiceError.RpcFailure) {
        if (shouldRetryInterruptSnakeCase(e)) {
            sendInterruptRpc(refreshed, threadId, snakeCase = true)
        } else {
            throw e
        }
    }
    noteTurnStarted(threadId, refreshed)
    noteTurnFinished(threadId)
}

private suspend fun CodexService.resolveInFlightTurnSnapshotForInterrupt(threadId: String): ThreadTurnInterruptSnapshot {
    val maxAttempts = 3
    var latest = fetchThreadTurnInterruptSnapshotImpl(threadId)
    repeat(maxAttempts - 1) {
        if (latest.interruptibleTurnId != null || !latest.hasInterruptibleTurnWithoutId) {
            return latest
        }
        delay(200)
        latest = fetchThreadTurnInterruptSnapshotImpl(threadId)
    }
    return latest
}

private suspend fun CodexService.sendInterruptRpc(
    turnId: String,
    threadId: String,
    snakeCase: Boolean,
) {
    val params =
        if (snakeCase) {
            mapOf(
                "turn_id" to JSONValue.Str(turnId),
                "thread_id" to JSONValue.Str(threadId),
            )
        } else {
            mapOf(
                "turnId" to JSONValue.Str(turnId),
                "threadId" to JSONValue.Str(threadId),
            )
        }
    sendRequestImpl("turn/interrupt", JSONValue.Obj(params))
}

internal suspend fun CodexService.fetchThreadTurnInterruptSnapshotImpl(threadId: String): ThreadTurnInterruptSnapshot =
    fetchLatestTurnSnapshot(threadId) { method, params -> sendRequestImpl(method, params) }

internal suspend fun fetchLatestTurnSnapshot(
    threadId: String,
    request: suspend (String, JSONValue.Obj) -> RPCMessage,
): ThreadTurnInterruptSnapshot {
    val metadata = fetchThreadMetadata(threadId, request = request)
    val page = fetchThreadHistoryPage(threadId, null, limit = 1, itemsView = "summary", request = request)
    val snapshot = ThreadTurnSnapshot.fromThreadObject(page.threadObject(metadata.map))
    val latest = page.turns.lastOrNull()?.objectValue
    val latestCompletedId = latest?.get("id")?.stringValue?.takeIf {
        latest["status"]?.stringValue == "completed" && snapshot.interruptibleTurnId == null && !snapshot.hasInterruptibleTurnWithoutId
    }
    val latestRevision =
        if (latestCompletedId != null) {
            val latestItems = latest["items"]?.arrayValue.orEmpty()
            val lastItemId =
                latest["lastItemId"]?.stringValue?.trim()?.takeIf { it.isNotEmpty() }
                    ?: latestItems.lastOrNull()?.objectValue?.get("id")?.stringValue?.trim()?.takeIf { it.isNotEmpty() }
            val itemCount =
                latest["itemCount"]?.longValue
                    ?: latestItems.size.takeIf { latest["items"] != null }?.toLong()
            listOfNotNull(lastItemId, itemCount?.toString()).joinToString("#").ifEmpty { null }
        } else {
            null
        }
    return snapshot.copy(
        latestSuccessfulTurnId = latestCompletedId,
        latestSuccessfulTurnRevision = latestRevision,
    )
}

private fun shouldRetryInterruptSnakeCase(e: CodexServiceError.RpcFailure): Boolean {
    val c = e.rpcError.code
    if (c != -32600 && c != -32602) return false
    val m = e.rpcError.message.lowercase()
    val hints = listOf("turnid", "threadid", "turn_id", "thread_id", "unknown field", "missing field", "invalid")
    return hints.any { m.contains(it) }
}

private fun shouldRetryInterruptRefreshTurn(e: CodexServiceError.RpcFailure): Boolean {
    val m = e.rpcError.message.lowercase()
    val hints =
        listOf(
            "turn not found",
            "no active turn",
            "not in progress",
            "not running",
            "already completed",
            "already finished",
            "invalid turn",
            "no such turn",
            "not active",
            "does not exist",
            "cannot interrupt",
        )
    return hints.any { m.contains(it) }
}

suspend fun CodexService.interruptTurnForRepository(
    threadId: String,
    turnId: String?,
) = withContext(Dispatchers.IO) {
    interruptTurnInternal(threadId, turnId)
}
