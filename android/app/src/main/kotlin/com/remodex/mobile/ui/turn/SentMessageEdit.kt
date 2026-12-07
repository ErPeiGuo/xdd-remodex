package com.remodex.mobile.ui.turn

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.remodex.mobile.R
import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.core.model.CodexMessageDeliveryState
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.data.CodexRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** Separate from the composer draft. The request identity and submitted text survive rotation/dismissal. */
@Serializable
internal data class SentMessageEditDraft(
    val threadId: String, val turnId: String, val itemId: String?,
    val requestId: String = UUID.randomUUID().toString(),
    val fingerprint: String? = null, val texts: List<String> = emptyList(),
    val submitted: Boolean = false, val accepted: Boolean = false,
    val attachmentCount: Int = 0, val running: Boolean = false,
) {
    fun encoded(): String = Json.encodeToString(this)
    fun params() = JSONValue.Obj(buildMap {
        put("threadId", JSONValue.Str(threadId)); put("turnId", JSONValue.Str(turnId))
        itemId?.let { put("itemId", JSONValue.Str(it)) }
        put("requestId", JSONValue.Str(requestId))
        fingerprint?.let { put("fingerprint", JSONValue.Str(it)) }
        put("requireStopped", JSONValue.Bool(true))
        put("texts", JSONValue.Arr(texts.map(JSONValue::Str)))
    })
    fun prepared(data: Map<String, JSONValue>): SentMessageEditDraft {
        require(data["threadId"]?.stringValue == threadId && data["turnId"]?.stringValue == turnId) { "stage=edit_prepare: wrong message identity" }
        val hash = requireNotNull(data["fingerprint"]?.stringValue) { "stage=edit_prepare: missing fingerprint" }
        require(hash.matches(Regex("[a-f0-9]{64}"))) { "stage=edit_prepare: invalid fingerprint" }
        val blocks = requireNotNull(data["texts"]?.arrayValue) { "stage=edit_prepare: missing text blocks" }
            .map { requireNotNull(it.stringValue) { "stage=edit_prepare: invalid text block" } }
        return copy(fingerprint = hash, texts = blocks, itemId = data["itemId"]?.stringValue,
            attachmentCount = data["attachmentCount"]?.intValue ?: 0, running = data["running"]?.boolValue == true)
    }
    fun composerText(block: Int): String = texts.getOrNull(block).orEmpty()
    fun withComposerText(block: Int, text: String): SentMessageEditDraft {
        if (submitted || block !in texts.indices) return this
        return copy(texts = texts.toMutableList().also { it[block] = text })
    }
    fun composerModel(ready: Boolean, busy: Boolean, running: Boolean) = TurnComposerModel(
        enabled = ready, sending = busy, draftText = texts.joinToString("\n"),
        readyAttachmentCount = attachmentCount, hasBlockingAttachments = fingerprint == null || (running && !submitted),
        threadRunning = running && !submitted,
    )
    companion object { fun decode(value: String): SentMessageEditDraft = Json.decodeFromString(value) }
}

internal fun latestEditableMessage(messages: List<CodexMessage>): CodexMessage? =
    messages.lastOrNull { it.role == CodexMessageRole.user }?.takeIf {
        // turn/start confirms the local bubble with a native turn ID before an item
        // echo/history page supplies its item ID. prepareEdit resolves the sole native
        // user item in that exact latest turn; it rejects ambiguous or stale targets.
        it.deliveryState == CodexMessageDeliveryState.confirmed && !it.turnId.isNullOrBlank() &&
            !it.turnId.startsWith("ipc-turn-") && it.structuredUserInputRequest == null
    }

internal suspend fun editRpc(repository: CodexRepository, method: String, draft: SentMessageEditDraft): Map<String, JSONValue> {
    val response = withTimeoutOrNull(90_000) { repository.sendRequest(method, draft.params()) }
        ?: throw java.util.concurrent.TimeoutException("stage=$method: acknowledgement timed out after 90 seconds; verify before retrying")
    response.error?.let { throw CodexServiceError.RpcFailure(it) }
    return response.result?.objectValue ?: error("stage=$method: missing result")
}

internal data class SentMessageEditor(
    val busy: Boolean,
    val failure: Exception?,
    val reload: () -> Unit,
    val submit: () -> Unit,
)

@Composable
internal fun rememberSentMessageEditor(
    repository: CodexRepository,
    draft: SentMessageEditDraft?,
    active: Boolean,
    onChange: (SentMessageEditDraft) -> Unit,
    persistBeforeSubmit: suspend (SentMessageEditDraft) -> Unit,
    onComplete: () -> Unit,
): SentMessageEditor {
    val scope = rememberCoroutineScope()
    val owner = remember(repository) { repository.currentTrustedMacDeviceId.value }
    fun requireSameHost() {
        if (repository.currentTrustedMacDeviceId.value != owner) throw CancellationException("Message edit belongs to another paired host")
    }
    var busy by remember { mutableStateOf(false) }
    var failure by remember(draft?.turnId) { mutableStateOf<Exception?>(null) }
    var prepareAttempt by remember { mutableIntStateOf(0) }
    val currentDraft by rememberUpdatedState(draft)
    LaunchedEffect(active, draft?.requestId, prepareAttempt) {
        val value = currentDraft
        if (active && value != null && value.fingerprint == null) {
            busy = true; failure = null
            try {
                requireSameHost()
                val prepared = value.prepared(editRpc(repository, "remodex/message/prepareEdit", value))
                requireSameHost(); onChange(prepared)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { failure = error; android.util.Log.e("RemodexEdit", "stage=prepare request=${value.requestId}", error) }
            finally { busy = false }
        }
    }
    return SentMessageEditor(busy, failure, reload = { prepareAttempt++ }, submit = submit@{
        val value = currentDraft ?: return@submit
        if (busy) return@submit
        if (value.fingerprint == null) { prepareAttempt++; return@submit }
        busy = true; failure = null
        scope.launch {
            var attempt = value.copy(submitted = true)
            try {
                requireSameHost()
                persistBeforeSubmit(attempt)
                requireSameHost(); onChange(attempt)
                if (!attempt.accepted) {
                    val result = editRpc(repository, "remodex/message/editResend", attempt)
                    requireSameHost()
                    require(result["status"]?.stringValue == "accepted" && result["threadId"]?.stringValue == attempt.threadId) { "stage=edit_ack: invalid acknowledgement" }
                    attempt = attempt.copy(accepted = true); onChange(attempt)
                }
                requireSameHost()
                repository.reconcileEditedConversation(attempt.threadId, attempt.turnId)
                onComplete()
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                failure = error
                val rpc = (error as? CodexServiceError.RpcFailure)?.rpcError
                val details = rpc?.data?.objectValue
                val rejectedBeforeRevert = rpc?.code == -32601 || details?.get("stage")?.stringValue in listOf("edit_validate", "prepared") &&
                    details?.get("errorCode")?.stringValue !in listOf("EDIT_UNCONFIRMED", "EDIT_BUSY", "EDIT_CONFLICT")
                if (!attempt.accepted && rejectedBeforeRevert) onChange(attempt.copy(submitted = false, requestId = UUID.randomUUID().toString()))
                android.util.Log.e("RemodexEdit", "stage=submit request=${value.requestId}", error)
            } finally { busy = false }
        }
    })
}

@Composable
internal fun SentMessageEditHeader(
    draft: SentMessageEditDraft,
    editor: SentMessageEditor,
    block: Int,
    onBlock: (Int) -> Unit,
    onCancel: () -> Unit,
) {
    var detailsOpen by remember(draft.requestId) { mutableStateOf(false) }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(if (draft.submitted) R.string.message_edit_verify else R.string.message_edit_active),
                Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (draft.texts.size > 1) {
                TextButton(enabled = block > 0, onClick = { onBlock(block - 1) }) { Text("‹") }
                Text("${block + 1}/${draft.texts.size}", style = MaterialTheme.typography.labelMedium)
                TextButton(enabled = block < draft.texts.lastIndex, onClick = { onBlock(block + 1) }) { Text("›") }
            }
            IconButton(enabled = !editor.busy, onClick = onCancel) {
                Icon(androidx.compose.material.icons.Icons.Default.Close,
                    stringResource(if (draft.submitted) R.string.message_edit_keep else R.string.message_edit_cancel))
            }
        }
        if (editor.failure != null) {
            val rpc = (editor.failure as? CodexServiceError.RpcFailure)?.rpcError
            val code = rpc?.data?.objectValue?.get("errorCode")?.stringValue
            val hint = when {
                draft.accepted -> R.string.message_edit_history_error
                rpc?.code == -32601 -> R.string.message_edit_unsupported
                code == "EDIT_STALE" -> R.string.message_edit_stale
                code == "EDIT_QUEUE_PENDING" -> R.string.message_edit_queue
                code == "EDIT_RUNNING" -> R.string.message_edit_stop_first
                code == "EDIT_MULTIPLE_INPUTS" -> R.string.message_edit_multiple
                code == "EDIT_NOT_READY" -> R.string.message_edit_not_ready
                draft.fingerprint == null -> R.string.message_edit_read_failed
                else -> R.string.message_edit_failure
            }
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(stringResource(hint), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { detailsOpen = true }) { Text(stringResource(R.string.message_edit_details)) }
                if (draft.fingerprint == null) TextButton(enabled = !editor.busy, onClick = editor.reload) { Text(stringResource(R.string.message_edit_load)) }
            }
        } else {
            Text(stringResource(R.string.message_edit_inline_notice), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (detailsOpen) ChatDetailSheet(stringResource(R.string.message_edit_details), { detailsOpen = false }) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text("${editor.failure?.message}\nrequest=${draft.requestId}\n${(editor.failure as? CodexServiceError.RpcFailure)?.rpcError?.data ?: ""}",
                Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()).padding(20.dp),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
