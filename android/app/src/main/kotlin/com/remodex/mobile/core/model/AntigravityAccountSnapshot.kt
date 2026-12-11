package com.remodex.mobile.core.model

import com.remodex.mobile.core.error.CodexServiceError
import java.time.Instant
import kotlin.math.roundToInt

data class AntigravityQuotaBucket(
    val name: String,
    val remaining: Double,
    val resetAt: Instant?,
    val id: String? = null,
    val window: String? = null,
) {
    val remainingPercent: Int
        get() = (remaining * 100.0).roundToInt().coerceIn(0, 100)

    val isWeekly: Boolean
        get() = window.equals("weekly", ignoreCase = true) ||
            id?.contains("weekly", ignoreCase = true) == true ||
            name.contains("week", ignoreCase = true)

    val isFiveHour: Boolean
        get() = window.equals("5h", ignoreCase = true) ||
            id?.contains("5h", ignoreCase = true) == true ||
            name.contains("five hour", ignoreCase = true) ||
            name.contains("5h", ignoreCase = true)
}

data class AntigravityQuotaGroup(
    val name: String,
    val buckets: List<AntigravityQuotaBucket>,
    val description: String = "",
) {
    val weeklyBucket: AntigravityQuotaBucket?
        get() = buckets.firstOrNull { it.isWeekly }

    val fiveHourBucket: AntigravityQuotaBucket?
        get() = buckets.firstOrNull { it.isFiveHour }
}

data class AntigravityAccountSnapshot(
    val enabled: Boolean,
    val groups: List<AntigravityQuotaGroup> = emptyList(),
    val observedAt: Instant? = null,
    val accountName: String? = null,
    val accountEmail: String? = null,
    val tierName: String? = null,
    val planName: String? = null,
) {
    val subscriptionLabel: String?
        get() = tierName?.takeIf { it.isNotBlank() } ?: planName?.takeIf { it.isNotBlank() }

    val identityLabel: String?
        get() = accountEmail?.takeIf { it.isNotBlank() } ?: accountName?.takeIf { it.isNotBlank() }
    fun groupForModel(modelId: String?): AntigravityQuotaGroup? {
        if (groups.isEmpty()) return null
        val normalized = modelId?.lowercase().orEmpty()
        if (normalized.isNotEmpty()) {
            val isThirdParty = normalized.contains("claude") || normalized.contains("gpt") ||
                normalized.contains("sonnet") || normalized.contains("opus")
            if (isThirdParty) {
                groups.firstOrNull { g ->
                    val n = g.name.lowercase()
                    n.contains("claude") || n.contains("gpt") || n.contains("3p")
                }?.let { return it }
            }
            if (normalized.contains("gemini") || normalized.contains("neon") ||
                normalized.contains("carbon") || normalized.contains("hydrogen") ||
                normalized.contains("argon") || normalized.contains("orchestrator")) {
                groups.firstOrNull { g -> g.name.lowercase().contains("gemini") }?.let { return it }
            }
        }
        return groups.minByOrNull { g ->
            g.weeklyBucket?.remaining ?: g.buckets.minOfOrNull { it.remaining } ?: 1.0
        }
    }

    fun weeklyBucketForModel(modelId: String?): AntigravityQuotaBucket? {
        val group = groupForModel(modelId)
        return group?.weeklyBucket
            ?: group?.buckets?.firstOrNull()
            ?: groups.mapNotNull { it.weeklyBucket }.minByOrNull { it.remaining }
            ?: groups.flatMap { it.buckets }.minByOrNull { it.remaining }
    }

    fun fiveHourBucketForModel(modelId: String?): AntigravityQuotaBucket? {
        val group = groupForModel(modelId)
        return group?.fiveHourBucket
            ?: groups.mapNotNull { it.fiveHourBucket }.minByOrNull { it.remaining }
    }
}

internal fun decodeAntigravityQuotaGroups(result: Map<String, JSONValue>): List<AntigravityQuotaGroup> {
    fun invalid(): Nothing = throw CodexServiceError.InvalidResponse("Invalid Antigravity quota response")
    return (result["groups"]?.arrayValue ?: invalid()).map { group ->
        val row = group.objectValue ?: invalid()
        AntigravityQuotaGroup(
            name = row["name"]?.stringValue ?: invalid(),
            description = row["description"]?.stringValue.orEmpty(),
            buckets = (row["buckets"]?.arrayValue ?: invalid()).map { entry ->
                val bucket = entry.objectValue ?: invalid()
                val fraction = bucket["remainingFraction"]?.doubleValue ?: invalid()
                if (!fraction.isFinite() || fraction !in 0.0..1.0) invalid()
                val reset = bucket["resetAt"]?.stringValue?.let { value ->
                    try { Instant.parse(value) }
                    catch (cause: Exception) {
                        throw CodexServiceError.InvalidResponse("Invalid Antigravity reset time").also { it.initCause(cause) }
                    }
                }
                AntigravityQuotaBucket(
                    name = bucket["name"]?.stringValue ?: invalid(),
                    remaining = fraction,
                    resetAt = reset,
                    id = bucket["id"]?.stringValue,
                    window = bucket["window"]?.stringValue,
                )
            },
        )
    }
}

internal fun decodeAntigravityAccountSnapshot(result: Map<String, JSONValue>): AntigravityAccountSnapshot {
    val enabled = result["enabled"]?.boolValue
        ?: throw CodexServiceError.InvalidResponse("Antigravity account response missing enabled")
    val observedAt = result["observedAt"]?.stringValue?.let { value ->
        runCatching { Instant.parse(value) }.getOrNull()
    }
    val accountName = result["accountName"]?.stringValue?.takeIf { it.isNotBlank() }
    val accountEmail = result["accountEmail"]?.stringValue?.takeIf { it.isNotBlank() }
    val tierName = result["tierName"]?.stringValue?.takeIf { it.isNotBlank() }
    val planName = result["planName"]?.stringValue?.takeIf { it.isNotBlank() }
    return if (enabled) {
        AntigravityAccountSnapshot(
            enabled = true,
            groups = decodeAntigravityQuotaGroups(result),
            observedAt = observedAt ?: Instant.now(),
            accountName = accountName,
            accountEmail = accountEmail,
            tierName = tierName,
            planName = planName,
        )
    } else {
        AntigravityAccountSnapshot(enabled = false, groups = emptyList(), observedAt = observedAt)
    }
}
