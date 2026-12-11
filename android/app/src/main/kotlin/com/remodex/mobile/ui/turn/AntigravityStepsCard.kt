package com.remodex.mobile.ui.turn

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.remodex.mobile.R
import com.remodex.mobile.core.model.CodexPlanStep
import com.remodex.mobile.core.model.CodexPlanStepStatus
import kotlin.math.cos
import kotlin.math.PI

/**
 * Antigravity live task steps card matching the native AGY inline checklist:
 * - Completed: thin circle checkmark + muted label
 * - In progress: animated 2x2 pulsing four-dot grid + prominent label
 * - Pending: thin hollow circle + regular label
 */
@Composable
internal fun AntigravityStepsCard(
    steps: List<CodexPlanStep>,
    modifier: Modifier = Modifier,
) {
    if (steps.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            steps.forEach { step ->
                AntigravityStepRow(step = step)
            }
        }
    }
}

@Composable
private fun AntigravityStepRow(step: CodexPlanStep) {
    val colors = MaterialTheme.colorScheme
    val statusText = when (step.status) {
        CodexPlanStepStatus.completed -> stringResource(R.string.turn_plan_status_completed)
        CodexPlanStepStatus.inProgress -> stringResource(R.string.turn_plan_status_in_progress)
        CodexPlanStepStatus.pending -> stringResource(R.string.turn_plan_status_pending)
    }
    val textColor = when (step.status) {
        CodexPlanStepStatus.completed -> colors.onSurfaceVariant.copy(alpha = 0.72f)
        CodexPlanStepStatus.inProgress -> colors.onSurface
        CodexPlanStepStatus.pending -> colors.onSurface.copy(alpha = 0.88f)
    }
    val fontWeight = when (step.status) {
        CodexPlanStepStatus.inProgress -> FontWeight.Medium
        else -> FontWeight.Normal
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = "$statusText: ${step.step}"
            },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        AntigravityStepStatusIcon(
            status = step.status,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Text(
            text = step.step,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = fontWeight,
            color = textColor,
        )
    }
}

@Composable
private fun AntigravityStepStatusIcon(
    status: CodexPlanStepStatus,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    when (status) {
        CodexPlanStepStatus.completed -> {
            val tint = colors.onSurfaceVariant.copy(alpha = 0.72f)
            Canvas(modifier = modifier) {
                val strokePx = 1.25.dp.toPx()
                val radius = (size.minDimension - strokePx) / 2f
                drawCircle(
                    color = tint,
                    radius = radius,
                    style = Stroke(width = strokePx),
                )
                val check = Path().apply {
                    moveTo(size.width * 0.30f, size.height * 0.52f)
                    lineTo(size.width * 0.44f, size.height * 0.66f)
                    lineTo(size.width * 0.71f, size.height * 0.37f)
                }
                drawPath(
                    path = check,
                    color = tint,
                    style = Stroke(
                        width = strokePx,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }
        CodexPlanStepStatus.inProgress -> {
            val transition = rememberInfiniteTransition(label = "AgyStepDots")
            val phase by transition.animateFloat(
                initialValue = 0f,
                targetValue = 4f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "AgyStepDotsPhase",
            )
            val dotColor = colors.onSurface
            Canvas(modifier = modifier) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val gap = size.minDimension * 0.21f
                val dotRadius = size.minDimension * 0.13f
                // Clockwise 2x2 dot positions: top-left, top-right, bottom-right, bottom-left.
                val offsets = arrayOf(
                    Offset(cx - gap, cy - gap),
                    Offset(cx + gap, cy - gap),
                    Offset(cx + gap, cy + gap),
                    Offset(cx - gap, cy + gap),
                )
                offsets.forEachIndexed { index, center ->
                    val angle = ((phase - index) / 4f) * (2.0 * PI)
                    val wave = ((cos(angle) + 1.0) / 2.0).toFloat()
                    val alpha = 0.28f + 0.67f * wave
                    drawCircle(
                        color = dotColor.copy(alpha = alpha),
                        radius = dotRadius,
                        center = center,
                    )
                }
            }
        }
        CodexPlanStepStatus.pending -> {
            val tint = colors.onSurfaceVariant.copy(alpha = 0.60f)
            Canvas(modifier = modifier) {
                val strokePx = 1.25.dp.toPx()
                val radius = (size.minDimension - strokePx) / 2f
                drawCircle(
                    color = tint,
                    radius = radius,
                    style = Stroke(width = strokePx),
                )
            }
        }
    }
}
