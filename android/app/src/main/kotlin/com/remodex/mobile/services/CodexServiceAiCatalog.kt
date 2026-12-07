package com.remodex.mobile.services

import android.util.Log
import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.CodexTrustedMacRecord
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.ui.mydevices.SidebarComputerNicknameStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout

/** Only display identities leave the phone. Never export pairing/session keys or routes. */
internal fun aiServiceCatalogPayload(
    records: List<CodexTrustedMacRecord>, currentDevice: String, threadId: String?,
    nickname: (String) -> String = { "" },
): JSONValue.Obj {
    require(records.any { it.macDeviceId == currentDevice }) { "Selected service is not paired" }
    require(records.size <= 128 && records.map { it.macDeviceId }.distinct().size == records.size) {
        "Invalid paired service catalog"
    }
    return JSONValue.Obj(mapOf(
        "version" to JSONValue.NumLong(1),
        "currentDeviceId" to JSONValue.Str(currentDevice),
        "currentThreadId" to (threadId?.let(JSONValue::Str) ?: JSONValue.Null),
        "devices" to JSONValue.Arr(records.map { record -> JSONValue.Obj(mapOf(
            "deviceId" to JSONValue.Str(record.macDeviceId),
            "name" to JSONValue.Str(nickname(record.macDeviceId).trim().ifEmpty {
                record.displayName?.trim().orEmpty().ifEmpty { record.macDeviceId }
            }),
        )) }),
    ))
}

internal suspend fun CodexService.syncAiServiceCatalog() {
    var unsupportedGeneration: Long? = null
    var previousError: String? = null
    combine(trustedDevices, currentTrustedMacDeviceId, isSessionReady, activeThreadId) { _, _, _, _ -> Unit }
        .collectLatest {
            while (currentCoroutineContext().isActive && sessionReady) {
                val device = currentTrustedMacDeviceId.value ?: break
                val generation = connectionGeneration
                if (unsupportedGeneration == generation) break
                try {
                    val payload = aiServiceCatalogPayload(trustedDevices.value, device, activeThreadId.value,
                        SidebarComputerNicknameStore::nickname)
                    val response = withTimeout(8_000) {
                        sendGuardedRequest("remodex/aiSessions/catalog/sync", payload) {
                            if (!sessionReady || generation != connectionGeneration || device != normalizedRelayMacDeviceId() ||
                                device != currentTrustedMacDeviceId.value) throw CodexServiceError.Disconnected
                        }
                    }
                    response.error?.let { error ->
                        if (error.code == -32601) unsupportedGeneration = generation
                        throw CodexServiceError.RpcFailure(error)
                    }
                    previousError = null
                } catch (timeout: TimeoutCancellationException) {
                    // This is our own RPC deadline, not cancellation of the parent sync task.
                    currentCoroutineContext().ensureActive()
                    if (previousError != "deadline") Log.w("RemodexAiCatalog", "catalog/sync deadline (8s)", timeout)
                    previousError = "deadline"
                } catch (cancel: CancellationException) { throw cancel
                } catch (error: Exception) {
                    val signature = "${error.javaClass.name}:${error.message}"
                    if (signature != previousError) Log.w("RemodexAiCatalog", "catalog/sync failed", error)
                    previousError = signature
                }
                delay(20_000)
            }
        }
}
