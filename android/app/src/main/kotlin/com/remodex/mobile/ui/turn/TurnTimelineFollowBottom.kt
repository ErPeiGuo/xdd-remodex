package com.remodex.mobile.ui.turn

internal fun shouldFollowTimelineBottom(
    totalItemsCount: Int,
    lastVisibleItemIndex: Int?,
    thresholdItems: Int = 2,
): Boolean {
    if (totalItemsCount <= 0) return true
    val lastVisible = lastVisibleItemIndex ?: return false
    val threshold = thresholdItems.coerceAtLeast(0)
    return lastVisible >= totalItemsCount - 1 - threshold
}

/** Pixel distance, including the composer inset; message indices cannot measure a tall row. */
internal fun timelineBottomOverflow(
    totalItemsCount: Int,
    lastVisibleIndex: Int?,
    lastOffset: Int,
    lastSize: Int,
    viewportEnd: Int,
    afterPadding: Int,
): Int? {
    if (totalItemsCount == 0) return 0
    if (lastVisibleIndex != totalItemsCount - 1) return null
    return lastOffset + lastSize + afterPadding - viewportEnd
}

internal sealed interface TimelineBottomScroll {
    data class ByPixels(val pixels: Int) : TimelineBottomScroll
    data class ToItem(val index: Int) : TimelineBottomScroll
}

/** Only advance toward the bottom; resuming follow after a gesture must not move a settled list. */
internal fun timelineBottomScroll(
    following: Boolean,
    dragging: Boolean,
    scrolling: Boolean,
    canScrollForward: Boolean,
    totalItemsCount: Int,
    lastVisibleIndex: Int?,
    lastOffset: Int,
    lastSize: Int,
    viewportEnd: Int,
    afterPadding: Int,
): TimelineBottomScroll? {
    if (!following || dragging || scrolling || !canScrollForward || totalItemsCount <= 0 || lastVisibleIndex == null) return null
    val overflow = timelineBottomOverflow(
        totalItemsCount, lastVisibleIndex, lastOffset, lastSize, viewportEnd, afterPadding,
    ) ?: return TimelineBottomScroll.ToItem(totalItemsCount - 1)
    return if (overflow > 0) TimelineBottomScroll.ByPixels(overflow) else null
}

/**
 * Exponentially damped single-frame scroll step (frame-rate independent).
 * Smooths both per-line streaming growth and newly inserted cards without restarting tweens,
 * snapping cleanly to 0 for sub-2px remainders so `!canScrollForward` settles accurately.
 */
internal fun computeDampedBottomScrollStep(
    overflowPx: Int,
    dtNanos: Long,
    minStepPx: Float = 2.5f,
): Float {
    if (overflowPx <= 0) return 0f
    if (overflowPx <= 2) return overflowPx.toFloat()
    val clampedDtSec = dtNanos.coerceIn(4_000_000L, 50_000_000L) / 1_000_000_000f
    val factor = 1f - kotlin.math.exp(-22f * clampedDtSec)
    return (overflowPx * factor)
        .coerceAtLeast(minStepPx)
        .coerceAtMost(overflowPx.toFloat())
}

/**
 * Wait until actual timeline rows are prepared before consuming the one-shot initial jump
 * to the bottom. A loading header ("load earlier") or transient status row alone must not
 * lock the list at index 0 while history messages are still being prepared asynchronously.
 */
internal fun shouldPerformInitialTimelineBottomScroll(
    lastTimelineListIndex: Int,
    hasTimelineItems: Boolean,
    hasActivityRow: Boolean,
    historyReady: Boolean,
    seekingContent: Boolean,
): Boolean {
    if (lastTimelineListIndex < 0) return false
    if (seekingContent) return false
    return hasTimelineItems || (historyReady && hasActivityRow)
}
