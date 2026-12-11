package com.remodex.mobile.ui.agent

import android.content.ClipData
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import com.composables.icons.lucide.R as LucideR
import com.remodex.mobile.R
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.ui.shared.PressContextMenu
import com.remodex.mobile.ui.shared.PressContextMenuState
import com.remodex.mobile.ui.theme.RemodexModalBottomSheet
import com.remodex.mobile.ui.turn.displayUserMessageBody
import com.remodex.mobile.ui.turn.visibleAssistantText
import kotlinx.coroutines.launch

internal data class MessageForkPoint(val turnId: String, val preview: String)

// Render chunks share one message. Never copy just the chunk under the finger.
internal fun TimelineListItem.actionMessage(): CodexMessage? {
    val source = when (this) {
        is TimelineListItem.Single -> message
        is TimelineListItem.MessageChunk -> message
        else -> return null
    }
    return source.takeIf {
        it.kind == CodexMessageKind.chat && it.role != CodexMessageRole.system && !it.isStreaming
    }
}

internal fun CodexMessage.actionText(): String =
    if (role == CodexMessageRole.user) displayUserMessageBody(text, attachments) else visibleAssistantText()

// The native boundary includes the whole turn. Do not offer it on intermediate assistant updates.
internal fun finalRepliesByTurn(messages: List<CodexMessage>): Map<String, String> = buildMap {
    for (message in messages) {
        if (message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat) {
            message.turnId?.let { put(it, message.id) }
        }
    }
}

internal fun CodexMessage.forkPoint(): MessageForkPoint? {
    if (role != CodexMessageRole.assistant || kind != CodexMessageKind.chat || isStreaming ||
        threadId.startsWith("opencode:") || threadId.startsWith("antigravity:") ||
        turnId.isNullOrBlank() || turnId.startsWith("ipc-turn-")
    ) return null
    return MessageForkPoint(turnId, actionText().trim().take(240))
}

@Composable
internal fun rememberMessageCopy(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.turn_message_action_copy_cd)
    return remember(clipboard, context, scope, label) {
        { text ->
            scope.launch {
                clipboard.setClipEntry(ClipData.newPlainText(label, text).toClipEntry())
                // Android 13 and later already show the system clipboard preview.
                if (Build.VERSION.SDK_INT < 33) {
                    Toast.makeText(context, R.string.turn_message_copied, Toast.LENGTH_SHORT).show()
                }
            }
            Unit
        }
    }
}

@Composable
internal fun MessageCopyButton(text: String, onCopy: (String) -> Unit) {
    IconButton(onClick = { onCopy(text) }, enabled = text.isNotBlank()) {
        Icon(Icons.Outlined.ContentCopy, stringResource(R.string.turn_message_action_copy_cd), Modifier.size(17.dp))
    }
}

@Composable
internal fun MessageActionMenu(
    message: CodexMessage,
    canFork: Boolean,
    forkEnabled: Boolean,
    onFork: (MessageForkPoint) -> Unit,
    onCopy: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    if (message.text.isBlank()) {
        content()
        return
    }
    val menu = remember(message.threadId, message.id) { PressContextMenuState() }
    val haptic = LocalHapticFeedback.current
    val actionsLabel = stringResource(R.string.turn_message_actions)
    var selecting by remember(menu) { mutableStateOf(false) }
    Box(
        Modifier.pointerInput(menu, haptic) {
            detectTapGestures(onLongPress = { point ->
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                menu.press = point.round()
                menu.open()
                menu.press = null
            })
        }.semantics { onLongClick(actionsLabel) { menu.open(); true } },
    ) {
        content()
        PressContextMenu(menu) {
            val text = remember(message) { message.actionText() }
            DropdownMenuItem(
                text = { Text(stringResource(android.R.string.copy)) },
                leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                enabled = text.isNotBlank(),
                onClick = { menu.close(); onCopy(text) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.turn_message_select)) },
                leadingIcon = { Icon(Icons.Outlined.SelectAll, null) },
                enabled = text.isNotBlank(),
                onClick = { menu.close(); selecting = true },
            )
            val point = if (canFork) message.forkPoint() else null
            if (point != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.turn_message_action_fork_cd)) },
                    leadingIcon = { Icon(painterResource(LucideR.drawable.lucide_ic_git_fork), null, Modifier.rotate(90f)) },
                    enabled = forkEnabled,
                    onClick = { menu.close(); onFork(point) },
                )
            }
        }
    }
    if (selecting) MessageSelectionSheet(message.actionText()) { selecting = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessageSelectionSheet(text: String, onDismiss: () -> Unit) {
    RemodexModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.turn_message_select), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.turn_message_select_hint), style = MaterialTheme.typography.bodySmall)
            SelectionContainer(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(text, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
