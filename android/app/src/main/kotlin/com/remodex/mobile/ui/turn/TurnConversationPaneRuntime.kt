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
    threadId: String? = null,
    modelCatalogError: String? = null,
): TurnComposerRuntimeControlsState {
    val selectedId = selectedModelId?.trim()?.takeIf { it.isNotEmpty() }
    val isAntigravity = threadId?.startsWith("antigravity:") ?: (selectedId?.startsWith("antigravity/") == true)
    val scopedModels = models.filter { threadId == null || it.model.startsWith("antigravity/") == isAntigravity }
    val providerSelectedId = selectedId?.takeIf { threadId == null || it.startsWith("antigravity/") == isAntigravity }
    val selectedModel = if (providerSelectedId != null) {
        scopedModels.firstOrNull { it.id == providerSelectedId || it.model == providerSelectedId }
    } else {
        scopedModels.firstOrNull { it.isDefault } ?: scopedModels.firstOrNull()
    }
    val modelOptions =
        scopedModels.map {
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
                } ?: providerSelectedId?.let { TurnComposerRuntimeOption(id = it, label = it) }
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

    val agyFixed = TurnComposerRuntimeSelectorState(
        selected = TurnComposerRuntimeOption(TURN_COMPOSER_RUNTIME_AUTO_ID, autoLabel),
        options = emptyList(), enabled = false,
    )
    return TurnComposerRuntimeControlsState(
        isAntigravity = isAntigravity,
        modelCatalogError = modelCatalogError,
        model = modelState,
        reasoningEffort = if (isAntigravity) agyFixed else reasoningState,
        accessMode =
            TurnComposerRuntimeSelectorState(
                selected = accessOptions.first { it.id == selectedAccessMode.name },
                options = accessOptions,
            ),
        serviceTier =
            if (isAntigravity) agyFixed else TurnComposerRuntimeSelectorState(
                selected =
                    serviceTierOptions.firstOrNull { it.id == selectedServiceTier?.name }
                        ?: serviceTierOptions.first(),
                options = serviceTierOptions,
            ),
    )
}

internal fun formatTurnSendError(
    e: Throwable,
    context: android.content.Context? = null,
    locale: java.util.Locale = java.util.Locale.getDefault(),
): String {
    val chain = generateSequence(e) { it.cause }.take(8).toList()
    val isZh = locale.language.equals("zh", ignoreCase = true)
    fun text(resId: Int, zh: String, en: String, vararg args: Any): String =
        if (context != null) {
            if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
        } else {
            val template = if (isZh) zh else en
            if (args.isEmpty()) template else String.format(locale, template, *args)
        }

    chain.firstOrNull { it is CodexServiceError.ThreadRemovedOnServer }?.let {
        return it.message ?: ""
    }
    chain.firstOrNull { it is CodexServiceError.RpcFailure }?.let { failure ->
        val rpc = failure as CodexServiceError.RpcFailure
        return "${rpc.rpcError.code}: ${rpc.rpcError.message}"
    }
    chain.firstOrNull { it is com.remodex.mobile.core.transport.RelaySocketClosed }?.let { closed ->
        val code = (closed as com.remodex.mobile.core.transport.RelaySocketClosed).code
        return when (code) {
            4004 -> text(
                com.remodex.mobile.R.string.error_bridge_temporarily_unavailable,
                "电脑端桥接服务暂时离线或正在重启，请稍后重试（4004）",
                "Host bridge is temporarily offline or restarting. Retry in a moment (4004).",
            )
            4002 -> text(
                com.remodex.mobile.R.string.error_bridge_session_unavailable,
                "电脑端桥接会话未在线，请确认服务已启动后重试（4002）",
                "Host bridge session is offline. Check the bridge service and retry (4002).",
            )
            4003 -> text(
                com.remodex.mobile.R.string.error_connection_replaced,
                "当前连接已被新的客户端接管，请重新连接后重试（4003）",
                "This connection was replaced by a newer client. Reconnect and retry (4003).",
            )
            4000 -> text(
                com.remodex.mobile.R.string.error_pairing_params_invalid,
                "配对连接参数无效，请重新扫码配对（4000）",
                "Pairing connection parameters are invalid. Scan a new QR code (4000).",
            )
            else -> text(
                com.remodex.mobile.R.string.error_relay_connection_closed,
                "与中继服务的连接已中断（%d），请等待重连后重试",
                "Relay connection closed (%d). Wait for reconnection and retry.",
                code,
            )
        }
    }
    if (chain.any { it === CodexServiceError.Disconnected }) {
        return text(
            com.remodex.mobile.R.string.error_bridge_disconnected,
            "尚未连接到电脑端桥接服务，请等待重连后重试",
            "Not connected to the host bridge. Wait for reconnection and retry.",
        )
    }
    if (chain.any { it is java.util.concurrent.TimeoutException || it is java.net.SocketTimeoutException }) {
        return text(
            com.remodex.mobile.R.string.error_request_timed_out,
            "请求超时，电脑端暂未响应，请稍后重试",
            "Request timed out waiting for the host bridge. Please retry.",
        )
    }
    return when (e) {
        is CodexServiceError -> e.message ?: e.javaClass.simpleName
        else -> e.message ?: e.javaClass.simpleName
    }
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
