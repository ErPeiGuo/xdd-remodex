package com.remodex.mobile.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.composables.icons.lucide.R as LucideR
import com.remodex.mobile.R
import com.remodex.mobile.core.model.AntigravityQuotaBucket
import com.remodex.mobile.core.model.AntigravityQuotaGroup
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.decodeAntigravityQuotaGroups
import com.remodex.mobile.data.CodexRepository
import com.remodex.mobile.ui.shared.RemainingQuotaBar
import com.remodex.mobile.ui.turn.formatUsageCalendarTime
import com.remodex.mobile.ui.turn.quotaCountdownText
import com.remodex.mobile.ui.turn.remainingQuotaResetMinutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.Instant

internal fun parseAntigravityQuota(result: Map<String, JSONValue>): List<AntigravityQuotaGroup> =
    decodeAntigravityQuotaGroups(result)

@Composable
internal fun AccountProviderSegmentedBar(
    antigravitySelected: Boolean,
    onSelectAntigravity: (Boolean) -> Unit,
    inSheet: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val trackColor = if (inSheet) colors.surfaceContainerLow else colors.surface
    val thumbColor = colors.primary
    val thumbFraction by animateFloatAsState(
        targetValue = if (antigravitySelected) 1f else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "AccountProviderThumb",
    )
    val codexTextColor by animateColorAsState(
        targetValue = if (!antigravitySelected) colors.onPrimary else colors.onSurfaceVariant,
        label = "CodexTabTextColor",
    )
    val agyTextColor by animateColorAsState(
        targetValue = if (antigravitySelected) colors.onPrimary else colors.onSurfaceVariant,
        label = "AgyTabTextColor",
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = CircleShape,
        color = trackColor,
        contentColor = colors.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp)
                .selectableGroup()
                .drawBehind {
                    val halfWidth = size.width / 2f
                    val radius = size.height / 2f
                    val offsetFraction = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) 1f - thumbFraction else thumbFraction
                    drawRoundRect(
                        color = thumbColor,
                        topLeft = Offset(x = offsetFraction * halfWidth, y = 0f),
                        size = Size(width = halfWidth, height = size.height),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .selectable(
                        selected = !antigravitySelected,
                        onClick = { onSelectAntigravity(false) },
                        role = Role.Tab,
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Codex",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (!antigravitySelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = codexTextColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .selectable(
                        selected = antigravitySelected,
                        onClick = { onSelectAntigravity(true) },
                        role = Role.Tab,
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Antigravity",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (antigravitySelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = agyTextColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun AntigravityAccountSection(
    repository: CodexRepository,
    connected: Boolean,
    inSheet: Boolean = false,
) {
    val snapshot by repository.antigravityAccount.collectAsStateWithLifecycle()
    val loading by repository.isLoadingAntigravityAccount.collectAsStateWithLifecycle()
    val error by repository.antigravityAccountError.collectAsStateWithLifecycle()

    LaunchedEffect(repository, connected) {
        if (connected && snapshot == null && !loading) {
            repository.refreshAntigravityAccount(force = false)
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(Instant.now(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                value = Instant.now()
                delay(60_000)
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    val cardColor = if (inSheet) colors.surfaceContainerLow else colors.surface
    val locale = LocalConfiguration.current.locales[0]
    val enabled = snapshot?.enabled
    val groups = snapshot?.groups.orEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Overview identity card matching Codex CurrentAccountOverview visual structure.
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = cardColor,
            contentColor = colors.onSurface,
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (connected && enabled == true) LucideR.drawable.lucide_ic_check
                            else LucideR.drawable.lucide_ic_users,
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (connected && enabled == true) colors.primary else colors.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.account_current_heading),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant,
                    )
                    snapshot?.subscriptionLabel?.let { tier ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = colors.surfaceContainerHigh,
                            contentColor = colors.onSurface,
                        ) {
                            Text(
                                text = tier,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Text(
                    text = snapshot?.accountName ?: "Antigravity",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                snapshot?.accountEmail?.let { email ->
                    Text(
                        text = email,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when {
                    !connected -> Text(
                        text = stringResource(R.string.agy_connect_to_read),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    enabled == false -> Text(
                        text = stringResource(R.string.agy_not_enabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    else -> {
                        val lastRead = snapshot?.observedAt?.let { formatUsageCalendarTime(it, now, locale = locale) }
                            ?: stringResource(R.string.usage_details_not_read)
                        Text(
                            text = stringResource(
                                if (loading) R.string.usage_refreshing_keep_data else R.string.usage_last_successful_read,
                                lastRead,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (loading) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape),
                    )
                }
            }
        }

        error?.let { message ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = colors.errorContainer,
                contentColor = colors.onErrorContainer,
            ) {
                Text(
                    text = message,
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        if (enabled == true && groups.isNotEmpty()) {
            Text(
                text = stringResource(R.string.usage_account_limits_title),
                modifier = Modifier.padding(start = 12.dp),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
            )
            groups.forEach { group ->
                AntigravityQuotaGroupCard(
                    group = group,
                    now = now,
                    locale = locale,
                    cardColor = cardColor,
                )
            }
        }
    }
}

@Composable
private fun AntigravityQuotaGroupCard(
    group: AntigravityQuotaGroup,
    now: Instant,
    locale: java.util.Locale,
    cardColor: androidx.compose.ui.graphics.Color,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = cardColor,
        contentColor = colors.onSurface,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = group.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurface,
                )
                if (group.description.isNotBlank()) {
                    Text(
                        text = group.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            group.buckets.forEachIndexed { index, bucket ->
                if (index > 0) {
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                }
                AntigravityQuotaBucketRow(bucket = bucket, now = now, locale = locale)
            }
        }
    }
}

@Composable
private fun AntigravityQuotaBucketRow(
    bucket: AntigravityQuotaBucket,
    now: Instant,
    locale: java.util.Locale,
) {
    val colors = MaterialTheme.colorScheme
    val label = when {
        bucket.isFiveHour -> stringResource(R.string.usage_quota_short_window)
        bucket.isWeekly -> stringResource(R.string.usage_quota_weekly)
        else -> bucket.name
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface,
            )
            Text(
                text = stringResource(R.string.usage_quota_remaining, bucket.remainingPercent),
                style = MaterialTheme.typography.titleMedium,
                color = colors.primary,
            )
        }
        RemainingQuotaBar(bucket.remainingPercent)
        val resetText = bucket.resetAt?.let { reset ->
            val countdown = quotaCountdownText(remainingQuotaResetMinutes(reset, now))
            val calendar = formatUsageCalendarTime(reset, now, locale = locale)
            "$countdown · $calendar"
        } ?: stringResource(R.string.agy_reset_unknown)
        Text(
            text = resetText,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }
}
