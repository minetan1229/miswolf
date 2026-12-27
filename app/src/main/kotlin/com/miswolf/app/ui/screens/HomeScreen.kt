package com.miswolf.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.miswolf.app.R
import com.miswolf.app.ui.components.MiswolfCard
import com.miswolf.app.ui.components.MiswolfPrimaryButton
import com.miswolf.app.ui.components.MiswolfSecondaryButton
import com.miswolf.app.ui.components.SeparationStatusBanner
import com.miswolf.app.ui.navigation.SingMode
import com.miswolf.app.ui.state.HomeUiEvent
import com.miswolf.app.ui.state.HomeUiState
import com.miswolf.app.ui.theme.MiswolfTokens
import com.miswolf.domain.contracts.SingingMode
import java.util.Locale

private const val FONT_SCALE_STACK_THRESHOLD = 1.25f

/**
 * Home screen per DESIGN.md §4 and DD-6 §1/§3.
 * Stacks the 2-column metric band into 1 column when `fontScale >= 1.25f`.
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    onEvent: (HomeUiEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing
    val heights = MiswolfTokens.heights
    val iconSize = MiswolfTokens.iconSize
    val fontScale = LocalDensity.current.fontScale
    val stackMetrics = fontScale >= FONT_SCALE_STACK_THRESHOLD

    val summary = state.lastTakeSummary
    val primaryMetricLabel = remember(summary) {
        if (summary?.karaokeMetrics != null) "音程一致率" else "安定度"
    }
    val primaryMetricValue = remember(summary) {
        val karaoke = summary?.karaokeMetrics
        when {
            karaoke != null ->
                String.format(Locale.ROOT, "%.1f%%", karaoke.pitchMatchPct)
            summary != null ->
                String.format(Locale.ROOT, "%.1f", summary.soloMetrics.pitchStabilityScore)
            else -> "--"
        }
    }
    val secondaryMetricLabel = "ダイナミクス"
    val secondaryMetricValue = remember(summary) {
        if (summary != null) {
            String.format(Locale.ROOT, "%.1fdB", summary.soloMetrics.dynamicsRangeDb)
        } else {
            "--"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
            .verticalScroll(rememberScrollState())
            .padding(
                start = spacing.screenMargin,
                end = spacing.screenMargin,
                top = spacing.topBreathingMain,
                bottom = spacing.xxl,
            ),
    ) {
        // Borderless header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "miswolf",
                style = typography.display,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            IconButton(
                onClick = { onEvent(HomeUiEvent.ClickOpenSettings) },
                modifier = Modifier.size(heights.touchTargetMin),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_settings),
                    contentDescription = "設定",
                    tint = colors.ink,
                    modifier = Modifier.size(iconSize.lg),
                )
            }
        }

        Spacer(modifier = Modifier.height(spacing.lg))

        // Optional separation status banner
        if (state.separationBanner != null) {
            SeparationStatusBanner(banner = state.separationBanner)
            Spacer(modifier = Modifier.height(spacing.lg))
        }

        // Last take metric band (2-column below 1.25x, stacked 1-column at >= 1.25x)
        val onLastTakeClick: (() -> Unit)? = summary?.let { dto ->
            val mode = if (dto.mode == SingingMode.KARAOKE) SingMode.KARAOKE else SingMode.SOLO
            {
                onEvent(
                    HomeUiEvent.ClickLastTake(
                        takeId = dto.takeId,
                        mode = mode,
                        songId = dto.songId,
                    ),
                )
            }
        }

        Text(
            text = "前回の計測",
            style = typography.heading,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(modifier = Modifier.height(spacing.sm))

        if (stackMetrics) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                MetricSummaryCard(
                    label = primaryMetricLabel,
                    value = primaryMetricValue,
                    onClick = onLastTakeClick,
                )
                MetricSummaryCard(
                    label = secondaryMetricLabel,
                    value = secondaryMetricValue,
                    onClick = onLastTakeClick,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                MetricSummaryCard(
                    label = primaryMetricLabel,
                    value = primaryMetricValue,
                    onClick = onLastTakeClick,
                    modifier = Modifier.weight(1f),
                )
                MetricSummaryCard(
                    label = secondaryMetricLabel,
                    value = secondaryMetricValue,
                    onClick = onLastTakeClick,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(modifier = Modifier.height(spacing.sectionGap))

        // Primary CTAs
        MiswolfPrimaryButton(
            text = "ソロで歌う",
            onClick = { onEvent(HomeUiEvent.ClickQuickStartSolo) },
        )
        Spacer(modifier = Modifier.height(spacing.sm))
        MiswolfSecondaryButton(
            text = "カラオケ曲を選ぶ",
            onClick = {
                val firstSong = state.quickSingSongs.firstOrNull()
                if (firstSong != null) {
                    onEvent(HomeUiEvent.ClickSong(firstSong.songId))
                } else {
                    onEvent(HomeUiEvent.ClickQuickStartSolo)
                }
            },
        )
        Spacer(modifier = Modifier.height(spacing.sm))
        MiswolfSecondaryButton(
            text = "マイク調整",
            onClick = { onEvent(HomeUiEvent.ClickOpenCalibration) },
        )

        if (state.quickSingSongs.isNotEmpty()) {
            Spacer(modifier = Modifier.height(spacing.sectionGap))
            Text(
                text = "すぐ歌う",
                style = typography.heading,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(spacing.sm))

            state.quickSingSongs.forEachIndexed { idx, song ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = heights.standardMin)
                        .clickable(
                            role = Role.Button,
                            onClick = { onEvent(HomeUiEvent.ClickSong(song.songId)) },
                        )
                        .padding(vertical = spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = song.title,
                        style = typography.body,
                        color = colors.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(spacing.sm))
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                        tint = colors.inkMuted,
                        modifier = Modifier.size(iconSize.sm),
                    )
                }
                if (idx < state.quickSingSongs.lastIndex) {
                    HorizontalDivider(
                        thickness = MiswolfTokens.stroke.hairline,
                        color = colors.hairline,
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricSummaryCard(
    label: String,
    value: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = MiswolfTokens.colors
    val typography = MiswolfTokens.typography
    val spacing = MiswolfTokens.spacing

    MiswolfCard(
        modifier = modifier,
        containerColor = colors.surface,
        onClick = onClick,
    ) {
        Text(
            text = label,
            style = typography.sub,
            color = colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(spacing.xs))
        Text(
            text = value,
            style = typography.metric,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
