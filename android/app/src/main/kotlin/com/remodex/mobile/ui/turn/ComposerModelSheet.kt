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

internal data class AntigravityModelVariant(
    val effortKey: String?,
    val effortLabel: String?,
    val option: TurnComposerRuntimeOption,
)

internal data class AntigravityModelFamily(
    val key: String,
    val displayName: String,
    val variants: List<AntigravityModelVariant>,
) {
    fun containsOption(optionId: String): Boolean = variants.any { it.option.id == optionId }

    fun effortKeyFor(optionId: String): String? = variants.firstOrNull { it.option.id == optionId }?.effortKey

    fun pickOptionForEffort(preferredEffortKey: String?): TurnComposerRuntimeOption {
        if (preferredEffortKey != null) {
            variants.firstOrNull { it.effortKey == preferredEffortKey }?.let { return it.option }
        }
        return variants.firstOrNull { it.effortKey == "high" }?.option
            ?: variants.firstOrNull { it.effortKey == "medium" }?.option
            ?: variants.first().option
    }
}

private val AGY_EFFORT_LABEL_REGEX = Regex("""^(.+?)\s*\((Low|Medium|High|XHigh)\)$""", RegexOption.IGNORE_CASE)
private val AGY_EFFORT_ORDER = listOf("low", "medium", "high", "xhigh")

internal fun groupAntigravityModelOptions(options: List<TurnComposerRuntimeOption>): List<AntigravityModelFamily> {
    val grouped = LinkedHashMap<String, MutableList<AntigravityModelVariant>>()
    val names = LinkedHashMap<String, String>()
    for (option in options) {
        val match = AGY_EFFORT_LABEL_REGEX.matchEntire(option.label.trim())
        if (match != null) {
            val baseName = match.groupValues[1].trim()
            val effortRaw = match.groupValues[2].lowercase()
            val effortLabel = when (effortRaw) {
                "low" -> "Low"
                "medium" -> "Medium"
                "high" -> "High"
                "xhigh" -> "Extra"
                else -> match.groupValues[2]
            }
            val key = baseName.lowercase()
            names.putIfAbsent(key, baseName)
            grouped.getOrPut(key) { mutableListOf() }.add(AntigravityModelVariant(effortRaw, effortLabel, option))
        } else {
            val key = option.id
            names[key] = option.label
            grouped[key] = mutableListOf(AntigravityModelVariant(null, null, option))
        }
    }
    return grouped.map { (key, list) ->
        val sorted = if (list.size > 1 && list.all { it.effortKey != null }) {
            list.sortedBy { AGY_EFFORT_ORDER.indexOf(it.effortKey).let { idx -> if (idx >= 0) idx else Int.MAX_VALUE } }
        } else {
            list
        }
        AntigravityModelFamily(key = key, displayName = names[key].orEmpty(), variants = sorted)
    }
}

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
    val codexOptions = remember(options) { options.filterNot { it.id.startsWith("antigravity/") } }
    val agyOptions = remember(options) { options.filter { it.id.startsWith("antigravity/") } }
    val agyFamilies = remember(agyOptions) { groupAntigravityModelOptions(agyOptions) }
    val hasBothProviders = codexOptions.isNotEmpty() && agyOptions.isNotEmpty()
    var showingAgy by remember(hasBothProviders, model.selected.id) {
        mutableStateOf(
            when {
                model.selected.id.startsWith("antigravity/") -> true
                codexOptions.isEmpty() && agyOptions.isNotEmpty() -> true
                else -> false
            },
        )
    }
    val selectedAgyFamily = remember(agyFamilies, model.selected.id) {
        agyFamilies.firstOrNull { it.containsOption(model.selected.id) }
    }
    val selectedAgyEffortKey = remember(selectedAgyFamily, model.selected.id) {
        selectedAgyFamily?.effortKeyFor(model.selected.id)
    }
    val selectedIndex = remember(showingAgy, codexOptions, agyFamilies, model.selected.id) {
        if (showingAgy) agyFamilies.indexOfFirst { it.containsOption(model.selected.id) }
        else codexOptions.indexOfFirst { it.id == model.selected.id }
    }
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
        val visibleError = error ?: runtime.modelCatalogError
        if (visibleError != null) {
            Text(visibleError, Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (hasBothProviders) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = !showingAgy,
                    onClick = { showingAgy = false },
                    label = { Text("Codex") },
                )
                FilterChip(
                    selected = showingAgy,
                    onClick = { showingAgy = true },
                    label = { Text("Antigravity") },
                )
            }
        }
        val adjustments: @Composable () -> Unit = {
            if (showingAgy) {
                val activeFamily = selectedAgyFamily
                if (activeFamily != null && activeFamily.variants.size >= 2 && activeFamily.variants.all { it.effortKey != null }) {
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    val effortOptions = activeFamily.variants.map { variant ->
                        TurnComposerRuntimeOption(
                            id = variant.effortKey.orEmpty(),
                            label = variant.effortLabel.orEmpty(),
                            enabled = variant.option.enabled,
                        )
                    }
                    val selectedEffortOption = effortOptions.firstOrNull { it.id == selectedAgyEffortKey } ?: effortOptions.first()
                    val agyEffortState = TurnComposerRuntimeSelectorState(
                        selected = selectedEffortOption,
                        options = effortOptions,
                        enabled = enabled && model.enabled,
                    )
                    key(activeFamily.key, selectedEffortOption.id) {
                        ComposerEffortSlider(
                            state = agyEffortState,
                            enabled = enabled && model.enabled,
                            pendingEffort = null,
                            onSelect = { chosen ->
                                val target = activeFamily.variants.firstOrNull { it.effortKey == chosen.id }?.option
                                if (target != null && target.id != model.selected.id) onSelectModel(target)
                            },
                        )
                    }
                }
            } else {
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
        }
            Column(Modifier.fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = if (pinControls) Modifier.fillMaxWidth().heightIn(max = listHeight)
                        else Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    if (model.selected.enabled && selectedIndex < 0 &&
                        model.selected.id.startsWith("antigravity/") == showingAgy) item {
                        Text(stringResource(R.string.composer_current_model, model.selected.label),
                            Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                    }
                    if (showingAgy) {
                        items(agyFamilies, key = { it.key }, contentType = { "model" }) { family ->
                            val isSelected = family.containsOption(model.selected.id)
                            val targetOption = remember(family, selectedAgyEffortKey) {
                                family.pickOptionForEffort(selectedAgyEffortKey)
                            }
                            ModelChoiceRow(
                                option = targetOption.copy(label = family.displayName),
                                selected = isSelected,
                                enabled = enabled && targetOption.enabled,
                                onSelect = { onSelectModel(targetOption) },
                            )
                        }
                    } else {
                        items(codexOptions, key = { it.id }, contentType = { "model" }) { option ->
                            ModelChoiceRow(
                                option = option,
                                selected = option.id == model.selected.id && option.id != TURN_COMPOSER_RUNTIME_AUTO_ID,
                                enabled = enabled && option.enabled,
                                onSelect = onSelectModel,
                            )
                        }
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
