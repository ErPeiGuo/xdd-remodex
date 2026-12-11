package com.remodex.mobile.services

import com.remodex.mobile.R
import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.RPCMessage
import com.remodex.mobile.core.model.UsageStatusRefreshPolicy
import com.remodex.mobile.core.transport.ConnectionState
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Account rate limits (`account/rateLimits/read`, `account/rateLimits/updated`).
 * Parity with [CodexService+Status.swift](../../../../../../../../CodexMobile/CodexMobile/Services/CodexService+Status.swift).
 */
internal fun CodexService.handleRateLimitsUpdatedParams(params: Map<String, JSONValue>?) {
    if (params == null) return
    synchronized(rateLimitRefreshGuard) {
        try {
            if (!sessionReady || rateLimitRefreshGuard.awaitingReconnect) return
            val incoming = RateLimitPayloadCodec.decodeRateLimitBuckets(params)
            if (incoming.isEmpty()) return
            _rateLimitBuckets.value = RateLimitPayloadCodec.mergeRateLimitBuckets(_rateLimitBuckets.value, incoming)
                .sortedBy { it.sortDurationMins }
            rateLimitRefreshGuard.pushed(incoming)
            _hasResolvedRateLimitsSnapshot.value = true
            // Rolling quota updates do not prove that the last full read (including cards) succeeded.
        } catch (failure: Exception) {
            android.util.Log.e("RemodexUsage", "operation=account/rateLimits/updated stage=decode attempt=1", failure)
        }
    }
}

internal suspend fun CodexService.refreshRateLimitsForRepository() =
    withContext(Dispatchers.IO) {
        refreshRateLimitsInternal(force = true)
    }

internal suspend fun CodexService.refreshUsageStatusForRepository(threadId: String?, force: Boolean) =
    withContext(Dispatchers.IO) {
        refreshRateLimitsInternal(force)
        val tid = threadId?.trim().orEmpty()
        if (tid.isNotEmpty()) {
            refreshContextWindowUsageInternal(tid)
        }
    }

internal fun CodexService.shouldAutoRefreshUsageStatusForRepository(threadId: String?): Boolean =
    UsageStatusRefreshPolicy.shouldAutoRefresh(
        sessionReady = sessionReady,
        connected = _connectionState.value is ConnectionState.Connected,
        threadId = threadId,
        contextWindowUsageByThread = _contextWindowUsageByThread.value,
        hasResolvedRateLimitsSnapshot = _hasResolvedRateLimitsSnapshot.value,
    )

internal suspend fun CodexService.refreshRateLimitsInternal(force: Boolean = false) {
    val ticket = synchronized(rateLimitRefreshGuard) {
        if (!sessionReady) return
        val request = rateLimitRefreshGuard.begin(connectionGeneration, force) ?: return
        _isLoadingRateLimits.value = true
        request
    }
    var stage = "request"
    var attempts = 0
    try {
        val response = fetchRateLimitsWithCompatRetry { params ->
            attempts++
            sendRequestImpl("account/rateLimits/read", params)
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        stage = "decode"
        val resultObject = response.result?.objectValue
            ?: throw CodexServiceError.InvalidResponse("account/rateLimits/read response missing payload")
        // Decode all parts before publishing any part; malformed cards must not create a false success time.
        val details = AccountUsageDetailsCodec.decode(resultObject)
        val buckets = RateLimitPayloadCodec.decodeRateLimitBuckets(resultObject)
        synchronized(rateLimitRefreshGuard) {
            if (!sessionReady || !rateLimitRefreshGuard.isCurrent(ticket, connectionGeneration)) return
            _rateLimitBuckets.value = RateLimitPayloadCodec.mergeRateLimitBuckets(buckets, ticket.pushedBuckets)
                .sortedBy { it.sortDurationMins }
            _accountUsageDetails.value = details.copy(lastSuccessfulReadAt = java.time.Instant.now())
            _hasResolvedRateLimitsSnapshot.value = true
            _rateLimitsErrorMessage.value = null
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        synchronized(rateLimitRefreshGuard) { rateLimitRefreshGuard.cancel(ticket) }
        throw cancelled
    } catch (failure: Exception) {
        val code = (failure as? CodexServiceError.RpcFailure)?.rpcError?.code
        android.util.Log.e("RemodexUsage", "operation=account/rateLimits/read stage=$stage attempts=$attempts rpcCode=$code", failure)
        synchronized(rateLimitRefreshGuard) {
            if (sessionReady && rateLimitRefreshGuard.isCurrent(ticket, connectionGeneration)) {
                // Keep the previous successful data/time, explicitly accompanied by the refresh failure.
                _rateLimitsErrorMessage.value = failure.message?.takeIf { it.isNotBlank() }
                    ?: appContext.getString(R.string.usage_rate_limits_load_failed)
            }
        }
    } finally {
        synchronized(rateLimitRefreshGuard) {
            if (rateLimitRefreshGuard.isCurrent(ticket, connectionGeneration)) _isLoadingRateLimits.value = false
            rateLimitRefreshGuard.finish(ticket)
        }
    }
}

internal suspend fun fetchRateLimitsWithCompatRetry(request: suspend (JSONValue) -> RPCMessage): RPCMessage {
    return try {
        request(JSONValue.Obj(mapOf("excludeResetCreditDetails" to JSONValue.Bool(false))))
    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
    catch (first: Exception) {
        if (!shouldRetryRateLimitsWithEmptyParams(first)) throw first
        try { request(JSONValue.Obj(emptyMap())) }
        catch (failure: Exception) {
            if (failure !== first) failure.addSuppressed(first)
            throw failure
        }
    }
}

private fun shouldRetryRateLimitsWithEmptyParams(e: Throwable): Boolean {
    val rpc = (e as? CodexServiceError.RpcFailure)?.rpcError ?: return false
    if (rpc.code != -32602 && rpc.code != -32600) return false
    val lowered = rpc.message.lowercase()
    return lowered.contains("invalid params") ||
        lowered.contains("invalid param") ||
        lowered.contains("failed to parse") ||
        lowered.contains("expected") ||
        lowered.contains("missing field `params`") ||
        lowered.contains("missing field params")
}

internal suspend fun CodexService.refreshAntigravityAccountForRepository(force: Boolean = false) =
    withContext(Dispatchers.IO) {
        refreshAntigravityAccountInternal(force)
    }

private const val ANTIGRAVITY_ACCOUNT_COOLDOWN_MS = 30_000L

internal suspend fun CodexService.refreshAntigravityAccountInternal(force: Boolean = false) {
    val generation: Long
    synchronized(antigravityAccountLock) {
        if (!sessionReady) return
        if (antigravityAccountInFlight) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && _antigravityAccount.value != null && now - antigravityAccountLastFetchMs < ANTIGRAVITY_ACCOUNT_COOLDOWN_MS) {
            return
        }
        antigravityAccountInFlight = true
        _isLoadingAntigravityAccount.value = true
        generation = connectionGeneration
    }
    try {
        val response = sendRequestImpl("remodex/antigravity/account/read", JSONValue.Obj(emptyMap()))
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val resultObject = response.result?.objectValue
            ?: throw CodexServiceError.InvalidResponse("Antigravity account response missing result")
        val snapshot = com.remodex.mobile.core.model.decodeAntigravityAccountSnapshot(resultObject)
        synchronized(antigravityAccountLock) {
            if (!sessionReady || connectionGeneration != generation) return
            _antigravityAccount.value = snapshot
            _antigravityAccountError.value = null
            antigravityAccountLastFetchMs = android.os.SystemClock.elapsedRealtime()
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("RemodexAntigravity", "operation=remodex/antigravity/account/read stage=refresh", failure)
        synchronized(antigravityAccountLock) {
            if (sessionReady && connectionGeneration == generation) {
                _antigravityAccountError.value = failure.message?.takeIf { it.isNotBlank() }
                    ?: failure.javaClass.simpleName
            }
        }
    } finally {
        synchronized(antigravityAccountLock) {
            antigravityAccountInFlight = false
            _isLoadingAntigravityAccount.value = false
        }
    }
}

internal fun CodexService.clearAccountQuota(waitForReconnect: Boolean = false) {
    synchronized(rateLimitRefreshGuard) {
        rateLimitRefreshGuard.reset(waitForReconnect)
        _accountUsageDetails.value = com.remodex.mobile.core.model.AccountUsageDetails()
        _rateLimitBuckets.value = emptyList()
        _isLoadingRateLimits.value = false
        _rateLimitsErrorMessage.value = null
        _hasResolvedRateLimitsSnapshot.value = false
    }
    synchronized(antigravityAccountLock) {
        antigravityAccountInFlight = false
        antigravityAccountLastFetchMs = 0L
        _antigravityAccount.value = null
        _isLoadingAntigravityAccount.value = false
        _antigravityAccountError.value = null
    }
}
