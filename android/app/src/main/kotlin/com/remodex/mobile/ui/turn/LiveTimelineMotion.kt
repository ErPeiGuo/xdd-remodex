package com.remodex.mobile.ui.turn

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexMessageKind
import com.remodex.mobile.core.model.CodexMessageRole
import com.remodex.mobile.ui.agent.TimelineListItem
import kotlinx.coroutines.delay

private const val MAX_TRACKED_ENTER_TIMESTAMPS = 48
private const val MAX_TRACKED_ASSISTANT_LENGTHS = 64
private const val LIVE_ENTER_WINDOW_NANOS = 600_000_000L
private const val STREAM_REVEAL_TICK_MILLIS = 28L
private const val ASSISTANT_PROSE_ENTER_MILLIS = 155
private const val CARD_ENTER_MILLIS = 195
private const val TRANSIENT_STATUS_ENTER_MILLIS = 160
private const val MAX_FENCE_LINE_JUMP_CHARS = 32
private const val MAX_ASCII_WORD_LOOKAHEAD = 4

/** Marks ephemeral intermediate streaming prefixes so they do not evict settled entries from [timelineMarkdownCache]. */
internal val LocalEphemeralMarkdownStream = staticCompositionLocalOf { false }

internal val LocalLiveTimelineMotion = staticCompositionLocalOf<LiveTimelineMotionController?> { null }

private data class TimelineItemDescriptor(
    val stableKey: String,
    val renderId: String,
    val parentMessageId: String?,
    val isGrowableAssistant: Boolean,
    val isStreamingAssistant: Boolean,
    val isChunkSplitCandidate: Boolean,
    val isLastChunk: Boolean,
)

private fun TimelineListItem.describe(): TimelineItemDescriptor = when (this) {
    is TimelineListItem.Single -> TimelineItemDescriptor(
        stableKey = stableKey,
        renderId = message.id,
        parentMessageId = message.id,
        isGrowableAssistant = message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat,
        isStreamingAssistant = message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat && message.isStreaming,
        isChunkSplitCandidate = false,
        isLastChunk = true,
    )
    is TimelineListItem.MessageChunk -> TimelineItemDescriptor(
        stableKey = stableKey,
        renderId = stableKey,
        parentMessageId = message.id,
        isGrowableAssistant = isLastChunk && message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat,
        isStreamingAssistant = isLastChunk && message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat && message.isStreaming,
        isChunkSplitCandidate = true,
        isLastChunk = isLastChunk,
    )
    is TimelineListItem.AssistantWorkGroup -> TimelineItemDescriptor(
        stableKey = stableKey,
        renderId = stableKey,
        parentMessageId = null,
        isGrowableAssistant = false,
        isStreamingAssistant = false,
        isChunkSplitCandidate = false,
        isLastChunk = true,
    )
    is TimelineListItem.CommandExecutionGroup -> TimelineItemDescriptor(
        stableKey = stableKey,
        renderId = stableKey,
        parentMessageId = null,
        isGrowableAssistant = false,
        isStreamingAssistant = false,
        isChunkSplitCandidate = false,
        isLastChunk = true,
    )
    is TimelineListItem.FileChangeGroup -> TimelineItemDescriptor(
        stableKey = stableKey,
        renderId = stableKey,
        parentMessageId = null,
        isGrowableAssistant = false,
        isStreamingAssistant = false,
        isChunkSplitCandidate = false,
        isLastChunk = true,
    )
}

internal fun TimelineListItem.isAssistantProseItem(): Boolean = when (this) {
    is TimelineListItem.Single -> message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat
    is TimelineListItem.MessageChunk -> message.role == CodexMessageRole.assistant && message.kind == CodexMessageKind.chat
    else -> false
}

/**
 * Tracks live tail insertions vs. initial history and older-history prepends for a single thread.
 * Initial history and prepended older pages are marked as settled baselines and never animate.
 */
internal class LiveTimelineMotionController {
    private val knownItemKeys = mutableSetOf<String>()
    private val seenParentMessageIds = mutableSetOf<String>()
    private val baselineSettledIds = mutableSetOf<String>()
    private val enteredAtNanos = LinkedHashMap<String, Long>()
    private val playedEnterKeys = mutableSetOf<String>()
    private val displayedAssistantLengths = LinkedHashMap<String, Int>()
    private var liveEligibleState by mutableStateOf(false)

    var activeLiveAssistantRenderId: String? by mutableStateOf(null)
        private set

    val isLiveEligible: Boolean get() = liveEligibleState

    fun sync(
        items: List<TimelineListItem>,
        liveEligible: Boolean,
        nowNanos: Long = System.nanoTime(),
    ) {
        if (liveEligibleState != liveEligible) {
            liveEligibleState = liveEligible
        }
        val descriptors = items.map { it.describe() }
        if (!liveEligible) {
            for (desc in descriptors) {
                knownItemKeys += desc.stableKey
                desc.parentMessageId?.let { seenParentMessageIds += it }
                if (desc.isGrowableAssistant) {
                    baselineSettledIds += desc.renderId
                }
            }
            if (activeLiveAssistantRenderId != null) {
                activeLiveAssistantRenderId = null
            }
            return
        }

        val firstKnownIndex = descriptors.indexOfFirst { it.stableKey in knownItemKeys }
        val tailThreshold = (descriptors.size - 4).coerceAtLeast(0)

        descriptors.forEachIndexed { index, desc ->
            if (desc.stableKey in knownItemKeys) {
                desc.parentMessageId?.let { seenParentMessageIds += it }
                return@forEachIndexed
            }
            knownItemKeys += desc.stableKey
            if (firstKnownIndex >= 0 && index < firstKnownIndex) {
                // Prepended older history above existing viewport content must stay instant.
                desc.parentMessageId?.let { seenParentMessageIds += it }
                if (desc.isGrowableAssistant) {
                    baselineSettledIds += desc.renderId
                }
                return@forEachIndexed
            }

            val splitFromExistingMessage =
                desc.isChunkSplitCandidate && desc.parentMessageId != null && desc.parentMessageId in seenParentMessageIds
            if (splitFromExistingMessage) {
                if (!desc.isLastChunk) {
                    baselineSettledIds += desc.renderId
                }
            } else if (index >= tailThreshold) {
                recordEnterTimestamp(desc.stableKey, nowNanos)
            }
            desc.parentMessageId?.let { seenParentMessageIds += it }
        }

        val tail = descriptors.lastOrNull()
        val nextActiveId = when {
            tail == null || !tail.isGrowableAssistant -> null
            tail.renderId !in baselineSettledIds -> tail.renderId
            tail.isStreamingAssistant -> tail.renderId
            else -> null
        }
        if (activeLiveAssistantRenderId != nextActiveId) {
            activeLiveAssistantRenderId = nextActiveId
        }
    }

    fun enterTimestampNanos(stableKey: String): Long? = enteredAtNanos[stableKey]

    fun hasPlayedEnter(stableKey: String): Boolean = stableKey in playedEnterKeys

    fun markEnterPlayed(stableKey: String) {
        playedEnterKeys += stableKey
    }

    fun initialRevealLength(renderId: String, targetLength: Int): Int {
        val safeTarget = targetLength.coerceAtLeast(0)
        displayedAssistantLengths[renderId]?.let { existing ->
            val clamped = existing.coerceIn(0, safeTarget)
            if (clamped != existing) recordRevealLength(renderId, clamped)
            return clamped
        }
        val initial = if (renderId in baselineSettledIds) safeTarget else 0
        recordRevealLength(renderId, initial)
        return initial
    }

    fun recordRevealLength(renderId: String, length: Int) {
        val safe = length.coerceAtLeast(0)
        displayedAssistantLengths.remove(renderId)
        displayedAssistantLengths[renderId] = safe
        while (displayedAssistantLengths.size > MAX_TRACKED_ASSISTANT_LENGTHS) {
            val oldest = displayedAssistantLengths.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else {
                break
            }
        }
    }

    private fun recordEnterTimestamp(stableKey: String, nowNanos: Long) {
        enteredAtNanos.remove(stableKey)
        enteredAtNanos[stableKey] = nowNanos
        while (enteredAtNanos.size > MAX_TRACKED_ENTER_TIMESTAMPS) {
            val oldest = enteredAtNanos.entries.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else {
                break
            }
        }
    }
}

/**
 * Computes the next reveal length for adaptive typewriter-style catch-up:
 * gentle when backlog is small, dynamically accelerated on large chunks so catch-up finishes
 * smoothly within ~250-320ms without stalling long replies or splitting emojis/fences.
 */
internal fun computeNextStreamRevealLength(
    text: String,
    currentLength: Int,
    isStreaming: Boolean,
): Int {
    if (text.isEmpty()) return 0
    val safeCurrent = currentLength.coerceIn(0, text.length)
    val backlog = text.length - safeCurrent
    if (backlog <= 0) return text.length

    val baseStep = when {
        backlog <= 6 -> if (isStreaming) 1 else 2
        backlog <= 18 -> if (isStreaming) 3 else 4
        else -> {
            val catchUpTicks = if (isStreaming) 5 else 3
            val minBurst = if (isStreaming) 4 else 5
            maxOf(minBurst, (backlog + catchUpTicks - 1) / catchUpTicks)
        }
    }

    var next = (safeCurrent + baseStep).coerceAtMost(text.length)

    // Never split a UTF-16 surrogate pair (e.g., emojis).
    if (next < text.length && text[next - 1].isHighSurrogate() && text[next].isLowSurrogate()) {
        next++
    }

    // If the reveal frontier lands inside a Markdown code fence header line (```lang / ~~~lang),
    // advance past the entire fence opener line so the code block opens cleanly without flashing raw backticks.
    val lineStart = text.lastIndexOf('\n', (next - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
    val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
    val trimmedLine = text.substring(lineStart, lineEnd).trimStart()
    if (trimmedLine.startsWith("```") || trimmedLine.startsWith("~~~")) {
        val afterFenceLine = if (lineEnd < text.length) lineEnd + 1 else lineEnd
        if (afterFenceLine > next && afterFenceLine - safeCurrent <= MAX_FENCE_LINE_JUMP_CHARS) {
            next = afterFenceLine
        }
    }

    // Softly finish very short ASCII words/identifiers instead of clipping mid-word.
    if (next < text.length && text[next - 1].isAsciiWordChar() && text[next].isAsciiWordChar()) {
        var lookahead = next
        val limit = (next + MAX_ASCII_WORD_LOOKAHEAD).coerceAtMost(text.length)
        while (lookahead < limit && text[lookahead].isAsciiWordChar()) {
            lookahead++
        }
        if (lookahead == text.length || !text[lookahead].isAsciiWordChar()) {
            next = lookahead
        }
    }

    if (next < text.length && text[next - 1].isHighSurrogate() && text[next].isLowSurrogate()) {
        next++
    }

    return next.coerceAtMost(text.length)
}

private fun Char.isAsciiWordChar(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

@Composable
internal fun rememberLiveTimelineMotionController(
    threadId: String,
    items: List<TimelineListItem>,
    liveEligible: Boolean,
): LiveTimelineMotionController {
    val controller = remember(threadId) { LiveTimelineMotionController() }
    controller.sync(items = items, liveEligible = liveEligible)
    return controller
}

/**
 * Returns `(displayedText, isCatchingUp)` for an assistant chat body.
 * Only animates the active live tail assistant message when system animators are enabled.
 */
@Composable
internal fun rememberSmoothedAssistantBody(
    messageId: String,
    targetText: String,
    isStreaming: Boolean,
): Pair<String, Boolean> {
    val controller = LocalLiveTimelineMotion.current
    val animatorsEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    if (controller == null || targetText.isEmpty() || !animatorsEnabled) {
        controller?.recordRevealLength(messageId, targetText.length)
        return targetText to false
    }
    if (controller.activeLiveAssistantRenderId != messageId) {
        controller.recordRevealLength(messageId, targetText.length)
        return targetText to false
    }

    var revealedLen by remember(messageId) {
        val seed = controller.initialRevealLength(messageId, targetText.length)
        val initial = if (seed == 0 && targetText.isNotEmpty()) {
            computeNextStreamRevealLength(targetText, 0, isStreaming).also {
                controller.recordRevealLength(messageId, it)
            }
        } else {
            seed
        }
        mutableIntStateOf(initial)
    }
    if (revealedLen > targetText.length) {
        revealedLen = targetText.length
        controller.recordRevealLength(messageId, revealedLen)
    }

    LaunchedEffect(messageId, targetText, isStreaming) {
        while (revealedLen < targetText.length) {
            delay(STREAM_REVEAL_TICK_MILLIS)
            val next = computeNextStreamRevealLength(targetText, revealedLen, isStreaming)
            if (next <= revealedLen) {
                revealedLen = targetText.length
                controller.recordRevealLength(messageId, revealedLen)
                break
            }
            revealedLen = next
            controller.recordRevealLength(messageId, next)
        }
    }

    val safeLen = revealedLen.coerceIn(0, targetText.length)
    val catchingUp = safeLen < targetText.length
    val displayed = if (catchingUp) targetText.substring(0, safeLen) else targetText
    return displayed to catchingUp
}

/**
 * Lightweight GPU-only entry transition for newly appended live timeline rows/cards.
 * Skips local outgoing user bubbles (already handled by [outgoingBubbleMotion]) and history rows.
 */
@Composable
internal fun liveTimelineItemEnterMotion(item: TimelineListItem): Modifier {
    if (item is TimelineListItem.Single &&
        item.message.role == CodexMessageRole.user &&
        item.message.localSendNanos != null
    ) {
        return Modifier
    }
    val controller = LocalLiveTimelineMotion.current ?: return Modifier
    val startNanos = controller.enterTimestampNanos(item.stableKey) ?: return Modifier
    val recent = remember(item.stableKey, startNanos) {
        ValueAnimator.areAnimatorsEnabled() &&
            (System.nanoTime() - startNanos) in 0..LIVE_ENTER_WINDOW_NANOS
    }
    if (!recent) return Modifier
    val playOnEntry = remember(item.stableKey, startNanos) { !controller.hasPlayedEnter(item.stableKey) }
    var finished by remember(item.stableKey, startNanos) { mutableStateOf(false) }
    if (!playOnEntry || finished) return Modifier

    val isAssistantProse = item.isAssistantProseItem()
    val progress = remember(item.stableKey, startNanos) { Animatable(0f) }
    LaunchedEffect(progress) {
        controller.markEnterPlayed(item.stableKey)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = if (isAssistantProse) ASSISTANT_PROSE_ENTER_MILLIS else CARD_ENTER_MILLIS,
                easing = EaseOutCubic,
            ),
        )
        finished = true
    }

    return Modifier.graphicsLayer {
        val remaining = 1f - progress.value
        if (isAssistantProse) {
            alpha = 1f - 0.42f * remaining
            translationY = 4.dp.toPx() * remaining
        } else {
            alpha = 1f - 0.62f * remaining
            translationY = 9.dp.toPx() * remaining
            scaleX = 1f - 0.012f * remaining
            scaleY = scaleX
            transformOrigin = TransformOrigin(0.5f, 1f)
        }
    }
}

/** Subtle fade/slide entry for the transient running activity row when it appears live. */
@Composable
internal fun transientStatusEnterMotion(activeKey: Any?): Modifier {
    val controller = LocalLiveTimelineMotion.current ?: return Modifier
    if (!controller.isLiveEligible) return Modifier
    val enabled = remember { ValueAnimator.areAnimatorsEnabled() }
    if (!enabled) return Modifier
    var finished by remember(activeKey) { mutableStateOf(false) }
    if (finished) return Modifier
    val progress = remember(activeKey) { Animatable(0f) }
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(TRANSIENT_STATUS_ENTER_MILLIS, easing = EaseOutCubic))
        finished = true
    }
    return Modifier.graphicsLayer {
        val remaining = 1f - progress.value
        alpha = 1f - 0.60f * remaining
        translationY = 5.dp.toPx() * remaining
    }
}
