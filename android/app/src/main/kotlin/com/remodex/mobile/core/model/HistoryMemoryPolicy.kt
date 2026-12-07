package com.remodex.mobile.core.model

/** Budgets cover reclaimable history; unsent work and the reader's current thread are pinned. */
internal object HistoryMemoryPolicy {
    const val RECENT_ROWS = 48
    const val ACTIVE_ROWS = 600
    const val RECENT_BYTES = 512L * 1024
    const val ACTIVE_BYTES = 8L * 1024 * 1024
    const val RECENT_THREADS = 6

    fun protected(row: CodexMessage): Boolean = row.deliveryState != CodexMessageDeliveryState.confirmed ||
        row.isStreaming || row.kind == CodexMessageKind.pendingApproval ||
        row.structuredUserInputRequest?.isLive == true || row.structuredUserInputRequest?.isAnswerableAsync == true

    // UTF-16 strings dominate these records. This is a payload budget, not an exact JVM heap measurement.
    fun weight(row: CodexMessage): Long = 512L + row.text.length.toLong() * 2 +
        row.reasoningSummary.values.sumOf { it.length.toLong() * 2 } +
        row.attachments.sumOf { (it.thumbnailBase64JPEG.length.toLong() + (it.payloadDataURL?.length ?: 0)) * 2 }

    fun tail(rows: List<CodexMessage>, limit: Int = RECENT_ROWS, bytes: Long = RECENT_BYTES): List<CodexMessage> {
        var used = 0L
        var count = 0
        var start = rows.size
        for (i in rows.indices.reversed()) {
            val cost = weight(rows[i])
            // Keep at least one whole record. Never truncate a message body or attachment.
            if (count > 0 && (count >= limit || used + cost > bytes)) break
            start = i
            count++
            used += cost
        }
        if (start == 0) return rows
        return rows.filterIndexed { i, row -> i >= start || protected(row) }
    }

    fun overBudget(rows: List<CodexMessage>): Boolean = rows.size > ACTIVE_ROWS ||
        rows.sumOf(::weight) > ACTIVE_BYTES
}
