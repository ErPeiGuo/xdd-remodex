package com.remodex.mobile.ui.sidebar

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.remodex.mobile.R
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.data.CodexRepository
import com.remodex.mobile.data.ThreadHostAction
import com.remodex.mobile.services.ThreadBusyException
import com.remodex.mobile.ui.shared.DialogConfirmButton
import com.remodex.mobile.ui.theme.RemodexAlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class PendingThreadAction(val thread: CodexThread, val action: ThreadHostAction)

@Composable
internal fun ThreadActionDialog(
    repository: CodexRepository,
    pending: PendingThreadAction,
    deviceId: String?,
    running: Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(pending) { mutableStateOf(false) }
    var error by remember(pending) { mutableStateOf<Int?>(null) }
    val deleting = pending.action == ThreadHostAction.Delete
    RemodexAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(if (deleting) R.string.thread_delete_title else R.string.thread_archive_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pending.thread.displayTitle, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (deleting) R.string.thread_delete_message else R.string.thread_archive_message))
                val message = if (running) R.string.thread_action_running else error
                if (message != null) Text(stringResource(message), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            DialogConfirmButton(
                destructive = deleting,
                enabled = deviceId != null && !busy && !running && error == null,
                onClick = {
                    if (busy || deviceId == null) return@DialogConfirmButton
                    busy = true
                    scope.launch {
                        try {
                            repository.performThreadAction(pending.thread.id, deviceId, pending.action)
                            onDismiss()
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            Log.e("RemodexThread", "operation=${pending.action.method}", failure)
                            error = if (failure is ThreadBusyException) R.string.thread_action_running else R.string.thread_action_failed
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text(stringResource(when {
                    deleting && busy -> R.string.thread_deleting
                    deleting -> R.string.thread_delete_permanently
                    busy -> R.string.sidebar_project_archive_busy
                    else -> R.string.thread_archive
                }))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(if (error == null) android.R.string.cancel else android.R.string.ok))
            }
        },
    )
}
