package com.remodex.mobile.ui.turn

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.remodex.mobile.R

@Composable
internal fun ComposerModelSheet(
    runtime: TurnComposerRuntimeControlsState,
    enabled: Boolean,
    pendingEffort: String?,
    saving: Boolean,
    error: String?,
    onSelectModel: (TurnComposerRuntimeOption) -> Unit,
    onSelectEffort: (TurnComposerRuntimeOption) -> Unit,
    onSelectTier: (TurnComposerRuntimeOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val model = runtime.model
    val options = remember(model.options, model.enabled) { composerModelPopupOptions(model).distinctBy { it.id } }
    val selectedIndex = remember(options, model.selected.id) { options.indexOfFirst { it.id == model.selected.id } }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex.coerceAtLeast(0))
    val tiers = runtime.serviceTier
    val fast = tiers.options.firstOrNull { it.id == "fast" }
    val normal = tiers.options.firstOrNull { it.id == TURN_COMPOSER_RUNTIME_AUTO_ID }
    // Size the viewport from the window, not the sheet's changing measured height.
    // Stable bounds keep LazyColumn from repeatedly measuring while the sheet moves.
    val windowHeight = LocalConfiguration.current.screenHeightDp.dp
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val pinControls = windowHeight >= 480.dp * fontScale
    val listHeight = minOf(264.dp, windowHeight * .34f)
    ChatDetailSheet(
        title = stringResource(R.string.composer_model_list_title),
        onDismiss = onDismiss,
        action = {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        },
    ) {
        if (error != null) {
            Text(error, Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        val adjustments: @Composable () -> Unit = {
            HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
            if (fast != null && normal != null) {
                val checked = tiers.selected.id == fast.id
                val target = if (checked) normal else fast
                val canToggle = enabled && tiers.enabled && target.enabled
                Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = canToggle,
                    role = Role.Switch, onValueChange = { onSelectTier(target) })
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.onboarding_feature_fast_title), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge)
                    Switch(checked, onCheckedChange = null, enabled = canToggle)
                }
            }
            key(model.selected.id, runtime.reasoningEffort.options) {
                ComposerEffortSlider(runtime.reasoningEffort, enabled && model.enabled,
                    pendingEffort, onSelectEffort)
            }
        }
            Column(Modifier.fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = if (pinControls) Modifier.fillMaxWidth().heightIn(max = listHeight)
                        else Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    if (model.selected.enabled && selectedIndex < 0) item {
                        Text(stringResource(R.string.composer_current_model, model.selected.label),
                            Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                    }
                    items(options, key = { it.id }, contentType = { "model" }) { option ->
                        ModelChoiceRow(
                            option = option,
                            selected = option.id == model.selected.id && option.id != TURN_COMPOSER_RUNTIME_AUTO_ID,
                            enabled = enabled && option.enabled,
                            onSelect = onSelectModel,
                        )
                    }
                    if (!pinControls) item(key = "runtime-adjustments", contentType = "controls") { adjustments() }
                }
                if (pinControls) {
                    adjustments()
                    Spacer(Modifier.height(8.dp))
                }
            }
    }
}

@Composable
private fun ModelChoiceRow(
    option: TurnComposerRuntimeOption,
    selected: Boolean,
    enabled: Boolean,
    onSelect: (TurnComposerRuntimeOption) -> Unit,
) {
    Surface(shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
    ) {
        ListItem(
            modifier = Modifier.selectable(selected, enabled = enabled, role = Role.RadioButton) {
                if (!selected) onSelect(option)
            },
            headlineContent = {
                Text(option.label, style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            trailingContent = {
                Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    if (selected) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            },
            colors = ListItemDefaults.colors(
                containerColor = androidx.compose.ui.graphics.Color.Transparent,
                headlineColor = if (!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
                    else if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                trailingIconColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
    }
}
