package com.remodex.mobile.services

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexImageAttachment
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.JSONValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun CodexService.renameThreadInternal(
    threadId: String,
    name: String,
) {
    val tid = normalizedThreadTitleId(threadId) ?: throw CodexServiceError.InvalidInput("Missing thread id")
    val trimmedName = name.trim()
    if (trimmedName.isEmpty()) throw CodexServiceError.InvalidInput("Thread name is empty")

    // The cached thread row is enough for offline display. A second, permanent
    // local override would mask every subsequent rename from another client.
    val generation = connectionGeneration
    sendThreadNameSetRpc(tid, trimmedName)
    if (generation != connectionGeneration) return
    publishThreads(
        upsertThreadTitle(
            list = _threads.value,
            threadId = tid,
            title = trimmedName,
            createIfMissing = true,
        ),
    )

    scope.launch { runCatching { refreshThreadsInternal(expectedGeneration = generation) } }
}

internal suspend fun CodexService.renameThreadForRepository(
    threadId: String,
    name: String,
) = withContext(Dispatchers.IO) {
    renameThreadInternal(threadId, name)
}

internal fun CodexService.scheduleAutomaticThreadTitleGenerationIfNeeded(
    seed: String?,
    threadId: String,
    attachments: List<CodexImageAttachment>,
) {
    val tid = normalizedThreadTitleId(threadId) ?: return
    val normalizedSeed = seed?.trim()?.takeIf { it.isNotEmpty() } ?: return
    val fallbackTitle = fallbackThreadTitle(normalizedSeed)
    val allowedTitles = setOf(CodexThread.DEFAULT_DISPLAY_TITLE, "New Thread", fallbackTitle)
    val generation = connectionGeneration
    scope.launch {
        if (generation != connectionGeneration || !applyAutomaticThreadTitle(tid, fallbackTitle, allowedTitles)) return@launch
        if (generation != connectionGeneration) return@launch
        val generatedTitle =
            generatedThreadTitleOrNull(
                seed = normalizedSeed,
                threadId = tid,
                attachmentCount = attachments.size,
            ) ?: return@launch
        if (generation == connectionGeneration) applyAutomaticThreadTitle(tid, generatedTitle, allowedTitles)
    }
}

internal fun CodexService.automaticThreadTitleSeedIfNeeded(
    userInput: String,
    attachments: List<CodexImageAttachment>,
    threadId: String,
): String? {
    val tid = normalizedThreadTitleId(threadId) ?: return null
    val thread = _threads.value.firstOrNull { it.id == tid } ?: return null
    return automaticThreadTitleSeedCandidate(
        userInput = userInput,
        hasAttachments = attachments.isNotEmpty(),
        thread = thread,
        hasExistingUserChatMessage = hasExistingUserChatMessage(tid),
    )
}

internal fun automaticThreadTitleSeedCandidate(
    userInput: String,
    hasAttachments: Boolean,
    thread: CodexThread,
    hasExistingUserChatMessage: Boolean,
): String? {
    if (!thread.name.isNullOrBlank() && !CodexThread.isGenericPlaceholderTitle(thread.name)) return null
    val generic =
        CodexThread.isGenericPlaceholderTitle(thread.title) ||
            CodexThread.isGenericPlaceholderTitle(thread.displayTitle)
    if (!generic) return null
    if (hasExistingUserChatMessage) return null
    val trimmedInput = userInput.trim()
    if (trimmedInput.isNotEmpty()) return trimmedInput
    return if (hasAttachments) IMAGE_REQUEST_TITLE_SEED else null
}

internal fun fallbackThreadTitle(seed: String): String {
    val title =
        seed
            .trim()
            .split(Regex("\\s+"))
            .asSequence()
            .map { word -> word.trim { ch -> !ch.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }
            .take(4)
            .joinToString(" ")
    if (title.isEmpty()) return CodexThread.DEFAULT_DISPLAY_TITLE
    return title.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

internal fun applyAutomaticThreadTitleSnapshot(
    list: List<CodexThread>,
    threadId: String,
    title: String,
    allowedCurrentTitles: Set<String>,
): ThreadTitleApplyResult {
    val tid = normalizedThreadTitleId(threadId) ?: return ThreadTitleApplyResult(list, false)
    val trimmedTitle = title.trim()
    if (trimmedTitle.isEmpty()) return ThreadTitleApplyResult(list, false)
    val idx = list.indexOfFirst { it.id == tid }
    if (idx < 0) return ThreadTitleApplyResult(list, false)

    val thread = list[idx]
    val normalizedAllowed = allowedCurrentTitles.map(::normalizedAutomaticTitleComparisonValue).toSet()
    val currentCandidates =
        listOf(thread.name, thread.title, thread.displayTitle)
            .mapNotNull { it?.trim()?.takeIf { value -> value.isNotEmpty() } }
            .map(::normalizedAutomaticTitleComparisonValue)
            .filter { it.isNotEmpty() }
    val defaultTitle = normalizedAutomaticTitleComparisonValue(CodexThread.DEFAULT_DISPLAY_TITLE)
    val newThreadTitle = normalizedAutomaticTitleComparisonValue("New Thread")
    val legacyConversationTitle = normalizedAutomaticTitleComparisonValue("Conversation")
    val canReplace =
        currentCandidates.isEmpty() ||
            currentCandidates.all { candidate ->
                candidate in normalizedAllowed ||
                    candidate == defaultTitle ||
                    candidate == newThreadTitle ||
                    candidate == legacyConversationTitle
            }
    if (!canReplace) return ThreadTitleApplyResult(list, false)

    val next =
        list.mapIndexed { i, existing ->
            if (i == idx) existing.copy(title = trimmedTitle, name = trimmedTitle) else existing
        }
    return ThreadTitleApplyResult(sortThreadsForBridge(next), true)
}

internal data class ThreadTitleApplyResult(
    val threads: List<CodexThread>,
    val applied: Boolean,
)

private suspend fun CodexService.applyAutomaticThreadTitle(
    threadId: String,
    title: String,
    allowedCurrentTitles: Set<String>,
): Boolean {
    val result =
        applyAutomaticThreadTitleSnapshot(
            list = _threads.value,
            threadId = threadId,
            title = title,
            allowedCurrentTitles = allowedCurrentTitles,
        )
    if (!result.applied) return false
    // Do not cache a failed write or publish an old row snapshot after an RPC.
    val generation = connectionGeneration
    try {
        sendThreadNameSetRpc(threadId, title.trim())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("RemodexTitle", "Automatic thread/name/set failed", failure)
        return false
    }
    if (generation != connectionGeneration) return false
    val confirmed = applyAutomaticThreadTitleSnapshot(_threads.value, threadId, title, allowedCurrentTitles)
    if (confirmed.applied) publishThreads(confirmed.threads)
    return true
}

private suspend fun CodexService.generatedThreadTitleOrNull(
    seed: String,
    threadId: String,
    attachmentCount: Int,
): String? {
    val params = linkedMapOf<String, JSONValue>()
    params["message"] = JSONValue.Str(seed)
    params["attachmentCount"] = JSONValue.NumLong(attachmentCount.toLong())
    runtimeModelIdentifierForTurn(threadId)?.trim()?.takeIf { it.isNotEmpty() }?.let { model ->
        params["model"] = JSONValue.Str(model)
    }
    _threads.value.firstOrNull { it.id == threadId }?.gitWorkingDirectory
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { cwd -> params["cwd"] = JSONValue.Str(cwd) }

    return try {
        val response = sendRequestImpl("thread/generateTitle", JSONValue.Obj(params))
        (response.result as? JSONValue.Obj)
            ?.map
            ?.get("title")
            ?.stringValue
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("RemodexTitle", "Automatic thread/generateTitle failed", failure)
        null
    }
}

private suspend fun CodexService.sendThreadNameSetRpc(
    threadId: String,
    name: String,
) {
    sendRequestImpl(
        "thread/name/set",
        JSONValue.Obj(
            mapOf(
                "thread_id" to JSONValue.Str(threadId),
                "name" to JSONValue.Str(name),
            ),
        ),
    )
}

private fun CodexService.hasExistingUserChatMessage(threadId: String): Boolean =
    messageTimelineStore.messagesByThread.value[threadId].orEmpty().any { message ->
        message.role == CodexMessageRole.user && message.kind == CodexMessageKind.chat
    }

private fun upsertThreadTitle(
    list: List<CodexThread>,
    threadId: String,
    title: String,
    createIfMissing: Boolean,
): List<CodexThread> {
    val idx = list.indexOfFirst { it.id == threadId }
    val next =
        if (idx >= 0) {
            list.mapIndexed { i, thread ->
                if (i == idx) thread.copy(title = title, name = title) else thread
            }
        } else if (createIfMissing) {
            list + CodexThread(id = threadId, title = title, name = title)
        } else {
            list
        }
    return sortThreadsForBridge(next)
}

private fun normalizedAutomaticTitleComparisonValue(value: String): String =
    value.trim().lowercase()

private fun normalizedThreadTitleId(threadId: String?): String? =
    threadId?.trim()?.takeIf { it.isNotEmpty() }

private const val IMAGE_REQUEST_TITLE_SEED = "Image request"
