package com.remodex.mobile.ui.turn

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexAccessMode
import com.remodex.mobile.core.model.CodexModelOption
import com.remodex.mobile.core.model.CodexServiceTier

internal data class ReasoningEffortTitleStrings(
    val low: String,
    val medium: String,
    val high: String,
    val xhigh: String,
)

private fun reasoningEffortMenuLabel(
    effortId: String,
    titles: ReasoningEffortTitleStrings,
    bridgeDescription: String,
): Pair<String, String?> {
    val key = effortId.trim().lowercase().replace('-', '_').replace(' ', '_')
    val desc = bridgeDescription.trim()
    val knownTitle =
        when (key) {
            "low" -> titles.low
            "medium", "mid" -> titles.medium
            "high" -> titles.high
            "xhigh", "extra_high" -> titles.xhigh
            "none" -> "None"
            "minimal" -> "Minimal"
            "max" -> "Max"
            "ultra" -> "Ultra"
            else -> null
        }
    return if (knownTitle != null) {
        knownTitle to desc.takeIf { it.isNotEmpty() }
    } else {
        effortId.replaceFirstChar { it.uppercaseChar() } to desc.takeIf { it.isNotEmpty() }
    }
}

internal fun buildRuntimeControlsState(
    models: List<CodexModelOption>,
    isLoadingModels: Boolean,
    selectedModelId: String?,
    selectedReasoningEffort: String?,
    selectedAccessMode: CodexAccessMode,
    selectedServiceTier: CodexServiceTier?,
    loadingLabel: String,
    modelFallbackLabel: String,
    noModelsLabel: String,
    autoLabel: String,
    normalTierLabel: String,
    reasoningEffortTitles: ReasoningEffortTitleStrings,
): TurnComposerRuntimeControlsState {
    val selectedId = selectedModelId?.trim()?.takeIf { it.isNotEmpty() }
    val selectedModel = if (selectedId != null) {
        models.firstOrNull { it.id == selectedId || it.model == selectedId }
    } else {
        models.firstOrNull { it.isDefault } ?: models.firstOrNull()
    }
    val modelOptions =
        models.map {
            TurnComposerRuntimeOption(
                id = it.id,
                label = it.displayName.ifBlank { it.model.ifBlank { it.id } },
                detail = it.description.takeIf { desc -> desc.isNotBlank() },
            )
        }
    val modelState =
        TurnComposerRuntimeSelectorState(
            selected =
                selectedModel?.let {
                    TurnComposerRuntimeOption(
                        id = it.id,
                        label = it.displayName.ifBlank { it.model.ifBlank { it.id } },
                        detail = it.description.takeIf { desc -> desc.isNotBlank() },
                    )
                } ?: selectedId?.let { TurnComposerRuntimeOption(id = it, label = it) }
                ?: TurnComposerRuntimeOption(
                    id = TURN_COMPOSER_RUNTIME_AUTO_ID,
                    label = if (isLoadingModels) loadingLabel else modelFallbackLabel,
                    enabled = false,
                ),
            options = modelOptions.ifEmpty { listOf(TurnComposerRuntimeOption(TURN_COMPOSER_RUNTIME_AUTO_ID, noModelsLabel, enabled = false)) },
            enabled = modelOptions.isNotEmpty() && !isLoadingModels,
        )

    val reasoningOptions =
        selectedModel?.supportedReasoningEfforts.orEmpty().map {
            val (label, detail) =
                reasoningEffortMenuLabel(it.reasoningEffort, reasoningEffortTitles, it.description)
            TurnComposerRuntimeOption(
                id = it.reasoningEffort,
                label = label,
                detail = detail,
            )
        }
    val reasoningState =
        TurnComposerRuntimeSelectorState(
            selected =
                reasoningOptions.firstOrNull { it.id == selectedReasoningEffort }
                    ?: selectedReasoningEffort?.let {
                        TurnComposerRuntimeOption(it, reasoningEffortMenuLabel(it, reasoningEffortTitles, "").first)
                    }
                    ?: TurnComposerRuntimeOption(TURN_COMPOSER_RUNTIME_AUTO_ID, autoLabel, enabled = false),
            options =
                listOf(TurnComposerRuntimeOption(TURN_COMPOSER_RUNTIME_AUTO_ID, autoLabel)) + reasoningOptions,
            enabled = reasoningOptions.isNotEmpty(),
        )

    val accessOptions =
        CodexAccessMode.entries.map {
            TurnComposerRuntimeOption(
                id = it.name,
                label = it.displayName,
                detail = it.menuTitle,
            )
        }
    val serviceTierOptions =
        listOf(TurnComposerRuntimeOption(TURN_COMPOSER_RUNTIME_AUTO_ID, normalTierLabel)) +
            CodexServiceTier.entries.map {
                TurnComposerRuntimeOption(
                    id = it.name,
                    label = it.displayName,
                    detail = it.description,
                )
            }

    return TurnComposerRuntimeControlsState(
        model = modelState,
        reasoningEffort = reasoningState,
        accessMode =
            TurnComposerRuntimeSelectorState(
                selected = accessOptions.first { it.id == selectedAccessMode.name },
                options = accessOptions,
            ),
        serviceTier =
            TurnComposerRuntimeSelectorState(
                selected =
                    serviceTierOptions.firstOrNull { it.id == selectedServiceTier?.name }
                        ?: serviceTierOptions.first(),
                options = serviceTierOptions,
            ),
    )
}

internal fun formatTurnSendError(e: Throwable): String =
    when (e) {
        is CodexServiceError.ThreadRemovedOnServer -> e.message ?: ""
        is CodexServiceError.RpcFailure -> "${e.rpcError.code}: ${e.rpcError.message}"
        is CodexServiceError -> e.message ?: e.javaClass.simpleName
        else -> e.message ?: e.javaClass.simpleName
    }

internal fun formatVoiceTranscriptionError(
    e: Throwable,
    fallbackMessage: String,
): String =
    when (e) {
        is CodexServiceError.RpcFailure ->
            e.rpcError.message.trim().ifEmpty { fallbackMessage }
        is CodexServiceError ->
            e.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackMessage
        else ->
            e.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackMessage
    }

internal suspend fun reportSettingFailure(onError: (String) -> Unit, stage: String = "thread/settings/update", action: suspend () -> Unit) {
    try { action() } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
    catch (failure: Exception) {
        android.util.Log.e("RemodexRuntime", stage, failure)
        onError(formatTurnSendError(failure))
    }
}
